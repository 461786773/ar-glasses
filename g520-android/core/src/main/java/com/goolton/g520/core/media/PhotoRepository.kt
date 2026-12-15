package com.goolton.g520.core.media

import android.content.Context
import android.util.Log
import com.goolton.ble.protocol.Action
import com.goolton.ble.protocol.BleFile
import com.goolton.g520.core.highlight.HighlightPicker
import com.goolton.g520.core.link.LinkEvent
import com.goolton.g520.core.link.LinkRepository
import com.goolton.g520.core.link.MediaPageInfo
import com.goolton.g520.core.model.PhotoItem
import com.goolton.g520.core.model.SyncState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * 照片仓库：本地缓存、分页同步、并发下载、删除确认（§4.4）。
 *
 * 每次进入相册或下拉刷新都请求完整数组；先渲染本地缓存，收到列表再增量落盘。
 * 一轮列表收齐且下载结束后，把本轮新落盘和本地已有的业务 `photo_id`
 * 用 `photo_received` 回给眼镜，眼镜据此删本地照片。
 * 列表超时只作用于 `viewMedia` 等包；已经开始的下载继续，结束时照常回执。
 */
class PhotoRepository(
    context: Context,
    private val link: LinkRepository,
    private val onlyEegPrefix: Boolean = false
) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _photos = MutableStateFlow<List<PhotoItem>>(emptyList())
    val photos: StateFlow<List<PhotoItem>> = _photos.asStateFlow()

    private val _syncState = MutableStateFlow<SyncState>(SyncState.Idle)
    val syncState: StateFlow<SyncState> = _syncState.asStateFlow()

    private val metaCache = HashMap<String, PhotoItem>()
    private val savedPhotoIds = LinkedHashSet<String>()

    private var downloader: PhotoDownloader? = null
    private var syncing = false

    /** refresh 时媒体服务还没就绪，等 MediaReady 后自动继续。 */
    private var awaitingMediaService = false
    private var added = 0
    private var expected = 0
    private var baseUrl: String? = null
    private var timeoutJob: Job? = null
    /** 仍在等 `viewMedia` 的下一页。下载进行中不算。 */
    private var awaitingPage = false

    /** 本地已落盘照片的业务 photo_id，用于下载后查重。 */
    private val localPhotoIds = HashSet<String>()

    /**
     * 从相册移除的照片。文件和 sidecar 都留在本地，只是不出现在列表里。
     *
     * [prunedNames] 按文件名，[prunedIds] 按业务 photo_id。两边都记，
     * 是为了文件名变化或 photo_id 缺失时仍能对上同一张。
     * 持久化在 `pruned_photos.json`，恢复时整表清空。
     */
    private val prunedIds = HashSet<String>()
    private val prunedNames = HashSet<String>()

    /** 当前不在相册里、但文件还在的张数。 */
    private val _hiddenCount = MutableStateFlow(0)
    val hiddenCount: StateFlow<Int> = _hiddenCount.asStateFlow()

    init {
        scope.launch {
            link.events.collect { event ->
                when (event) {
                    is LinkEvent.MediaPage -> onMediaPage(event.files, event.info)
                    is LinkEvent.WifiConfig -> baseUrl = "http://${event.ip}:${event.port}"
                    is LinkEvent.ProtocolError -> onProtocolError(event.action)
                    // 媒体服务被显式关停：本地这份地址必须一起清掉。
                    // 否则 refresh() 会拿 `currentBaseUrl() ?: baseUrl` 回退到死地址，
                    // 白等一轮 20 秒超时，还永远走不到「主动重新请求服务」的分支。
                    // 注意只在 WifiStopped 清：BLE 断线不代表服务停了（§14.2 第 2 条）。
                    LinkEvent.WifiStopped -> baseUrl = null
                    LinkEvent.Disconnected -> onDisconnected()
                    else -> Unit
                }
            }
        }
        scope.launch {
            link.state.collect { state ->
                // C5：连接成功后不自动同步，等用户进相册或点刷新
                if (state is com.goolton.g520.core.model.LinkState.MediaReady) {
                    baseUrl = state.baseUrl
                    scope.launch { loadLocal() }
                    sendPendingAcks()
                    if (awaitingMediaService) {
                        awaitingMediaService = false
                        timeoutJob?.cancel()
                        timeoutJob = null
                        Log.i(TAG, "媒体服务就绪，继续拉取照片列表")
                        refresh()
                    }
                }
            }
        }
        loadPruned()
        scope.launch { loadLocal() }
        scope.launch { sendPendingAcks() }
    }

    /**
     * 相册只保留含今天在内的最近 [days] 天，更早的从列表移除，文件不删。
     *
     * 落在范围内的照片会从移除名单里拿掉，所以把范围从 7 天放宽到 30 天时，
     * 中间那段会自己回到相册。不会向眼镜发送 `photo_received`，眼镜上的原图不受影响。
     *
     * 回调第一个数是这次新移除的张数，-1 表示正在同步、没有改动；第二个数是这次自动加回的张数。
     */
    fun pruneKeepingRecentDays(days: Int, onDone: (Int, Int) -> Unit) {
        scope.launch {
            val result = if (syncing) -1 to 0 else pruneKeepingRecentDays(days)
            withContext(Dispatchers.Main) { onDone(result.first, result.second) }
        }
    }

    /** 清空移除名单，相册重新显示这些照片。回调为恢复张数。 */
    fun restoreHidden(onDone: (Int) -> Unit) {
        scope.launch {
            val restored = _hiddenCount.value
            synchronized(prunedIds) { prunedIds.clear() }
            synchronized(prunedNames) { prunedNames.clear() }
            savePruned()
            loadLocal()
            Log.i(TAG, "恢复已移除照片 $restored 张")
            withContext(Dispatchers.Main) { onDone(restored) }
        }
    }

    private suspend fun pruneKeepingRecentDays(days: Int): Pair<Int, Int> {
        val zone = ZoneId.systemDefault()
        val today = LocalDate.now(zone)
        val bounds = HighlightPicker.DayRange(today.minusDays((days - 1).toLong()), today)
            .bounds(zone)
        val all = collectImages(receivedDir()).map { readPhotoItem(it) }
        var hidden = 0
        var restored = 0
        for (item in all) {
            val fileName = File(item.localPath).name
            val wasHidden = isHidden(fileName, item.photoId)
            if (item.takenAtMs in bounds) {
                if (wasHidden) restored++
                synchronized(prunedNames) { prunedNames -= fileName }
                item.photoId?.let { id -> synchronized(prunedIds) { prunedIds -= id } }
            } else {
                if (!wasHidden) hidden++
                synchronized(prunedNames) { prunedNames += fileName }
                item.photoId?.let { id -> synchronized(prunedIds) { prunedIds += id } }
            }
        }
        savePruned()
        loadLocal()
        Log.i(TAG, "保留最近 $days 天，新移除 $hidden 张，加回 $restored 张")
        return hidden to restored
    }

    /** 文件名或 photo_id 任一命中移除名单，就不进相册列表。 */
    private fun isHidden(fileName: String, photoId: String?): Boolean {
        if (synchronized(prunedNames) { fileName in prunedNames }) return true
        return photoId != null && synchronized(prunedIds) { photoId in prunedIds }
    }

    fun refresh() {
        if (syncing) return
        if (!link.isConnected()) {
            _syncState.value = SyncState.Failed("请先连接眼镜")
            return
        }
        // 已经在等媒体服务了，别再发一次 wifi_service_start。
        // 重复请求对这条脆弱指令没有好处，而且会让 8 秒的服务超时不断重置。
        if (awaitingMediaService) {
            Log.d(TAG, "已在等待媒体服务，忽略重复刷新")
            return
        }
        val base = link.currentBaseUrl() ?: baseUrl
        if (base == null) {
            // 不再直接失败：主动请求媒体服务，就绪后由 state 采集器接着同步。
            // 连接时只尝试过一次，眼镜端慢一步就会永远卡在「未就绪」。
            Log.i(TAG, "媒体服务地址为空，主动请求 wifi_service_start")
            awaitingMediaService = true
            _syncState.value = SyncState.Listing
            link.requestMediaService()
            // 眼镜不一定回 NetConfig（固件偶发），必须自己兜超时：
            // 否则页面会永远停在「正在获取照片列表」，连 M10 重试入口都出不来。
            armMediaServiceTimeout()
            return
        }
        syncing = true
        awaitingPage = true
        baseUrl = base
        added = 0
        expected = 0
        synchronized(savedPhotoIds) { savedPhotoIds.clear() }
        downloader?.shutdown()
        downloader = null
        _syncState.value = SyncState.Listing
        armPageTimeout()
        Log.d(TAG, "请求完整照片列表 page=1")
        link.requestMedia(1, PAGE_SIZE)
    }

    /**
     * 等「媒体服务地址」的超时。
     *
     * 与 [armPageTimeout] 共用 [timeoutJob]：两者互斥——等地址时不会有 `viewMedia`
     * 在途；地址一到就进 [refresh]，由 `armPageTimeout` 重新计时。
     */
    private fun armMediaServiceTimeout() {
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(MEDIA_SERVICE_TIMEOUT_MS)
            if (awaitingMediaService) {
                awaitingMediaService = false
                Log.w(TAG, "等媒体服务地址超时，照片同步不可用（脑电走 UDP 不受影响）")
                _syncState.value = SyncState.Timeout(_photos.value.size)
            }
        }
    }

    /**
     * 眼镜回 ERROR 时尽快收口，不要干等到超时。
     *
     * `wifi_service_start` 失败意味着这轮同步根本起不来：直接给超时态，
     * 让用户看到 M10 并能点重试，而不是对着「正在获取照片列表」发呆。
     *
     * 只认 `WIFI_SERVICE_START`：眼镜对 `photo_received` 等指令也会回 ERROR
     * （固件不实现，回 BCI_4001），那与取列表无关，不能据此判同步失败。
     */
    private fun onProtocolError(action: Action?) {
        if (!awaitingMediaService) return
        if (action != null && action != Action.WIFI_SERVICE_START) return
        awaitingMediaService = false
        timeoutJob?.cancel()
        timeoutJob = null
        Log.w(TAG, "请求媒体服务失败 action=$action")
        _syncState.value = SyncState.Timeout(_photos.value.size)
    }

    /**
     * 只覆盖「等 viewMedia 回包」。
     *
     * 下载走 HTTP，单张自有超时。以前把 20 秒套在整轮同步上，照片一多下载还没结束
     * 就被判超时，`syncing` 被清掉，`finishSync` 不再发 `photo_received`，眼镜就不会删。
     */
    private fun armPageTimeout() {
        timeoutJob?.cancel()
        timeoutJob = scope.launch {
            delay(LIST_TIMEOUT_MS)
            onPageTimeout()
        }
    }

    private fun onPageTimeout() {
        if (!syncing) return
        Log.w(TAG, "获取照片列表超时")
        awaitingPage = false
        val current = downloader
        if (current == null) {
            syncing = false
            _syncState.value = SyncState.Timeout(_photos.value.size)
            return
        }
        // 已提交的下载继续，结束后再回执；不再取消，否则已落盘的 photo_id 发不出去。
        if (current.snapshot().finished) finishSync()
    }

    private fun onMediaPage(files: List<BleFile>, info: MediaPageInfo) {
        if (!syncing || !awaitingPage) return
        timeoutJob?.cancel()
        val base = baseUrl ?: link.currentBaseUrl() ?: return
        val filtered = files.filter { file ->
            if (!onlyEegPrefix) true
            else file.name.substringAfterLast('/').uppercase(Locale.US).startsWith(PhotoMetaReader.NAME_PREFIX)
        }
        if (info.total > 0) expected = info.total
        if (expected == 0) expected = filtered.size + added

        if (filtered.isNotEmpty()) {
            val downloader = downloader ?: createDownloader().also { downloader = it }
            downloader.submit(base, filtered)
        }

        if (info.hasNext) {
            val next = info.page + 1
            Log.d(TAG, "请求下一页 page=$next")
            awaitingPage = true
            link.requestMedia(next, PAGE_SIZE)
            armPageTimeout()
        } else {
            awaitingPage = false
            // 没有文件时 downloader 不会回调 onIdle；已下完的也要在这里收口
            val current = downloader
            if (current == null || current.snapshot().finished) finishSync()
        }
    }

    private fun createDownloader(): PhotoDownloader = PhotoDownloader(
        targetDir = receivedDir(),
        listener = object : PhotoDownloader.Listener {            override fun onProgress(snapshot: PhotoDownloader.Snapshot) {
                _syncState.value = SyncState.Downloading(
                    done = snapshot.done,
                    total = maxOf(snapshot.total, expected),
                    bytes = snapshot.bytes
                )
            }

            override fun onSaved(file: BleFile, name: String, size: Long, meta: PhotoMeta) {
                added++
                rememberAck(meta.id)
                Log.d(TAG, "已存 $name ${size}B photo_id=${meta.id}")
            }

            override fun onSkipped(name: String, photoId: String?) {
                // 本地已有、眼镜列表里还在：同样要回执，否则眼镜永远不删。
                val id = photoId ?: photoIdForName(name)
                rememberAck(id)
                Log.d(TAG, "已存在跳过 $name photo_id=$id")
            }

            override fun onFailed(file: BleFile, reason: String) {
                Log.w(TAG, "下载失败 ${file.name} $reason")
            }

            override fun onIdle(snapshot: PhotoDownloader.Snapshot) {
                // 下一页还没到时先别收口，否则后页的 photo_id 进不了回执。
                if (awaitingPage) return
                finishSync()
            }
        },
        concurrency = 4,
        existingPhotoIds = HashSet(localPhotoIds).apply {
            synchronized(prunedIds) { addAll(prunedIds) }
        },
        // 名单里但文件已经没了的，拦下一次同步，避免被当成新照片再下载。
        // 文件还在的不放进来，走「目标已存在」那条跳过。
        excludedNames = synchronized(prunedNames) {
            prunedNames.filter { findImage(receivedDir(), it) == null }.toHashSet()
        }
    )

    private fun finishSync() {
        if (!syncing) return
        syncing = false
        awaitingPage = false
        timeoutJob?.cancel()
        val ids = synchronized(savedPhotoIds) { savedPhotoIds.toList() }
        sendAcks(ids)
        scope.launch {
            loadLocal()
            _syncState.value = SyncState.Done(added)
        }
    }

    private fun onDisconnected() {
        syncing = false
        awaitingPage = false
        // 断线后「等地址」的意图就失效了。若不清，重连时 MediaReady 会自动触发
        // 一次 refresh：既违反 D15（连接成功后不自动同步），也会把
        // 「viewMedia 只答一次」的唯一机会浪费在用户看不见的时刻。
        awaitingMediaService = false
        timeoutJob?.cancel()
        downloader?.shutdown()
        downloader = null
        _syncState.value = SyncState.Idle
    }

    /** 演示造数或外部删图后，重新扫描本地目录。 */
    fun reload() {
        scope.launch { loadLocal() }
    }

    /**
     * 递归扫描本地照片。
     *
     * 照片按新命名放在 `received/eeg_yyyyMMdd/` 子目录里，
     * 早期只扫第一层会导致「已下载但相册显示 0 张」。
     */
    private suspend fun loadLocal() {
        val dir = receivedDir()
        val files = collectImages(dir)
        val items = files.map { file -> readPhotoItem(file) }
            .sortedByDescending { it.takenAtMs }
        val visible = items.filter { !isHidden(it.fileName, it.photoId) }
        _photos.value = visible
        _hiddenCount.value = items.size - visible.size
        // 已移除的照片文件还在，photo_id 仍要参与查重，避免同步时再下一份
        synchronized(localPhotoIds) {
            localPhotoIds.clear()
            items.mapNotNullTo(localPhotoIds) { it.photoId }
        }
        Log.d(TAG, "本地照片 ${items.size} 张，相册显示 ${visible.size} 张")
    }

    /** 遍历 [root] 及其子目录，收集所有图片文件（跳过 meta 等非图片目录）。 */
    private fun collectImages(root: File): List<File> {
        val out = ArrayList<File>()
        root.listFiles()?.forEach { child ->
            when {
                child.isFile && isImage(child.name) -> out.add(child)
                child.isDirectory && !child.name.equals("meta", ignoreCase = true) ->
                    out.addAll(collectImages(child))
            }
        }
        return out
    }

    private fun readPhotoItem(file: File): PhotoItem {
        val key = "${file.absolutePath}|${file.length()}|${file.lastModified()}"
        metaCache[key]?.let { return it }

        val sidecar = sidecarJson(file)
        val mediaId = sidecar?.optInt("media_id", 0)?.takeIf { it != 0 }
        var photoId = sidecar?.optString("photo_id")?.takeIf { it.isNotBlank() && it != "null" }
        var emotion = if (sidecar?.has("emotion") == true) sidecar.optInt("emotion") else null
        var takenAt = if (sidecar?.has("timestamp_ms") == true) sidecar.optLong("timestamp_ms") else 0L

        if (photoId == null || emotion == null || takenAt <= 0L) {
            val meta = PhotoMetaReader.read(file).getOrNull()
            if (meta != null) {
                if (photoId == null) photoId = meta.id
                if (emotion == null) emotion = meta.emotion
                if (takenAt <= 0L) takenAt = meta.timestampMs ?: 0L
            }
        }
        if (takenAt <= 0L) takenAt = file.lastModified()

        val item = PhotoItem(
            localPath = file.absolutePath,
            fileName = file.name,
            mediaId = mediaId,
            photoId = photoId,
            takenAtMs = takenAt,
            emotion = emotion,
            latitude = null,
            longitude = null,
            metaOk = photoId != null && emotion != null
        )
        metaCache[key] = item
        return item
    }

    private fun sidecarJson(file: File): JSONObject? = runCatching {
        val sidecar = File(File(file.parentFile, "meta"), "${file.nameWithoutExtension}.json")
        if (!sidecar.isFile) return@runCatching null
        JSONObject(sidecar.readText())
    }.getOrNull()

    fun receivedDir(): File {
        val root = appContext.getExternalFilesDir("g520") ?: appContext.filesDir
        val dir = File(root, "received")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun isImage(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")
    }

    private fun rememberAck(photoId: String?) {
        if (photoId.isNullOrBlank()) return
        synchronized(savedPhotoIds) { savedPhotoIds += photoId }
    }

    /** 按文件名从已落盘照片里取业务 photo_id（跳过下载时 EXIF 不会再解析）。 */
    private fun photoIdForName(name: String): String? {
        val base = name.substringAfterLast('/')
        val file = findImage(receivedDir(), base) ?: return null
        return readPhotoItem(file).photoId
    }

    private fun findImage(root: File, baseName: String): File? {
        root.listFiles()?.forEach { child ->
            when {
                child.isFile && child.name == baseName -> return child
                child.isDirectory && !child.name.equals("meta", ignoreCase = true) ->
                    findImage(child, baseName)?.let { return it }
            }
        }
        return null
    }

    private fun sendAcks(ids: List<String>) {
        if (ids.isEmpty()) {
            Log.i(TAG, "回执未发送：本轮没有可回传的 photo_id")
            return
        }
        val error = PhotoReport.send(ids)
        if (error == null) {
            Log.i(TAG, "回执已发出 photo_received photo_ids=${ids.size}")
        } else {
            Log.w(TAG, "回执发送失败，进入待确认队列：${error.message}")
            appendPending(ids)
        }
    }

    private fun sendPendingAcks() {
        val pending = readPending()
        if (pending.isEmpty()) return
        if (!link.isConnected()) return
        val error = PhotoReport.send(pending)
        if (error == null) {
            writePending(emptyList())
            Log.d(TAG, "待确认队列已补发 ${pending.size} 个")
        }
    }

    private fun appendPending(ids: List<String>) {
        val merged = LinkedHashSet(readPending())
        merged.addAll(ids)
        writePending(merged.toList())
    }

    private fun readPending(): List<String> = runCatching {
        val file = pendingFile()
        if (!file.isFile) return emptyList()
        val array = JSONArray(file.readText())
        (0 until array.length()).map { array.getString(it) }
    }.getOrDefault(emptyList())

    private fun writePending(ids: List<String>) {
        runCatching {
            val array = JSONArray()
            ids.forEach { array.put(it) }
            val file = pendingFile()
            val temp = File(file.parentFile, "${file.name}.part")
            temp.writeText(array.toString())
            if (!temp.renameTo(file)) {
                temp.copyTo(file, overwrite = true)
                temp.delete()
            }
        }
    }

    /** 读回上次从相册移除的名单；文件不存在表示还没清理过。 */
    private fun loadPruned() {
        runCatching {
            val file = prunedFile()
            if (!file.isFile) return
            val obj = JSONObject(file.readText())
            val ids = obj.optJSONArray("ids")
            val names = obj.optJSONArray("names")
            synchronized(prunedIds) {
                prunedIds.clear()
                if (ids != null) {
                    for (i in 0 until ids.length()) prunedIds += ids.getString(i)
                }
            }
            synchronized(prunedNames) {
                prunedNames.clear()
                if (names != null) {
                    for (i in 0 until names.length()) prunedNames += names.getString(i)
                }
            }
        }
    }

    private fun savePruned() {
        runCatching {
            val obj = JSONObject()
            val ids = JSONArray()
            val names = JSONArray()
            synchronized(prunedIds) { prunedIds.forEach { ids.put(it) } }
            synchronized(prunedNames) { prunedNames.forEach { names.put(it) } }
            obj.put("ids", ids)
            obj.put("names", names)
            prunedFile().writeText(obj.toString())
        }
    }

    private fun prunedFile(): File {
        val root = appContext.getExternalFilesDir("g520") ?: appContext.filesDir
        return File(root, "pruned_photos.json")
    }

    private fun pendingFile(): File {
        val root = appContext.getExternalFilesDir("g520") ?: appContext.filesDir
        return File(root, "pending_ack.json")
    }

    private companion object {
        const val TAG = "G520Photos"
        const val PAGE_SIZE = 100
        const val LIST_TIMEOUT_MS = 20_000L

        /**
         * 等 `wifi_service_start` 回 NetConfig 的上限。
         *
         * 比 [LinkRepository.SERVICE_TIMEOUT_MS]（8 s）略长：链路层自己会先超时并
         * 发 `ProtocolError`，正常情况下由那里收口；这里只是兜底，防止
         * `ProtocolError` 也没来（眼镜直接不回）时页面卡死。
         */
        const val MEDIA_SERVICE_TIMEOUT_MS = 10_000L
    }
}

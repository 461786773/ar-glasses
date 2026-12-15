package com.goolton.g520.core.media

import com.goolton.ble.protocol.BleFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 并发照片下载器。
 *
 * - 固定 [concurrency] 条 worker 从无界队列取任务，先进先出；分页到达时可持续投喂
 * - 单张失败按 300ms / 900ms 退避重试 [maxRetries] 次
 * - 先写 `<name>.part`，完整后再改名，断线不会留下半张图被下次当成「已下载」
 * - 目标文件已存在且非空则跳过
 * - 每完成一张回调一次进度，全部结束回调 [Listener.onIdle]
 */
class PhotoDownloader(
    private val targetDir: File,
    private val listener: Listener,
    private val concurrency: Int = DEFAULT_CONCURRENCY,
    private val maxRetries: Int = DEFAULT_RETRIES,
    /**
     * 已落盘照片的业务 `photo_id` 集合（来自 sidecar）。
     *
     * 下载前读不到 `photo_id`——它在原图 EXIF 里——所以先用文件名/大小快速跳过，
     * 解析出 `photo_id` 后再查一次重，命中就丢弃临时文件。这样同一张照片换了
     * `media_id` 重新出现在列表里也不会重复落盘（§14.2 第 4 条）。
     */
    private val existingPhotoIds: Set<String> = emptySet(),
    /**
     * 不应再下载的文件名。只用于文件已经不在本地的情况：
     * 目标文件还在时，靠「文件已存在」跳过即可，不必进这个集合。
     */
    private val excludedNames: Set<String> = emptySet()
) {

    interface Listener {
        fun onProgress(snapshot: Snapshot)
        /** [meta] 已解析完 EXIF；业务 `id`（photo_id）可能为 null，调用方需自行判定能否回传。 */
        fun onSaved(file: BleFile, name: String, size: Long, meta: PhotoMeta)
        fun onSkipped(name: String, photoId: String? = null)
        fun onFailed(file: BleFile, reason: String)
        fun onIdle(snapshot: Snapshot)

        /** 原图落盘前解析出的元数据；业务 JSON 缺失也会回调，只是 [PhotoMeta.fromJson] 为 false。 */
        fun onParsed(name: String, meta: PhotoMeta) {}
    }

    data class Snapshot(
        val total: Int,
        val done: Int,
        val saved: Int,
        val skipped: Int,
        val failed: Int,
        val bytes: Long,
        val active: Int
    ) {
        val pending: Int get() = (total - done).coerceAtLeast(0)
        val finished: Boolean get() = total > 0 && done >= total
    }

    private data class Task(val baseUrl: String, val file: BleFile)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<Task>(Channel.UNLIMITED)
    private val cancelled = AtomicBoolean(false)
    private val idleNotified = AtomicBoolean(false)

    private val total = AtomicInteger()
    private val done = AtomicInteger()
    private val saved = AtomicInteger()
    private val skipped = AtomicInteger()
    private val failed = AtomicInteger()
    private val bytes = AtomicLong()
    private val active = AtomicInteger()

    private var workers: List<Job>? = null

    /** worker 数量，钳在 1..16，避免用户填 999 把眼镜端打挂。 */
    val workerCount: Int = concurrency.coerceIn(1, MAX_CONCURRENCY)

    @Synchronized
    private fun ensureWorkers() {
        if (workers != null) return
        workers = (1..workerCount).map {
            scope.launch {
                for (task in queue) {
                    active.incrementAndGet()
                    try {
                        process(task)
                    } finally {
                        active.decrementAndGet()
                        done.incrementAndGet()
                        emitProgress()
                    }
                }
            }
        }
    }

    /** 投喂一批待下载项；可多次调用（分页场景）。 */
    fun submit(baseUrl: String, files: List<BleFile>) {
        if (files.isEmpty()) return
        ensureWorkers()
        total.addAndGet(files.size)
        idleNotified.set(false)
        emitProgress()
        files.forEach { queue.trySend(Task(baseUrl, it)) }
    }

    fun snapshot(): Snapshot = Snapshot(
        total = total.get(),
        done = done.get(),
        saved = saved.get(),
        skipped = skipped.get(),
        failed = failed.get(),
        bytes = bytes.get(),
        active = active.get()
    )

    /** 中断进行中的下载，队列里剩余的会被 worker 直接丢弃。 */
    fun cancelAll() {
        cancelled.set(true)
    }

    fun shutdown() {
        cancelled.set(true)
        queue.close()
        scope.cancel()
        workers = null
    }

    private suspend fun process(task: Task) {
        if (cancelled.get()) return
        val file = task.file
        val name = fileNameOf(file)
        val target = File(targetDir, name)

        if (name in excludedNames) {
            skipped.incrementAndGet()
            listener.onSkipped(name, null)
            return
        }

        if (target.exists() && target.length() > 0) {
            // 按 media_id + 大小判断；只按文件名会把不同照片误判为「已存在」（§14.2）
            val declared = if (file.size64 > 0) file.size64 else file.size.toLong()
            if (declared <= 0L || target.length() == declared) {
                skipped.incrementAndGet()
                listener.onSkipped(name, null)
                return
            }
            target.delete()
        }

        var lastError: String? = null
        for (attempt in 0..maxRetries) {
            if (cancelled.get()) return
            try {
                val result = fetch(task.baseUrl, file.id, target)
                if (result.skipped) {
                    skipped.incrementAndGet()
                    listener.onSkipped(name, result.meta.id)
                    return
                }
                if (result.size > 0) {
                    saved.incrementAndGet()
                    bytes.addAndGet(result.size)
                    listener.onSaved(file, name, result.size, result.meta)
                    return
                }
                lastError = "读到 0 字节"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
                if (attempt < maxRetries) delay(RETRY_BACKOFF_MS shl attempt)
            }
        }
        failed.incrementAndGet()
        listener.onFailed(file, lastError ?: "未知错误")
    }

    /** 单张下载结果：落盘字节数 + 解析出的元数据（业务 `id` 用于回传 photo_id）。 */
    private data class FetchResult(
        val size: Long,
        val meta: PhotoMeta,
        /** 解析出 `photo_id` 后判定为本地已有照片，已丢弃临时文件。 */
        val skipped: Boolean = false
    )

    /** 下载到临时文件，成功后原子改名；返回落盘字节数与元数据。 */
    private fun fetch(baseUrl: String, id: Int, target: File): FetchResult {
        val temp = File(target.parentFile, "${target.name}$TEMP_SUFFIX")
        var connection: HttpURLConnection? = null
        try {
            connection = URL("$baseUrl/raw/image/$id").openConnection() as HttpURLConnection
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.instanceFollowRedirects = true
            connection.useCaches = false
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) throw IOException("HTTP $code")

            connection.inputStream.use { input ->
                temp.outputStream().use { output -> copyChecked(input, output) }
            }

            val size = temp.length()
            if (size <= 0) {
                temp.delete()
                return FetchResult(0, PhotoMeta())
            }

            // 结构损坏才判失败（走重试）；业务 JSON 缺失只是降级，不影响落盘。
            val meta = PhotoMetaReader.read(temp).getOrElse { error ->
                temp.delete()
                throw IOException("JPEG 结构损坏：${error.message}")
            }.let { base ->
                // 文件名 / 列表 id 的交叉校验只追加告警，不影响落盘
                base.copy(warnings = base.warnings + PhotoMetaReader.crossCheck(base, target.name, id))
            }

            // 业务 photo_id 已存在 → 这是同一张照片换了 media_id 再次出现，丢弃临时文件
            val duplicate = meta.id != null && meta.id in existingPhotoIds
            if (duplicate) {
                temp.delete()
                return FetchResult(0, meta, skipped = true)
            }

            listener.onParsed(target.name, meta)

            // rename 在多数文件系统上是原子的；失败就退回覆盖复制
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            // 元数据另存一份 sidecar，方便离线对账；写失败不影响照片落盘，也不重试
            runCatching { PhotoMetaReader.writeSidecar(target, meta, id) }
            return FetchResult(size, meta)
        } catch (e: Exception) {
            temp.delete()
            throw e
        } finally {
            connection?.disconnect()
        }
    }

    /** 带取消检查的流复制，避免用户点「断开」后还要等当前大图读完。 */
    private fun copyChecked(input: InputStream, output: OutputStream) {
        val buffer = ByteArray(BUFFER_SIZE)
        while (true) {
            if (cancelled.get()) throw CancellationException("cancelled")
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
        }
    }

    private fun emitProgress() {
        val snapshot = snapshot()
        listener.onProgress(snapshot)
        if (snapshot.finished && idleNotified.compareAndSet(false, true)) {
            listener.onIdle(snapshot)
        }
    }

    companion object {
        const val DEFAULT_CONCURRENCY = 4
        const val MAX_CONCURRENCY = 4
        private const val DEFAULT_RETRIES = 2
        private const val RETRY_BACKOFF_MS = 300L
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val BUFFER_SIZE = 64 * 1024
        private const val TEMP_SUFFIX = ".part"

        fun fileNameOf(file: BleFile): String {
            val raw = file.name
            if (raw.isNotBlank() && raw.contains('.')) return raw
            val stamp = if (file.time > 0) file.time else System.currentTimeMillis()
            return "IMG_$stamp.jpg"
        }
    }
}

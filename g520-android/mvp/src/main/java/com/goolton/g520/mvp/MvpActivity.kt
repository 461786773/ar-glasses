package com.goolton.g520.mvp

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.gson.Gson
import com.goolton.g520.core.eeg.*
import com.goolton.g520.core.media.*
import com.google.gson.JsonParser
import com.goolton.ble.GDBleConfig
import com.goolton.ble.GDBleDevice
import com.goolton.ble.GDBleListener
import com.goolton.ble.GDBleSdk
import com.goolton.ble.protocol.Action
import com.goolton.ble.protocol.BleFile
import com.goolton.ble.protocol.BleMsg
import com.goolton.ble.protocol.CMD
import com.goolton.ble.protocol.NetConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Collections
import java.util.Date
import java.util.LinkedHashSet
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
/**
 * G520 最小 MVP 测试台，一屏四件事：
 *
 * ① 蓝牙连接（广播名可在界面上改，默认 ARGlasses-0058）
 * ② 请求眼镜打开流媒体（Wi-Fi 媒体）服务，拿 NetConfig 并 /health 探活
 * ③ 请求照片组（viewMedia 分页），原图经 HTTP 落盘到应用私有目录
 * ④ 接收眼镜主动推送的脑电/情绪 UDP 包，格式 `{"eeg":21,"es":4}`
 *
 * 这个模块只做链路验证，不做设计稿还原。
 */
class MvpActivity : AppCompatActivity() {

    private enum class State { OFFLINE, SCANNING, CONNECTING, ONLINE }

    private data class MediaPage(
        val page: Int = 0,
        val pageSize: Int = 0,
        val total: Int = 0,
        val totalPages: Int = 0,
        val hasNext: Boolean = false
    )

    // 视图
    private lateinit var tvPill: TextView
    private lateinit var tvBle: TextView
    private lateinit var etBleName: EditText
    private lateinit var btnConnect: Button
    private lateinit var tvService: TextView
    private lateinit var btnService: Button
    private lateinit var tvPhoto: TextView
    private lateinit var tvPhotoList: TextView
    private lateinit var btnPhotos: Button
    private lateinit var etConcurrency: EditText
    private lateinit var cbNotify: CheckBox
    private lateinit var btnNotify: Button
    private lateinit var tvEegEndpoint: TextView
    private lateinit var btnEeg: Button
    private lateinit var tvEegValue: TextView
    private lateinit var tvEegState: TextView
    private lateinit var tvEegRaw: TextView
    private lateinit var tvLog: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gson = Gson()

    private val logLines = ArrayDeque<String>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private val dateStamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)

    private var state = State.OFFLINE
    private var netConfig: NetConfig? = null
    private var baseUrl: String? = null
    private var healthOk = false
    private var gotConfig = false

    private var querying = false
    private var glassesTotal = 0
    private var downloadedThisRun = 0
    private var lastPhotoUiAt = 0L
    private var downloader: PhotoDownloader? = null

    /**
     * 本轮待回传的业务 photo_id（EXIF `id`，如 `b004_i001`）。
     *
     * 用 LinkedHashSet 去重并保持下载顺序；媒体 `file.id` 绝不进这里。
     */
    private val collectedPhotoIds = Collections.synchronizedSet(LinkedHashSet<String>())

    /** 仅用于日志统计，不进报文。 */
    private val failedCount = AtomicInteger()
    private val missingIdCount = AtomicInteger()
    private var eegReceiver: EegUdpReceiver? = null
    @Volatile
    private var eegGeneration = 0
    private var eegRequestId: String? = null
    private var eegSessionId: String? = null
    private var eegPackets = 0
    private var eegBadPackets = 0
    private var eegLostPackets = 0
    private var eegLastSeq = -1L
    private var eegError: String? = null
    private var lastEegLogAt = 0L
    private var eegLogFile: File? = null

    /** 最近一次收到的情绪值；用于界面显示，缺 es 的包不覆盖。 */
    private var eegEmotion = 0

    private val scanTimeout = Runnable {
        if (state != State.ONLINE) {
            setState(State.OFFLINE)
            log("未找到广播名包含「${targetName()}」的设备")
            toast("未找到 ${targetName()}")
        }
    }

    private val connectTimeout = Runnable {
        if (state != State.ONLINE) {
            setState(State.OFFLINE)
            log("连接超时")
            toast(getString(R.string.fail_timeout))
        }
    }

    private val serviceTimeout = Runnable {
        if (!gotConfig) {
            tvService.text = "没有收到 NetConfig（${SERVICE_TIMEOUT_MS / 1000}s 超时）"
            log("startWifiService 未回 NetConfig")
        }
    }

    private val photoTimeout = Runnable {
        if (querying) {
            querying = false
            tvPhoto.text = "获取照片组超时（${PHOTO_TIMEOUT_MS / 1000}s 无完整回包）"
            log("viewMedia 超时")
        }
    }

    private val listener = object : GDBleListener {
        override fun onScanStateChanged(scanning: Boolean) {
            log("扫描状态=$scanning")
        }

        override fun onDeviceFound(device: GDBleDevice) {
            if (state == State.ONLINE || state == State.CONNECTING) return
            val name = device.name ?: return
            val target = targetName()
            // 扫描到的其它设备也打一行，方便确认附近都有谁在广播
            log("扫描到设备 $name ${device.address} rssi=${device.rssi}")
            if (!name.contains(target, ignoreCase = true)) return
            handler.removeCallbacks(scanTimeout)
            GDBleSdk.stopScan()
            log("命中目标 $name，开始连接")
            runOnUiThread { setState(State.CONNECTING) }
            GDBleSdk.connect(device)
            handler.postDelayed(connectTimeout, CONNECT_TIMEOUT_MS)
        }

        override fun onConnectionStateChanged(connected: Boolean) {
            runOnUiThread {
                handler.removeCallbacks(connectTimeout)
                if (connected) {
                    log("GATT 已连接")
                    setState(State.ONLINE)
                    startWifiService(auto = true)
                } else {
                    val wasOnline = state == State.ONLINE
                    downloader?.cancelAll()
                    baseUrl = null
                    netConfig = null
                    healthOk = false
                    log("GATT 已断开")
                    setState(State.OFFLINE)
                    // 连接已断，eeg_stop 发不出去，只关本地接收端
                    if (eegReceiver != null) stopEeg()
                    tvService.text = "连接已断开，服务需要重新启动"
                    if (wasOnline) toast(getString(R.string.disconnected))
                }
            }
        }

        override fun onMessageReceived(message: BleMsg) {
            log("BLE 消息 action=${message.action} cmd=${message.cmd}")
            if (message.cmd == CMD.ERROR) {
                runOnUiThread {
                    toast("眼镜返回错误：${message.action}")
                    log("错误回包 action=${message.action}")
                }
                return
            }
            when (message.action) {
                Action.WIFI_SERVICE_START -> runOnUiThread { handleWifiConfig(message) }
                Action.WIFI_SERVICE_STOP -> runOnUiThread {
                    baseUrl = null
                    healthOk = false
                    gotConfig = false
                    tvService.text = "眼镜已停止流媒体服务"
                }
                Action.VIEW_MEDIA -> runOnUiThread { handleMediaPage(message) }
                Action.APP_DATA -> runOnUiThread { handleEegAppData(message) }
                else -> Unit
            }
        }

        override fun onRawMessageReceived(json: String) {
            log("原始 JSON ${json.take(300)}")
        }

        override fun onFileReceived(absolutePath: String) {
            log("文件回调 $absolutePath")
        }

        override fun onError(error: Throwable) {
            log("蓝牙错误 ${error.message}")
            runOnUiThread { toast(error.message ?: "蓝牙出错") }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_mvp)

        tvPill = findViewById(R.id.tv_pill)
        tvBle = findViewById(R.id.tv_ble)
        etBleName = findViewById(R.id.et_ble_name)
        btnConnect = findViewById(R.id.btn_connect)
        tvService = findViewById(R.id.tv_service)
        btnService = findViewById(R.id.btn_service)
        tvPhoto = findViewById(R.id.tv_photo)
        tvPhotoList = findViewById(R.id.tv_photo_list)
        btnPhotos = findViewById(R.id.btn_photos)
        etConcurrency = findViewById(R.id.et_concurrency)
        cbNotify = findViewById(R.id.cb_notify)
        btnNotify = findViewById(R.id.btn_notify)
        tvEegEndpoint = findViewById(R.id.tv_eeg_endpoint)
        btnEeg = findViewById(R.id.btn_eeg)
        tvEegValue = findViewById(R.id.tv_eeg_value)
        tvEegState = findViewById(R.id.tv_eeg_state)
        tvEegRaw = findViewById(R.id.tv_eeg_raw)
        tvLog = findViewById(R.id.tv_log)

        etBleName.setText(
            getSharedPreferences(PREFS, MODE_PRIVATE)
                .getString(KEY_DEVICE_NAME, null)
                ?: DEFAULT_DEVICE_NAME
        )
        etConcurrency.setText(
            getSharedPreferences(PREFS, MODE_PRIVATE)
                .getString(KEY_CONCURRENCY, null)
                ?.toIntOrNull()
                ?.coerceIn(1, PhotoDownloader.MAX_CONCURRENCY)
                ?.toString()
                ?: PhotoDownloader.DEFAULT_CONCURRENCY.toString()
        )

        btnConnect.setOnClickListener {
            saveDeviceName()
            when (state) {
                State.ONLINE -> GDBleSdk.disconnect("user")
                State.SCANNING -> cancelScan()
                State.CONNECTING -> Unit
                State.OFFLINE -> ensurePermission { startScan() }
            }
        }
        btnService.setOnClickListener { startWifiService(auto = false) }
        btnPhotos.setOnClickListener { requestPhotos() }
        btnNotify.setOnClickListener { notifyGlasses(auto = false) }
        btnEeg.setOnClickListener { if (eegReceiver != null) stopEeg() else startEeg() }
        findViewById<Button>(R.id.btn_copy_log).setOnClickListener { copyLog() }
        findViewById<Button>(R.id.btn_clear_log).setOnClickListener {
            logLines.clear()
            tvLog.text = ""
        }

        GDBleSdk.init(this, GDBleConfig())
        GDBleSdk.addListener(listener)

        setState(State.OFFLINE)
        updateLocalPhotoSummary()
        log("MVP 启动，目标广播名「${targetName()}」")
    }

    override fun onPause() {
        saveDeviceName()
        super.onPause()
    }

    override fun onDestroy() {
        GDBleSdk.removeListener(listener)
        if (GDBleSdk.isConnected()) GDBleSdk.stopWifiService()
        stopEeg()
        downloader?.shutdown()
        downloader = null
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // ---------- ① 连接 ----------

    /** 界面上可改的广播名，留空则回到默认值。 */
    private fun targetName(): String =
        etBleName.text.toString().trim().ifEmpty { DEFAULT_DEVICE_NAME }

    private fun saveDeviceName() {
        val concurrency = etConcurrency.text.toString().trim().toIntOrNull()
            ?.coerceIn(1, PhotoDownloader.MAX_CONCURRENCY)
            ?: PhotoDownloader.DEFAULT_CONCURRENCY
        getSharedPreferences(PREFS, MODE_PRIVATE)
            .edit()
            .putString(KEY_DEVICE_NAME, targetName())
            .putString(KEY_CONCURRENCY, concurrency.toString())
            .apply()
    }

    private fun startScan() {
        if (!GDBleSdk.isBluetoothEnabled()) {
            toast(getString(R.string.fail_bt_off))
            log("蓝牙未开启")
            return
        }
        setState(State.SCANNING)
        log("开始扫描，目标广播名包含「${targetName()}」")
        GDBleSdk.startScan(SCAN_DURATION_MS)
        handler.postDelayed(scanTimeout, SCAN_DURATION_MS + 1_200L)
    }

    private fun cancelScan() {
        handler.removeCallbacks(scanTimeout)
        GDBleSdk.stopScan()
        setState(State.OFFLINE)
        log("取消扫描")
    }

    private fun ensurePermission(block: () -> Unit) {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            block()
        } else {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), REQUEST_BLE)
        }
    }

    private fun requiredPermissions(): List<String> {
        val permissions = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions += Manifest.permission.BLUETOOTH_SCAN
            permissions += Manifest.permission.BLUETOOTH_CONNECT
        }
        return permissions
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_BLE) return
        val granted = grantResults.isNotEmpty() && grantResults.all {
            it == PackageManager.PERMISSION_GRANTED
        }
        if (granted) {
            startScan()
        } else {
            setState(State.OFFLINE)
            showPermissionDialog()
        }
    }

    private fun setState(next: State) {
        state = next
        when (next) {
            State.OFFLINE -> {
                tvPill.text = getString(R.string.pill_offline)
                tvPill.setBackgroundResource(R.drawable.pill_bg)
                btnConnect.text = getString(R.string.connect)
                btnConnect.isEnabled = true
                btnConnect.setBackgroundResource(R.drawable.btn_primary)
                btnConnect.setTextColor(ContextCompat.getColor(this, android.R.color.white))
                btnService.isEnabled = false
                btnPhotos.isEnabled = false
                tvBle.text = "未连接。点「连接眼镜」按「${targetName()}」扫描。"
            }
            State.SCANNING -> {
                tvPill.text = getString(R.string.pill_scanning)
                tvPill.setBackgroundResource(R.drawable.pill_bg)
                btnConnect.text = getString(R.string.cancel)
                btnConnect.isEnabled = true
                btnConnect.setBackgroundResource(R.drawable.btn_secondary)
                btnConnect.setTextColor(ContextCompat.getColor(this, R.color.on_surface))
                btnService.isEnabled = false
                btnPhotos.isEnabled = false
                tvBle.text = "正在搜索广播名包含「${targetName()}」的设备…"
            }
            State.CONNECTING -> {
                tvPill.text = getString(R.string.pill_connecting)
                tvPill.setBackgroundResource(R.drawable.pill_bg)
                btnConnect.text = getString(R.string.connect)
                btnConnect.isEnabled = false
                btnService.isEnabled = false
                btnPhotos.isEnabled = false
            }
            State.ONLINE -> {
                tvPill.text = getString(R.string.pill_online)
                tvPill.setBackgroundResource(R.drawable.pill_online_bg)
                tvPill.setTextColor(ContextCompat.getColor(this, R.color.success))
                btnConnect.text = getString(R.string.disconnect)
                btnConnect.isEnabled = true
                btnConnect.setBackgroundResource(R.drawable.btn_secondary)
                btnConnect.setTextColor(ContextCompat.getColor(this, R.color.on_surface))
                btnService.isEnabled = true
                btnPhotos.isEnabled = true
                tvBle.text = "GATT 已连接「${targetName()}」。"
            }
        }
        if (next != State.ONLINE) {
            tvPill.setTextColor(ContextCompat.getColor(this, R.color.on_surface_variant))
        }
    }

    // ---------- ② 流媒体服务 ----------

    private fun startWifiService(auto: Boolean) {
        if (state != State.ONLINE) {
            toast(getString(R.string.need_connect))
            return
        }
        healthOk = false
        gotConfig = false
        baseUrl = null
        tvService.text = "正在请求 startWifiService…"
        log(if (auto) "连接后自动请求 startWifiService" else "手动请求 startWifiService")
        GDBleSdk.startWifiService()
        handler.removeCallbacks(serviceTimeout)
        handler.postDelayed(serviceTimeout, SERVICE_TIMEOUT_MS)
        btnService.text = getString(R.string.service_restart)
    }

    private fun handleWifiConfig(message: BleMsg) {
        val raw = message.data?.data ?: run {
            log("WIFI_SERVICE_START 没有 data")
            return
        }
        log("NetConfig $raw")
        val config = runCatching { gson.fromJson(raw, NetConfig::class.java) }.getOrNull()
        if (config == null || config.ip.isBlank() || config.port <= 0) {
            runOnUiThread {
                tvService.text = "NetConfig 不完整：$raw"
                toast("流媒体服务配置不完整")
            }
            return
        }
        netConfig = config
        baseUrl = "http://${config.ip}:${config.port}"
        gotConfig = true
        handler.removeCallbacks(serviceTimeout)

        runOnUiThread {
            val exp = if (config.exp > 0) {
                SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(config.exp))
            } else "无"
            tvService.text = "NetConfig ip=${config.ip} port=${config.port} token=${config.token.take(8)}… exp=$exp\n正在 /health 探活…"
            // 注意：这个 ip 是眼镜的，脑电要用手机自己的 Wi-Fi IP，不要混用
        }

        io.launch {
            val ok = waitServiceReady(config.ip, config.port)
            handler.post {
                healthOk = ok
                if (ok) {
                    tvService.text = "服务就绪 ${baseUrl}\nGET /health → 200"
                    log("流媒体服务就绪 $baseUrl")
                    requestPhotos()
                } else {
                    tvService.text = "服务不通 ${baseUrl}\n/health 3 秒内未返回 200，检查手机与眼镜是否同网"
                    log("/health 探活失败")
                    toast("流媒体服务未就绪")
                }
            }
        }
    }

    private suspend fun waitServiceReady(ip: String, port: Int, timeoutMs: Long = 3_000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var wait = 120L
        while (System.currentTimeMillis() < deadline) {
            if (checkHealth(ip, port)) return true
            delay(wait)
            wait = (wait * 1.5f).toLong().coerceAtMost(350L)
        }
        return false
    }

    private fun checkHealth(ip: String, port: Int): Boolean = try {
        val connection = URL("http://$ip:$port/health").openConnection() as HttpURLConnection
        connection.connectTimeout = 350
        connection.readTimeout = 350
        connection.useCaches = false
        val code = connection.responseCode
        connection.disconnect()
        code == HttpURLConnection.HTTP_OK
    } catch (e: Exception) {
        false
    }

    // ---------- ③ 照片组 ----------

    private fun requestPhotos() {
        if (state != State.ONLINE) {
            toast(getString(R.string.need_connect))
            return
        }
        if (querying) return
        if (baseUrl == null) {
            log("服务地址为空，先重新启动服务")
            startWifiService(auto = false)
            return
        }
        glassesTotal = 0
        downloadedThisRun = 0
        collectedPhotoIds.clear()
        failedCount.set(0)
        missingIdCount.set(0)
        tvPhotoList.visibility = View.GONE
        restartDownloader()
        queryPage(1)
    }

    /**
     * 把本轮下载结果回执发给眼镜。
     *
     * 走 `GDBleSdk.sendMessage(BleMsg)`：外层 `action=app_data` / `pkg=com.goolton.eegservice`
     * 由 SDK 序列化，业务 JSON 放 `Payload.data`，眼镜端从 `message.data?.data` 取。
     * 不要用 `sendRawJson` —— 那是原样写入，缺外层信封。
     *
     * 报文只保留 `cmd` + `photo_ids` 两个字段：`photo_id` 只取 EXIF 业务 `id`
     * （如 `b004_i001`），没拿到业务 id 的照片不进 `photo_ids`。
     */
    private fun notifyGlasses(auto: Boolean) {
        if (state != State.ONLINE) {
            if (!auto) toast(getString(R.string.need_connect))
            log("回执未发送：蓝牙未连接")
            return
        }
        val photoIds = collectedPhotoIds.toList()
        val failed = failedCount.get()
        val missing = missingIdCount.get()
        if (photoIds.isEmpty()) {
            if (failed == 0 && missing == 0) {
                if (!auto) toast("还没有下载记录，先取一次照片组")
                log("回执未发送：本轮没有下载结果")
            } else {
                // 没有可用的业务 id，发空数组没有意义
                log("回执未发送：本轮没有可回传的 photo_id（失败 $failed · 缺业务 id $missing）")
                if (!auto) toast("没有可回传的 photo_id（缺少 EXIF 业务 id）")
            }
            return
        }
        val json = PhotoReport.build(photoIds)
        val message = PhotoReport.message(json)
        log("通知眼镜 ${if (auto) "（自动）" else "（手动）"} action=${message.action} pkg=${message.pkg}：$json")
        val error = PhotoReport.send(photoIds)
        if (error != null) {
            log("回执发送失败：${error.message}")
            if (!auto) toast("回执发送失败：${error.message}")
        } else {
            log(
                "回执已发出 · photo_ids=${photoIds.size} 个" +
                    (if (failed > 0) " · 另有 $failed 张下载失败" else "") +
                    (if (missing > 0) " · 另有 $missing 张缺业务 id" else "")
            )
            if (!auto) toast("已通知眼镜：${photoIds.size} 张已下载")
        }
    }

    /** 每次请求照片组重建下载器，并发数取界面上的值，超过上限按上限跑。 */
    private fun restartDownloader() {
        downloader?.shutdown()
        val requested = etConcurrency.text.toString().trim().toIntOrNull()
            ?: PhotoDownloader.DEFAULT_CONCURRENCY
        val created = PhotoDownloader(
            targetDir = receivedDir(),
            listener = downloadListener,
            concurrency = requested
        )
        downloader = created
        if (requested != created.workerCount) {
            etConcurrency.setText(created.workerCount.toString())
            log("并发数 $requested 超出范围，按 ${created.workerCount} 执行")
        }
        log("下载器就绪，并发 ${created.workerCount}")
    }

    private val downloadListener = object : PhotoDownloader.Listener {
        override fun onProgress(snapshot: PhotoDownloader.Snapshot) {
            val now = System.currentTimeMillis()
            if (now - lastPhotoUiAt < 200 && !snapshot.finished) return
            lastPhotoUiAt = now
            handler.post { renderDownloadProgress(snapshot) }
        }

        override fun onSaved(file: BleFile, name: String, size: Long, meta: PhotoMeta) {
            val photoId = meta.id
            if (photoId.isNullOrBlank()) {
                // 没有业务 id 就不能当 photo_id 回传
                missingIdCount.incrementAndGet()
                log("已存 $name $size B · 缺 EXIF 业务 id（media_id=${file.id}），不回传")
                return
            }
            collectedPhotoIds.add(photoId)
            log("已存 $name $size B · photo_id=$photoId（media_id=${file.id}）")
        }

        override fun onSkipped(name: String, photoId: String?) {
            // 已存在的图跳过，量大时不逐条刷屏
        }

        override fun onFailed(file: BleFile, reason: String) {
            failedCount.incrementAndGet()
            log("下载失败 media_id=${file.id} ${file.name}：$reason")
        }

        override fun onParsed(name: String, meta: PhotoMeta) {
            if (meta.fromJson) {
                log(
                    "元数据 $name id=${meta.id} path=${meta.path} emotion=${meta.emotion} " +
                        "ts=${meta.timestampMs} gps=${meta.lat},${meta.lon}"
                )
            } else {
                log("元数据 $name 无业务 JSON，EXIF 时间 ${meta.timestampMs ?: "-"}：${meta.warnings.joinToString("；")}")
            }
        }

        override fun onIdle(snapshot: PhotoDownloader.Snapshot) {
            handler.post {
                downloadedThisRun = snapshot.saved
                updateLocalPhotoSummary()
                if (!querying) {
                    toast("照片组 ${snapshot.total} 张 · 新下载 ${snapshot.saved} · 跳过 ${snapshot.skipped} · 失败 ${snapshot.failed}")
                }
                log("下载结束 共 ${snapshot.total} 新 ${snapshot.saved} 跳过 ${snapshot.skipped} 失败 ${snapshot.failed}")
                if (cbNotify.isChecked) notifyGlasses(auto = true)
            }
        }
    }

    private fun renderDownloadProgress(snapshot: PhotoDownloader.Snapshot) {
        val mb = snapshot.bytes / 1024.0 / 1024.0
        tvPhoto.text = buildString {
            append("下载中 ${snapshot.done}/${snapshot.total}")
            append(" · 并发 ${downloader?.workerCount ?: 0}")
            append(" · 成功 ${snapshot.saved}")
            if (snapshot.skipped > 0) append(" · 跳过 ${snapshot.skipped}")
            if (snapshot.failed > 0) append(" · 失败 ${snapshot.failed}")
            append(String.format(Locale.US, " · %.1f MB", mb))
        }
    }

    private fun queryPage(page: Int) {
        querying = true
        tvPhoto.text = "正在请求照片组 page=$page …"
        handler.removeCallbacks(photoTimeout)
        handler.postDelayed(photoTimeout, PHOTO_TIMEOUT_MS)
        log("viewMedia(image, page=$page, size=$PAGE_SIZE)")
        GDBleSdk.viewMedia(MEDIA_TYPE_IMAGE, page, PAGE_SIZE)
    }

    private fun handleMediaPage(message: BleMsg) {
        val pageInfo = message.data?.data?.let { raw ->
            runCatching { gson.fromJson(raw, MediaPage::class.java) }.getOrNull()
        }
        val files = message.data?.fileList.orEmpty()
            .filter { (it.type.isBlank() || it.type == MEDIA_TYPE_IMAGE) && it.id != 0 }
        glassesTotal = maxOf(glassesTotal, pageInfo?.total ?: 0)
        log("VIEW_MEDIA 本页 ${files.size} 张 total=${pageInfo?.total} hasNext=${pageInfo?.hasNext}")
        files.take(3).forEach { log("  · id=${it.id} ${it.name} ${it.size}B") }

        val base = baseUrl
        if (files.isNotEmpty() && base != null) {
            downloader?.submit(base, files)
        }

        if (pageInfo?.hasNext == true) {
            queryPage((pageInfo.page) + 1)
        } else {
            handler.removeCallbacks(photoTimeout)
            querying = false
            updateLocalPhotoSummary()
            val snapshot = downloader?.snapshot()
            if (snapshot == null || snapshot.finished) {
                toast("照片组 ${glassesTotal} 张，本次新下载 ${snapshot?.saved ?: 0} 张")
            }
        }
    }

    private fun fileNameOf(file: BleFile): String = PhotoDownloader.fileNameOf(file)


    private fun receivedDir(): File {
        // 模拟器/部分机型上外部目录可能创建失败，退到内部私有目录
        val external = getExternalFilesDir("g520")
        val root = if (external != null && (external.exists() || external.mkdirs())) {
            external
        } else {
            File(filesDir, "g520")
        }
        val dir = File(root, "received")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun localPhotos(): List<File> = receivedDir().listFiles()
        ?.filter { it.isFile && isImage(it.name) }
        ?.sortedByDescending { it.lastModified() }
        ?: emptyList()

    private fun isImage(name: String): Boolean {
        val lower = name.lowercase(Locale.US)
        return lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png")
    }

    private fun updateLocalPhotoSummary() {
        val local = localPhotos()
        val extra = if (glassesTotal > 0) " · 眼镜端 ${glassesTotal} 张" else ""
        tvPhoto.text = "本地已存 ${local.size} 张$extra · 本次新下载 $downloadedThisRun 张"
        if (local.isEmpty()) {
            tvPhotoList.visibility = View.GONE
            return
        }
        tvPhotoList.visibility = View.VISIBLE
        tvPhotoList.text = local.take(6).joinToString("\n") {
            "· ${it.name}  ${it.length() / 1024} KB"
        }
    }

    // ---------- ④ 脑电 UDP（眼镜主动推送） ----------

    /**
     * 开始采集：先绑本地端口，绑成功后才能拿到真实端口，再把端口通过
     * `eeg_start` 告诉眼镜；之后只是被动收包，本端不发任何 UDP。
     */
    private fun startEeg() {
        if (state != State.ONLINE) {
            toast(getString(R.string.need_connect))
            return
        }
        if (eegReceiver != null) {
            toast("采集已在进行中")
            return
        }
        val endpoint = WifiEndpointResolver.resolve(this).getOrElse { error ->
            val reason = error.message ?: error.javaClass.simpleName
            toast("找不到 Wi-Fi 地址：$reason")
            log("EEG 启动失败：$reason")
            return
        }
        log("EEG 使用网卡 ${endpoint.ip}")

        eegPackets = 0
        eegBadPackets = 0
        eegLostPackets = 0
        eegLastSeq = -1L
        eegEmotion = 0
        eegError = null
        eegRequestId = null
        eegSessionId = null
        val logFile = File(logDir(), "eeg-${dateStamp.format(Date())}.log")
        eegLogFile = logFile
        io.launch {
            runCatching {
                logFile.appendText("# ${Date()} eeg 眼镜推流，本机 ${endpoint.ip}，格式 JSON {eeg, es}\n")
            }
        }

        val generation = ++eegGeneration
        val receiver = EegUdpReceiver(endpoint, object : EegUdpReceiver.Listener {
            override fun onBound(ip: String, port: Int) {
                if (generation != eegGeneration) return
                handler.post {
                    if (generation != eegGeneration) return@post
                    tvEegEndpoint.text = "本机 $ip:$port"
                    tvEegState.text = "端口已就绪，正在下发 eeg_start…"
                    log("UDP 已绑定 $ip:$port，准备下发 eeg_start")
                    sendEegStart(ip, port)
                }
            }

            override fun onPacket(packet: EegPacket.Packet) {
                if (generation != eegGeneration) return
                eegPackets++
                when (packet) {
                    is EegPacket.Packet.Raw -> {
                        val seq = if (packet.seq != EegPacket.SEQ_UNKNOWN) packet.seq else eegPackets.toLong()
                        if (eegLastSeq >= 0) {
                            val delta = EegPacket.seqDelta(seq, eegLastSeq)
                            if (delta in 2 until Int.MAX_VALUE) eegLostPackets += (delta - 1).toInt()
                        }
                        eegLastSeq = seq
                        val last = packet.samples.lastOrNull()
                        val detail = packet.toLogString()
                        handler.post {
                            if (last != null) {
                                tvEegValue.text = String.format(Locale.US, "%.1f", last.toFloat())
                            }
                            tvEegRaw.text = buildString {
                                append("raw seq=").append(packet.seq)
                                append(" · rate=").append(packet.rate)
                                append(" · ${packet.samples.size} 点")
                                append(" · emotion=").append(eegEmotion)
                            }
                            renderEegStatus()
                        }
                        log("UDP 包 #$eegPackets $detail")
                        val now = System.currentTimeMillis()
                        val line = buildString {
                            append(now)
                            append(' ').append(packet.samples.size)
                            append(' ').append(packet.samples.lastOrNull()?.toString() ?: "-")
                            append(' ').append(eegEmotion)
                        }
                        io.launch { runCatching { eegLogFile?.appendText("$line\n") } }
                    }
                    is EegPacket.Packet.Result -> {
                        if (packet.seq != EegPacket.SEQ_UNKNOWN) eegLastSeq = packet.seq
                        if (packet.valid) packet.emotion?.let { eegEmotion = it }
                        val detail = packet.toLogString()
                        handler.post {
                            tvEegRaw.text = buildString {
                                append("result seq=").append(packet.seq)
                                append(" · emotion=").append(packet.emotion?.toString() ?: "-")
                                append(" · confidence=").append(packet.confidence?.toString() ?: "-")
                                append(" · artifact=").append(packet.artifact?.toString() ?: "-")
                                append(" · valid=").append(packet.valid)
                            }
                            renderEegStatus()
                        }
                        log("UDP 包 #$eegPackets $detail")
                    }
                }
            }

            override fun onRejected(reason: String) {
                if (generation != eegGeneration) return
                eegBadPackets++
                val now = System.currentTimeMillis()
                if (now - lastEegLogAt > 500) {
                    lastEegLogAt = now
                    log("UDP 包被丢弃：$reason")
                }
                handler.post {
                    if (generation != eegGeneration) return@post
                    tvEegState.text = "收到无效包（$reason）· 已丢弃 $eegBadPackets 个"
                }
            }

            override fun onError(error: Throwable) {
                if (generation != eegGeneration) return
                eegError = error.message ?: error.javaClass.simpleName
                log("UDP 错误 $eegError")
            }

            override fun onStopped() {
                // 旧会话的收尾回调不能动新会话的状态
                if (generation != eegGeneration) return
                handler.post {
                    if (generation != eegGeneration) return@post
                    eegReceiver = null
                    updateEegButton(false)
                    val suffix = eegError?.let { " · 最后错误：$it" } ?: ""
                    tvEegState.text = "已停止 · 共收到 $eegPackets 包$suffix"
                    log("UDP 停止，共 $eegPackets 包")
                }
            }
        })
        eegReceiver = receiver
        updateEegButton(true)
        tvEegValue.text = "—"
        tvEegRaw.text = "等待眼镜推送的 UDP 包…"
        tvEegState.text = "正在绑定 UDP 端口…"
        receiver.start()
    }

    /** 状态栏：采集中 · N 包 · 情绪 E · 丢 X · 坏 Y · 时间（§4.6 统计口径）。 */
    private fun renderEegStatus() {
        tvEegState.text = buildString {
            append("采集中 · $eegPackets 包")
            append(" · 情绪 $eegEmotion")
            if (eegLostPackets > 0) append(" · 丢 $eegLostPackets")
            if (eegBadPackets > 0) append(" · 坏 $eegBadPackets")
            append(" · ${timeFormat.format(Date())}")
        }
    }

    /** 端口绑好之后才能发：ip / port 必须是本机 socket 的实际值。 */
    private fun sendEegStart(ip: String, port: Int) {
        val requestId = UUID.randomUUID().toString()
        val sessionId = UUID.randomUUID().toString()
        eegRequestId = requestId
        eegSessionId = sessionId
        val message = EegCommands.startMessage(ip, port, requestId, sessionId)
        log("下发 eeg_start ${EegCommands.describe(message)}")
        val error = EegCommands.send(message)
        if (error != null) {
            log("eeg_start 发送失败：${error.message}")
            toast("eeg_start 发送失败：${error.message}")
            return
        }
        tvEegState.text = "已下发 eeg_start（$ip:$port），等待眼镜推流…"
    }

    private fun stopEeg() {
        val receiver = eegReceiver
        eegReceiver = null
        // 让旧会话的回调失效，避免关闭过程中的 onStopped 影响下一次开始
        eegGeneration++
        val sessionId = eegSessionId
        if (sessionId != null && state == State.ONLINE) {
            val message = EegCommands.stopMessage(sessionId)
            log("下发 eeg_stop ${EegCommands.describe(message)}")
            EegCommands.send(message)
        }
        eegSessionId = null
        eegRequestId = null
        receiver?.close()
        updateEegButton(false)
        if (receiver != null) {
            val suffix = eegError?.let { " · 最后错误：$it" } ?: ""
            tvEegState.text = "已停止 · 共收到 $eegPackets 包$suffix"
            log("UDP 停止，共 $eegPackets 包")
        }
    }

    private fun updateEegButton(running: Boolean) {
        btnEeg.text = if (running) getString(R.string.eeg_stop) else getString(R.string.eeg_start)
        btnEeg.setBackgroundResource(if (running) R.drawable.btn_secondary else R.drawable.btn_primary)
        btnEeg.setTextColor(
            ContextCompat.getColor(this, if (running) R.color.on_surface else android.R.color.white)
        )
    }

    /**
     * 眼镜端 EEG 事件（`eeg_status` / `eeg_first_packet`）的外层结构尚未确认：
     * 这里只把原始 JSON 完整打出来，不做状态机判断，等眼镜端给出字段定义再补。
     */
    private fun handleEegAppData(message: BleMsg) {
        val raw = message.data?.data
        if (raw.isNullOrBlank()) {
            log("APP_DATA 无内容 pkg=${message.pkg}")
            return
        }
        log("APP_DATA pkg=${message.pkg} ${raw.take(500)}")
        tvEegRaw.text = raw.take(600)
        val event = runCatching {
            val obj = JsonParser.parseString(raw).asJsonObject
            obj.get("event")?.takeIf { it.isJsonPrimitive }?.asString
                ?: obj.get("cmd")?.takeIf { it.isJsonPrimitive }?.asString
        }.getOrNull()
        if (event != null) {
            tvEegState.text = "眼镜事件 $event"
            log("眼镜事件 $event")
        }
    }

    // ---------- 日志 ----------

    private fun log(message: String) {
        val line = "${timeFormat.format(Date())}  $message"
        Log.d(TAG, line)
        runOnUiThread {
            logLines.addLast(line)
            while (logLines.size > LOG_LINES) logLines.removeFirst()
            tvLog.text = logLines.joinToString("\n")
        }
    }

    private fun copyLog() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("g520-log", logLines.joinToString("\n")))
        toast(getString(R.string.log_copied))
    }

    private fun logDir(): File {
        val dir = File(filesDir, "logs")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    // ---------- 通用 ----------

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun showPermissionDialog() {
        AlertDialog.Builder(this)
            .setTitle(R.string.permission_title)
            .setMessage(R.string.permission_body)
            .setNegativeButton(R.string.later, null)
            .setPositiveButton(R.string.go_settings) { _, _ ->
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", packageName, null)
                    }
                )
            }
            .show()
    }

    companion object {
        private const val TAG = "G520Mvp"
        private const val REQUEST_BLE = 41
        private const val DEFAULT_DEVICE_NAME = "ARGlasses-0058"
        private const val PREFS = "g520mvp"
        private const val KEY_DEVICE_NAME = "ble_name"
        private const val KEY_CONCURRENCY = "download_concurrency"
        private const val MEDIA_TYPE_IMAGE = "image"
        private const val PAGE_SIZE = 100
        private const val SCAN_DURATION_MS = 10_000L
        private const val CONNECT_TIMEOUT_MS = 12_000L
        private const val SERVICE_TIMEOUT_MS = 8_000L
        private const val PHOTO_TIMEOUT_MS = 20_000L
        private const val LOG_LINES = 200
    }
}

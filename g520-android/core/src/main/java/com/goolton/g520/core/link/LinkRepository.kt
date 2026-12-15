package com.goolton.g520.core.link

import android.content.Context
import android.util.Log
import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.goolton.ble.GDBleDevice
import com.goolton.ble.GDBleListener
import com.goolton.ble.GDBleSdk
import com.goolton.ble.protocol.Action
import com.goolton.ble.protocol.BleFile
import com.goolton.ble.protocol.BleMsg
import com.goolton.ble.protocol.CMD
import com.goolton.ble.protocol.NetConfig
import com.goolton.g520.core.model.FailReason
import com.goolton.g520.core.model.ScannedDevice
import com.goolton.g520.core.model.LinkState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.net.HttpURLConnection
import java.net.URL

data class MediaPageInfo(
    val page: Int = 1,
    val pageSize: Int = 0,
    val total: Int = 0,
    val totalPages: Int = 0,
    val hasNext: Boolean = false
)

sealed interface LinkEvent {
    data class MediaPage(val files: List<BleFile>, val info: MediaPageInfo) : LinkEvent
    data class ProtocolError(val action: Action?) : LinkEvent
    data class AppData(val json: String) : LinkEvent
    data class WifiConfig(val ip: String, val port: Int) : LinkEvent
    data object Disconnected : LinkEvent
    data object WifiStopped : LinkEvent
}

/**
 * 蓝牙链路的唯一入口（§3.3）。
 *
 * UI 不直接碰 [GDBleSdk]；扫描 / 连接 / Wi-Fi 服务 / 探活 / 超时都收敛在这里。
 * 媒体分页与眼镜主动推回的 APP_DATA 通过 [events] 发出，由媒体层和 EEG 会话消费。
 */
class LinkRepository(context: Context) {

    private val appContext = context.applicationContext
    private val gson = Gson()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow<LinkState>(LinkState.Offline)
    val state: StateFlow<LinkState> = _state.asStateFlow()

    /**
     * 扫描到的候选设备，按 RSSI 从强到弱。
     *
     * 不再按名称自动匹配连接：用户看到列表后自己选，避免现场多台眼镜时连错。
     */
    private val _scanResults = MutableStateFlow<List<ScannedDevice>>(emptyList())
    val scanResults: StateFlow<List<ScannedDevice>> = _scanResults.asStateFlow()

    /** 设备名 → 对象，便于选择后直接 connect。 */
    private val deviceMap = HashMap<String, GDBleDevice>()

    private val _events = MutableSharedFlow<LinkEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<LinkEvent> = _events.asSharedFlow()

    private var scanJob: Job? = null
    private var connectJob: Job? = null
    private var serviceJob: Job? = null

    /** 重连后眼镜不重发 NetConfig，但服务仍活着；保留地址先探活（§14.2）。 */
    private var cachedBaseUrl: String? = null

    @Volatile
    private var currentDeviceName: String = ""

    private val listener = object : GDBleListener {
        override fun onScanStateChanged(scanning: Boolean) {
            Log.d(TAG, "scan=$scanning")
        }

        override fun onDeviceFound(device: GDBleDevice) {
            if (_state.value !is LinkState.Scanning) return
            val name = device.name?.trim().orEmpty()
            Log.d(TAG, "扫描到设备 ${name.ifBlank { "(无名)" }} ${device.address} rssi=${device.rssi}")

            // 收集所有设备供用户选择；按地址去重，保留最新 RSSI
            deviceMap[device.address] = device
            val merged = deviceMap.values
                .map { ScannedDevice(it.name?.trim().orEmpty(), it.address, it.rssi) }
                .sortedByDescending { it.rssi }
            _scanResults.value = merged
        }

        override fun onConnectionStateChanged(connected: Boolean) {
            scope.launch {
                if (connected) {
                    Log.i(TAG, "[link] GATT 已连接 device=$currentDeviceName，请求媒体服务")
                    connectJob?.cancel()
                    _state.value = LinkState.Connected(currentDeviceName)
                    useCachedBaseUrlOrStartService()
                } else {
                    Log.d(TAG, "GATT 已断开")
                    connectJob?.cancel()
                    serviceJob?.cancel()
                    _state.value = LinkState.Offline
                    _events.emit(LinkEvent.Disconnected)
                }
            }
        }

        override fun onMessageReceived(message: BleMsg) {
            scope.launch {
                val payload = message.data?.data
                Log.i(
                    TAG,
                    "[ble] ← action=${message.action} cmd=${message.cmd}" +
                        if (payload.isNullOrBlank()) "" else " data=$payload"
                )
                if (message.cmd == CMD.ERROR) {
                    _events.emit(LinkEvent.ProtocolError(message.action))
                    return@launch
                }
                when (message.action) {
                    Action.WIFI_SERVICE_START -> handleWifiConfig(message)
                    Action.WIFI_SERVICE_STOP -> {
                        cachedBaseUrl = null
                        if (_state.value is LinkState.MediaReady) {
                            _state.value = LinkState.Connected(currentDeviceName)
                        }
                        _events.emit(LinkEvent.WifiStopped)
                    }
                    Action.VIEW_MEDIA -> handleMediaPage(message)
                    Action.APP_DATA -> payload?.let { _events.emit(LinkEvent.AppData(it)) }
                    else -> Unit
                }
            }
        }

        override fun onRawMessageReceived(json: String) {
            Log.d(TAG, "raw=$json")
        }

        override fun onFileReceived(absolutePath: String) {
            Log.d(TAG, "file=$absolutePath")
        }

        override fun onError(error: Throwable) {
            Log.e(TAG, "蓝牙错误", error)
        }
    }

    init {
        GDBleSdk.addListener(listener)
    }

    /**
     * 开始扫描。
     *
     * 扫描只负责把发现的设备交给 UI，由用户在列表里按名称与 RSSI 自行点选，
     * 因此这里不需要目标名称，也不做「名称未填」这类前置校验。
     */
    fun startScan() {
        if (!GDBleSdk.isBluetoothEnabled()) {
            _state.value = LinkState.Failed(FailReason.BLUETOOTH_OFF)
            return
        }
        scanJob?.cancel()
        connectJob?.cancel()
        runCatching { GDBleSdk.stopScan() }
        deviceMap.clear()
        _scanResults.value = emptyList()
        _state.value = LinkState.Scanning
        GDBleSdk.startScan(SCAN_DURATION_MS)
        scanJob = scope.launch {
            delay(SCAN_DURATION_MS + 1_200L)
            if (_state.value is LinkState.Scanning) {
                runCatching { GDBleSdk.stopScan() }
                _state.value = LinkState.Failed(FailReason.NOT_FOUND)
            }
        }
    }

    /**
     * 连接用户从列表里点选的设备。
     *
     * 扫描到点选之间设备可能已消失，所以只按地址查缓存；
     * 查不到就提示重新搜索，不拿名字去猜。
     */
    fun connectTo(device: ScannedDevice) {
        val target = deviceMap[device.address]
        if (target == null) {
            Log.w(TAG, "设备 ${device.address} 已不在本次扫描结果中，需重新搜索")
            _state.value = LinkState.Failed(FailReason.NOT_FOUND)
            return
        }
        scanJob?.cancel()
        runCatching { GDBleSdk.stopScan() }
        currentDeviceName = device.displayName
        _state.value = LinkState.Connecting
        Log.i(TAG, "连接选定设备 ${device.displayName} ${device.address}")
        GDBleSdk.connect(target)
        connectJob?.cancel()
        connectJob = scope.launch {
            delay(CONNECT_TIMEOUT_MS)
            if (_state.value is LinkState.Connecting) {
                runCatching { GDBleSdk.disconnect("timeout") }
                _state.value = LinkState.Failed(FailReason.TIMEOUT)
            }
        }
    }

    fun cancelScan() {
        scanJob?.cancel()
        runCatching { GDBleSdk.stopScan() }
        if (_state.value is LinkState.Scanning || _state.value is LinkState.Connecting) {
            _state.value = LinkState.Offline
        }
    }

    fun disconnect() {
        scanJob?.cancel()
        connectJob?.cancel()
        serviceJob?.cancel()
        runCatching { GDBleSdk.stopScan() }
        runCatching { GDBleSdk.stopWifiService() }
        runCatching { GDBleSdk.disconnect("user") }
        cachedBaseUrl = null
        _state.value = LinkState.Offline
    }

    fun requestMedia(page: Int = 1, pageSize: Int = 100) {
        if (!GDBleSdk.isConnected()) return
        GDBleSdk.viewMedia(MEDIA_TYPE_IMAGE, page, pageSize)
    }

    fun send(message: BleMsg): Throwable? = try {
        if (!GDBleSdk.isConnected()) IllegalStateException("蓝牙未连接")
        else {
            GDBleSdk.sendMessage(message)
            null
        }
    } catch (e: Throwable) {
        e
    }

    fun isConnected(): Boolean = GDBleSdk.isConnected()

    /**
     * 按需请求（或复用）眼镜的媒体服务地址。
     *
     * 连接成功后只尝试过一次；若那次因眼镜端慢/未就绪而失败，
     * 相册刷新时需要能再次主动请求，否则永远停在「服务未就绪」。
     */
    fun requestMediaService() {
        if (!GDBleSdk.isConnected()) return
        scope.launch {
            val cached = cachedBaseUrl
            if (cached != null && withContext(Dispatchers.IO) { checkHealth(cached) }) {
                Log.i(TAG, "[media] 复用已有地址 $cached")
                _state.value = LinkState.MediaReady(cached, currentDeviceName)
                return@launch
            }
            startWifiService()
        }
    }

    fun currentBaseUrl(): String? = cachedBaseUrl

    private suspend fun useCachedBaseUrlOrStartService() {
        val cached = cachedBaseUrl
        // 调用方是 Main.immediate 作用域，必须显式切到 IO：
        // checkHealth 是阻塞式 HTTP（带重试，最长约 1 秒），
        // 直接跑会在「刚连上眼镜」那一帧卡住 UI。
        // 与 [requestMediaService] 里的写法保持一致。
        if (cached != null && withContext(Dispatchers.IO) { checkHealth(cached) }) {
            Log.d(TAG, "复用缓存的媒体服务地址 $cached")
            _state.value = LinkState.MediaReady(cached, currentDeviceName)
            return
        }
        startWifiService()
    }

    private fun startWifiService() {
        serviceJob?.cancel()
        Log.i(TAG, "[media] 发送 wifi_service_start，等待 NetConfig…")
        val err = runCatching { GDBleSdk.startWifiService() }.exceptionOrNull()
        if (err != null) {
            // 该调用返回 void，异常只能通过 onError 反映；这里兜一次同步异常
            Log.e(TAG, "[media] startWifiService 抛出异常", err)
        }
        serviceJob = scope.launch {
            delay(SERVICE_TIMEOUT_MS)
            if (_state.value !is LinkState.MediaReady) {
                Log.w(
                    TAG,
                    "[media] ${SERVICE_TIMEOUT_MS}ms 内未收到 NetConfig，" +
                        "照片同步不可用（脑电走 UDP 不受影响）"
                )
                _state.value = LinkState.Connected(currentDeviceName)
                _events.emit(LinkEvent.ProtocolError(Action.WIFI_SERVICE_START))
            }
        }
    }

    private suspend fun handleWifiConfig(message: BleMsg) {
        val raw = message.data?.data ?: return
        val config = runCatching { gson.fromJson(raw, NetConfig::class.java) }.getOrNull() ?: return
        if (config.ip.isBlank() || config.port <= 0) {
            _state.value = LinkState.Failed(FailReason.SERVICE_UNREACHABLE)
            return
        }
        val base = "http://${config.ip}:${config.port}"
        Log.d(TAG, "NetConfig $base")
        _events.emit(LinkEvent.WifiConfig(config.ip, config.port))
        val ok = withContext(Dispatchers.IO) { waitServiceReady(config.ip, config.port) }
        if (!ok) {
            _state.value = LinkState.Failed(FailReason.SERVICE_UNREACHABLE)
            return
        }
        serviceJob?.cancel()
        cachedBaseUrl = base
        _state.value = LinkState.MediaReady(base, currentDeviceName)
    }

    private suspend fun handleMediaPage(message: BleMsg) {
        val files = message.data?.fileList.orEmpty()
            .filter { (it.type.isBlank() || it.type == MEDIA_TYPE_IMAGE) && it.id != 0 }
        val info = parsePageInfo(message.data?.data)
        Log.d(TAG, "VIEW_MEDIA 本页 ${files.size} 张 page=${info.page} hasNext=${info.hasNext}")
        _events.emit(LinkEvent.MediaPage(files, info))
    }

    private fun parsePageInfo(raw: String?): MediaPageInfo {
        if (raw.isNullOrBlank()) return MediaPageInfo()
        return runCatching {
            val obj = JsonParser.parseString(raw).asJsonObject
            MediaPageInfo(
                page = obj.intOf("page"),
                pageSize = obj.intOf("pageSize", "page_size"),
                total = obj.intOf("total"),
                totalPages = obj.intOf("totalPages", "total_pages"),
                hasNext = obj.boolOf("hasNext", "has_next")
            )
        }.getOrDefault(MediaPageInfo())
    }

    private suspend fun waitServiceReady(ip: String, port: Int, timeoutMs: Long = 3_000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var wait = 120L
        while (System.currentTimeMillis() < deadline) {
            if (checkHealth("http://$ip:$port")) return true
            delay(wait)
            wait = (wait * 1.5f).toLong().coerceAtMost(350L)
        }
        return false
    }

    private fun checkHealth(baseUrl: String): Boolean = try {
        val connection = URL("$baseUrl/health").openConnection() as HttpURLConnection
        connection.connectTimeout = 350
        connection.readTimeout = 350
        connection.useCaches = false
        val code = connection.responseCode
        connection.disconnect()
        code == HttpURLConnection.HTTP_OK
    } catch (e: Exception) {
        false
    }

    private fun JsonObject.intOf(vararg keys: String): Int =
        keys.firstNotNullOfOrNull { key ->
            val element = get(key) ?: return@firstNotNullOfOrNull null
            if (element.isJsonNull) null else element.asInt
        } ?: 0

    private fun JsonObject.boolOf(vararg keys: String): Boolean =
        keys.firstNotNullOfOrNull { key ->
            val element = get(key) ?: return@firstNotNullOfOrNull null
            if (element.isJsonNull) null else element.asBoolean
        } ?: false

    companion object {
        private const val TAG = "G520Link"
        private const val MEDIA_TYPE_IMAGE = "image"
        private const val SCAN_DURATION_MS = 10_000L
        private const val CONNECT_TIMEOUT_MS = 12_000L
        private const val SERVICE_TIMEOUT_MS = 8_000L
    }
}

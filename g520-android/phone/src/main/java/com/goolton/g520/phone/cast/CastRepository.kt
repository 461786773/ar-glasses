package com.goolton.g520.phone.cast

import android.content.Context
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.goolton.g520.cast.proto.CastCommands
import com.goolton.g520.core.link.LinkEvent
import com.goolton.g520.core.link.LinkRepository
import com.goolton.g520.phone.BuildConfig
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * 眼镜画面在 Pad 端的唯一入口。
 *
 * 一次投屏 = 一条 BLE 控制（cast_start/stop）+ 一条 TCP 视频流（端口 8090）。
 * 链路 Wi-Fi 优先、USB 数据线兜底：先发 `cast_start`，眼镜在 `cast_status` 里
 * 回自己的 IPv4，Pad 按该地址直连；回执没带地址时回退数据线网关 192.168.42.129。
 *
 * 两条链路刻意解耦：BLE 断了视频照样能看，所以这里**不监听**
 * [LinkEvent.Disconnected] 去关流，只有眼镜明确 `cast_stop` 才收尾。
 */
class CastRepository(
    context: Context,
    private val link: LinkRepository
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val resolver = CastEndpointResolver(context.applicationContext)

    private val _state = MutableStateFlow<CastState>(CastState.Idle)
    val state: StateFlow<CastState> = _state.asStateFlow()

    @Volatile
    private var sessionJob: Job? = null

    @Volatile
    private var eventsJob: Job? = null

    @Volatile
    private var client: CastClient? = null

    @Volatile
    private var surface: Surface? = null

    @Volatile
    private var sessionId: String = ""

    @Volatile
    private var requestId: String = ""

    @Volatile
    private var currentTransport: CastTransport = CastTransport.WIFI

    /** 本次进入页面后的失败次数，用于让「重试」产生可观测的状态变化。 */
    private var failCount = 0

    /**
     * 握手 token 在仓库生命周期内固定。
     *
     * 眼镜会把 token 记到会话里：页面重建（旋转、重进）时若换新 token，
     * 眼镜还在原会话上，握手必然失败。固定 token 让重连走同一条会话，
     * 编码器也不必反复释放/重建。
     */
    private val token: String = UUID.randomUUID().toString().replace("-", "").take(16)

    /** 眼镜回 `LISTENING` 时完成，携带这次回执（含 ip / port）。 */
    private var listeningSignal: CompletableDeferred<CastCommands.Inbound.Status?>? = null

    private var lastIdrAt = 0L

    /**
     * 开始接收眼镜画面。
     *
     * 幂等：重复调用会先收掉上一次会话（不发 cast_stop，避免旋转屏幕时
     * 让眼镜反复释放/重建编码器）。真正停止请用 [stop]。
     */
    fun start(target: Surface) {
        cancelSession(sendStop = false)
        surface = target
        sessionId = UUID.randomUUID().toString()
        requestId = UUID.randomUUID().toString()
        val signal = CompletableDeferred<CastCommands.Inbound.Status?>()
        listeningSignal = signal
        _state.value = CastState.Preparing
        startEventCollector()

        sessionJob = scope.launch {
            Log.i(TAG, "[cast] cast_start session=$sessionId token=$token")
            val sendError = link.send(CastBle.start(token = token, requestId = requestId))
            if (sendError != null) {
                fail(CastFailure.BLE_OFFLINE, sendError.message)
                return@launch
            }

            // 正常应 1–2 s 内收到 LISTENING（携带眼镜地址）；没收到也继续尝试直连，
            // 兼容只开 TCP、不回状态的固件（此时走数据线网关兜底）
            val status = withTimeoutOrNull(LISTENING_TIMEOUT_MS) { signal.await() }
            if (!isActive) return@launch
            if (status == null) Log.w(TAG, "[cast] 等 LISTENING 超时或未带地址，回退数据线")

            val port = status?.port ?: CastCommands.DEFAULT_PORT
            val primary = resolver.endpointFor(ip = status?.ip, port = port)
            if (primary == null) {
                fail(CastFailure.NO_NETWORK, "眼镜未上报地址，且没有数据线通道")
                return@launch
            }
            // Wi-Fi 优先；上报地址连接失败（或没上报）时回退数据线网关
            val fallback = if (primary.transport == CastTransport.WIFI) {
                resolver.wiredEndpoint()?.copy(port = port)?.takeIf { it.host != primary.host }
            } else {
                null
            }
            val endpoints = listOfNotNull(primary, fallback)

            val targetSurface = surface
            if (targetSurface == null) {
                fail(CastFailure.TRANSPORT, "Surface 已销毁")
                return@launch
            }

            for ((index, endpoint) in endpoints.withIndex()) {
                if (!isActive) return@launch
                currentTransport = endpoint.transport
                Log.i(
                    TAG,
                    "[cast] 尝试 ${endpoint.host}:${endpoint.port} " +
                        "(${endpoint.transport.name}) network=${endpoint.network}"
                )
                _state.value = CastState.Connecting(endpoint.host, endpoint.transport)

                val hasFallback = index < endpoints.lastIndex
                var connected = false
                var retryWithFallback = false
                val attemptListener = object : CastClient.Listener {
                    override fun onConnected(width: Int, height: Int, fps: Int) {
                        connected = true
                        clientListener.onConnected(width, height, fps)
                    }

                    override fun onStreaming(width: Int, height: Int, fps: Int, frames: Long) =
                        clientListener.onStreaming(width, height, fps, frames)

                    override fun onNeedKeyframe() = clientListener.onNeedKeyframe()

                    override fun onEnded(reason: String) = clientListener.onEnded(reason)

                    override fun onFailed(failure: CastFailure, detail: String?) {
                        if (failure == CastFailure.TRANSPORT && !connected && hasFallback) {
                            Log.w(TAG, "[cast] ${endpoint.host} 连接失败，回退数据线：${detail ?: ""}")
                            retryWithFallback = true
                        } else {
                            clientListener.onFailed(failure, detail)
                        }
                    }
                }

                val c = CastClient(
                    host = endpoint.host,
                    port = endpoint.port,
                    token = token,
                    surface = targetSurface,
                    network = endpoint.network,
                    listener = attemptListener
                )
                client = c
                // 阻塞到对端关流或异常；结果都通过 listener 回到状态机
                c.run()
                if (!retryWithFallback) return@launch
                client = null
            }
        }
    }

    /** 用户退出投屏：先通知眼镜释放资源，再关本地连接。 */
    fun stop() {
        cancelSession(sendStop = true)
        _state.value = CastState.Idle
    }

    /**
     * **仅调试**：直连指定地址，跳过蓝牙与选路。
     *
     * 用途有两个：眼镜端协议联调时（眼镜端还没接 BLE）先在 Pad 上验解码链路；
     * 以及现场排查时用 `adb reverse` 把一路已知可用的流喂给 Pad。
     *
     * @return false 表示当前不是 debug 包，调用被忽略。
     */
    fun startDirect(target: Surface, host: String, port: Int = CastCommands.DEFAULT_PORT): Boolean {
        if (!BuildConfig.DEBUG) return false
        cancelSession(sendStop = false)
        surface = target
        sessionId = UUID.randomUUID().toString()
        _state.value = CastState.Preparing
        Log.i(TAG, "[cast] 调试直连 $host:$port")

        sessionJob = scope.launch {
            val targetSurface = surface ?: return@launch
            currentTransport = CastTransport.WIFI
            _state.value = CastState.Connecting(host, currentTransport)
            val c = CastClient(
                host = host,
                port = port,
                token = token,
                surface = targetSurface,
                network = null,
                listener = clientListener
            )
            client = c
            c.run()
        }
        return true
    }

    /** 丢帧后请求一个 IDR；BLE 带宽很窄，做 400ms 节流。 */
    fun requestIdr() {
        val id = sessionId
        if (id.isEmpty()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastIdrAt < 400L) return
        lastIdrAt = now
        runCatching { link.send(CastBle.requestIdr(id)) }
    }

    // ---------- 会话内状态机 ----------

    private fun startEventCollector() {
        eventsJob?.cancel()
        eventsJob = scope.launch {
            link.events.collect { event ->
                when (event) {
                    is LinkEvent.AppData -> onAppData(event.json)
                    // 眼镜端把未知/不支持的 cmd 回成 cmd=error。
                    // 投屏 App 还没上线时，cast_start 就走到这里。
                    is LinkEvent.ProtocolError -> {
                        if (_state.value is CastState.Preparing) {
                            fail(CastFailure.UNSUPPORTED, "cast_start 被拒（action=${event.action}）")
                        }
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun onAppData(json: String) {
        // 联调排查：打印眼镜回给 Pad 的原始 JSON
        Log.i(TAG, "[recv] json=$json")
        when (val message = CastCommands.parseInbound(json)) {
            is CastCommands.Inbound.Status -> {
                if (!acceptSession(message.sessionId, message.requestId)) return
                Log.i(
                    TAG,
                    "[cast] status=${message.state} ${message.width}x${message.height} " +
                        "port=${message.port} ip=${message.ip}"
                )
                when (message.state) {
                    CastCommands.STATE_LISTENING -> listeningSignal?.complete(message)
                    CastCommands.STATE_IDLE -> {
                        if (_state.value !is CastState.Idle && _state.value !is CastState.Failed) {
                            fail(CastFailure.STOPPED_BY_GLASSES, "cast_status=IDLE")
                        }
                    }
                }
            }

            is CastCommands.Inbound.Event -> {
                if (!acceptSession(message.sessionId, null)) return
                when (message.event) {
                    CastCommands.EVENT_STOPPED ->
                        fail(CastFailure.STOPPED_BY_GLASSES, message.message)
                    CastCommands.EVENT_ERROR ->
                        fail(CastFailure.TRANSPORT, message.message)
                    else -> Unit
                }
            }

            is CastCommands.Inbound.Failure -> onFailure(message)

            null -> Unit
        }
    }

    /**
     * 指令被拒的处理。
     *
     * `CAST_4504`（已在投屏中）不是故障：页面重建时眼镜往往还在上一轮会话上，
     * 而我们复用了同一个 token，直接去连即可复用现成的编码器与监听端口。
     */
    private fun onFailure(message: CastCommands.Inbound.Failure) {
        if (message.code == CastCommands.CODE_ALREADY_CASTING && _state.value is CastState.Preparing) {
            Log.i(TAG, "[cast] 眼镜已在投屏中，直接复用现有会话")
            listeningSignal?.complete(null)
            return
        }
        if (message.code == CastCommands.CODE_NO_NETWORK) {
            fail(CastFailure.NO_NETWORK, message.message)
            return
        }
        if (message.code == CastCommands.CODE_TETHER_UNAVAILABLE) {
            fail(CastFailure.TETHER_UNAVAILABLE, message.message)
            return
        }
        fail(CastFailure.UNSUPPORTED, "${message.code}: ${message.message}")
    }

    /**
     * 会话归属判定。
     *
     * 会话 id 由眼镜侧生成，Pad 发出的只是期望值；因此在 `Preparing` 阶段
     * 收到与本地不同的 id 时按“眼镜的新会话”接受并记下来，之后的回执就能对上。
     * 已经开始出画面后严格匹配，避免把别人的回执当自己的。
     */
    private fun acceptSession(id: String?, requestIdOfMessage: String?): Boolean {
        if (id == null) return true
        if (id == sessionId) return true
        val mine = requestIdOfMessage == null || requestIdOfMessage == requestId
        if (!mine) return false
        if (_state.value !is CastState.Preparing) return false
        Log.i(TAG, "[cast] 采用眼镜侧会话 id=$id")
        sessionId = id
        return true
    }

    private val clientListener = object : CastClient.Listener {

        override fun onConnected(width: Int, height: Int, fps: Int) {
            Log.i(TAG, "[cast] 握手完成 ${width}x$height fps=$fps（${currentTransport.name}）")
        }

        override fun onStreaming(width: Int, height: Int, fps: Int, frames: Long) {
            _state.value = CastState.Streaming(
                width = width,
                height = height,
                fps = fps,
                frames = frames,
                lastAtMs = SystemClock.elapsedRealtime(),
                transport = currentTransport
            )
        }

        override fun onNeedKeyframe() = requestIdr()

        override fun onEnded(reason: String) {
            Log.i(TAG, "[cast] 对端结束：$reason")
            fail(CastFailure.STOPPED_BY_GLASSES, reason)
        }

        override fun onFailed(failure: CastFailure, detail: String?) {
            fail(failure, detail)
        }
    }

    /**
     * 失败收尾：先把状态落定（界面立刻有反馈），再关连接、通知眼镜。
     * 允许多次调用，已处于 Failed 时直接返回，避免重复发 cast_stop。
     */
    private fun fail(failure: CastFailure, detail: String? = null) {
        if (_state.value is CastState.Failed || _state.value is CastState.Idle) return
        failCount++
        Log.w(TAG, "[cast] 失败：$failure ${detail ?: ""}（第 $failCount 次）")
        _state.value = CastState.Failed(failure, detail, attempt = failCount)

        client?.close()
        client = null
        sessionJob?.cancel()
        sessionJob = null
        eventsJob?.cancel()
        eventsJob = null
        listeningSignal = null
        surface = null

        val id = sessionId
        sessionId = ""
        // 眼镜端已主动停止时没必要再补一刀；其他失败要让它释放编码器
        if (id.isNotEmpty() && failure != CastFailure.STOPPED_BY_GLASSES) {
            runCatching { link.send(CastBle.stop(id)) }
        }
    }

    private fun cancelSession(sendStop: Boolean) {
        val id = sessionId
        client?.close()
        client = null
        sessionJob?.cancel()
        sessionJob = null
        eventsJob?.cancel()
        eventsJob = null
        listeningSignal = null
        surface = null
        sessionId = ""
        if (sendStop && id.isNotEmpty()) {
            Log.i(TAG, "[cast] cast_stop session=$id")
            runCatching { link.send(CastBle.stop(id)) }
        }
    }

    private companion object {
        private const val TAG = "G520CastRepo"

        /** 等 LISTENING 的上限。超时不失败，回退数据线直连。 */
        private const val LISTENING_TIMEOUT_MS = 6_000L
    }
}

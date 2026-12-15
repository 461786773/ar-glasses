package com.goolton.g520.core.eeg

import android.content.Context
import android.util.Log
import com.goolton.g520.core.chart.WaveRingBuffer
import com.goolton.g520.core.link.LinkEvent
import com.goolton.g520.core.link.LinkRepository
import com.goolton.g520.core.model.EegState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

/**
 * EEG 会话编排（§4.6）。
 *
 * 顺序不可变：解析 Wi-Fi 端点 → bind 端口 → 拿到真实端口 → 下发 `eeg_start`。
 * UDP 只收不发；会话用 generation 隔离，避免旧会话的回调把新会话状态改掉。
 *
 * 包格式见 [EegPacket]：`raw` 包给脑电波形（512 Hz，整包 `samples`），
 * `result` 包给情绪（约 1 包/秒，`valid=false` 时不取值）。
 */
class EegSession(
    context: Context,
    private val link: LinkRepository
) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * 原始脑电，30 秒窗口由图表按时间戳裁剪。
     *
     * 512 Hz × 30 s = 15360 点，取 16384 留约 1.9 秒余量。
     */
    val eegBuffer = WaveRingBuffer(RAW_CAPACITY)

    /** 情绪按秒落点，1800 点 = 30 分钟。 */
    val emotionBuffer = WaveRingBuffer(1800)

    private val _state = MutableStateFlow<EegState>(EegState.Idle)
    val state: StateFlow<EegState> = _state.asStateFlow()

    /** 最新一个脑电采样值（原始 16 位值，物理单位待驱动确认，见 §5.2）。 */
    @Volatile
    var latestEeg: Float? = null
        private set

    /** 最新一次有效情绪值。 */
    @Volatile
    var latestEmotion: Int? = null
        private set

    @Volatile
    var latestConfidence: Int? = null
        private set

    @Volatile
    var latestArtifact: Int? = null
        private set

    @Volatile
    var latestQuality: Int? = null
        private set

    /** 采样率，取最近一个 `raw` 包的 `rate`。 */
    @Volatile
    var sampleRate: Int = EegPacket.DEFAULT_RATE
        private set

    /** 通过校验的 `raw` 包数（脑电数据包）。 */
    @Volatile
    var rawPackets: Long = 0L
        private set

    /** 通过校验的 `result` 包数（情绪结果包）。 */
    @Volatile
    var resultPackets: Long = 0L
        private set

    /** 累计脑电采样点数。 */
    @Volatile
    var samplesTotal: Long = 0L
        private set

    @Volatile
    var badPackets: Long = 0L
        private set

    @Volatile
    var lostPackets: Long = 0L
        private set

    /** 通过校验且 `valid=true` 的 result 包数，用于在日志里判断算法是否在出结果。 */
    @Volatile
    var validResultPackets: Long = 0L
        private set

    /** 最近一次有效情绪值的时刻（毫秒），0 表示从未收到。 */
    @Volatile
    var lastValidEmotionAtMs: Long = 0L
        private set

    @Volatile
    var firstPacketAtMs: Long = 0L
        private set

    /** 兼容旧界面：总包数。 */
    val packets: Long get() = rawPackets + resultPackets

    /** 采集落盘（见 [EegRecorder]）；只在真实会话里打开。 */
    private val recorder = EegRecorder()

    /** 录制目录由外部注入，避免 :core 依赖 media 层。 */
    @Volatile
    var recordingDir: File? = null

    /** 最近一次落盘的录制文件，供界面提示「已保存」。 */
    @Volatile
    var lastRecording: File? = null
        private set

    private var receiver: EegUdpReceiver? = null
    private var sessionId: String? = null
    /**
     * 会话代次。主线程在 start/stop 时自增，UDP 线程据此丢弃旧会话的回调，
     * 因此必须是 [Volatile]——否则停表之后 UDP 线程可能长时间看不到新值。
     */
    @Volatile
    private var generation = 0
    private var lastFrameAtMs = 0L
    private var lastStatePushMs = 0L

    /**
     * 首包超时。
     *
     * 发出 `eeg_start` 后，若眼镜一直不推包（最常见原因是眼镜与 pad 不在同一个 Wi-Fi），
     * 状态会永远停在 [EegState.Preparing]：界面上按钮变成不可点的「采集中…」，
     * 用户既停不掉也重试不了，只能杀进程。超时后主动放弃并给出可执行的原因。
     */
    private var prepareTimeoutJob: Job? = null

    private var lastRawSeq = EegPacket.SEQ_UNKNOWN
    private var lastResultSeq = EegPacket.SEQ_UNKNOWN
    private var lastEmotionSecond = 0L

    private val watcher = scope.launch {
        while (isActive) {
            delay(1_000)
            val now = System.currentTimeMillis()
            val current = _state.value
            if (current is EegState.Streaming && lastFrameAtMs > 0 && now - lastFrameAtMs > STALL_MS) {
                _state.value = EegState.Stalled(lastFrameAtMs)
                Log.d(TAG, "3 秒无包，标记断流")
            }
        }
    }

    init {
        scope.launch {
            link.events.collect { event ->
                when (event) {
                    is LinkEvent.AppData -> handleAppData(event.json)
                    LinkEvent.Disconnected -> stopLocalOnly()
                    else -> Unit
                }
            }
        }
    }

    /** 开始真实会话。失败原因通过 [state] 暴露，不抛异常。 */
    fun start() {
        stop()
        val endpoint = WifiEndpointResolver.resolve(appContext).getOrElse { error ->
            Log.e(TAG, "[session] 无法开始：${error.message}")
            _state.value = EegState.Error(error.message ?: "没有可用的 Wi-Fi")
            return
        }
        val gen = ++generation
        sessionId = UUID.randomUUID().toString()
        resetCounters()
        // 落盘与采集同时开始：一次真实会话对应一个文件。
        // 没有可用目录时只降级为「不录制」，不影响采集本身。
        recordingDir?.let { dir ->
            recorder.start(dir)?.let { Log.i(TAG, "[record] 采集数据将保存为 ${it.name}") }
        }
        _state.value = EegState.Preparing
        Log.i(TAG, "[session] 开始会话 session=${sessionId} 本机Wi-Fi=${endpoint.ip}")

        val newReceiver = EegUdpReceiver(endpoint, object : EegUdpReceiver.Listener {
            override fun onBound(ip: String, port: Int) {
                if (gen != generation) return
                Log.i(TAG, "[udp] 已绑定 $ip:$port，准备下发 eeg_start")
                // test_mode / test_capture 已从固件删除（§7 第 4 条），不再下发
                val message = EegCommands.startMessage(ip, port, sessionId = sessionId!!)
                Log.i(TAG, "[ble] 发送 eeg_start → ${EegCommands.describe(message)}")
                val error = EegCommands.send(message)
                if (error != null) {
                    Log.e(TAG, "[ble] eeg_start 发送失败：${error.message}")
                    _state.value = EegState.Error(error.message ?: "下发 eeg_start 失败")
                }
            }

            override fun onPacket(packet: EegPacket.Packet) {
                if (gen != generation) return
                // 必须限定接收者：直接写 onPacket(packet) 会解析到本匿名对象自身的
                // 这个方法，形成无限递归并抛 StackOverflowError（曾导致开启采集即闪退）。
                this@EegSession.onPacket(packet, gen)
            }

            override fun onRejected(reason: String) {
                if (gen != generation) return
                badPackets++
                Log.w(TAG, "[udp] 包被丢弃（$badPackets）：$reason")
            }

            override fun onError(error: Throwable) {
                if (gen != generation) return
                Log.e(TAG, "[udp] 接收错误", error)
                _state.value = EegState.Error(error.message ?: "UDP 接收失败")
            }

            override fun onStopped() {
                if (gen != generation) return
                if (_state.value is EegState.Streaming) _state.value = EegState.Idle
            }
        })
        receiver = newReceiver
        newReceiver.start()

        // 首包没来就永远停在 Preparing：到点主动收尾，把「为什么没有数据」喊出来。
        // 状态推进到 Streaming 后这个任务仍在跑，届时判断状态不是 Preparing 会自行退出。
        prepareTimeoutJob?.cancel()
        prepareTimeoutJob = scope.launch {
            delay(PREPARE_TIMEOUT_MS)
            if (gen != generation) return@launch
            if (_state.value !is EegState.Preparing) return@launch
            Log.w(
                TAG,
                "[session] 等待首包超时（${PREPARE_TIMEOUT_MS}ms），放弃本次会话：" +
                    "眼镜未推流或与 pad 不在同一 Wi-Fi",
            )
            teardown(sendStop = true)
            _state.value = EegState.Error("${PREPARE_TIMEOUT_MS / 1000} 秒内未收到数据包")
        }
    }

    /**
     * 处理一个包。
     *
     * @param gen 这个包所属会话的代次。暂停/停止后仍可能有一个包已经在处理中，
     *   再往外推状态会把界面从 Idle 拉回 Streaming/Stalled，表现为
     *   「点了停止，按钮却还是停止采集」——所以推送状态前必须再校验一次代次。
     */
    private fun onPacket(packet: EegPacket.Packet, gen: Int = generation) {
        val now = System.currentTimeMillis()
        // 落盘判定只看录制器是否打开：它只在 start() 里打开，
        // 回放走 beginReplay()（先 stopLocalOnly() 关掉录制器），因此不会重复录。
        recorder.record(packet)
        when (packet) {
            is EegPacket.Packet.Raw -> {
                rawPackets++
                sampleRate = packet.rate
                countLost(packet.seq, lastRawSeq)?.let { lastRawSeq = it }
                if (packet.samples.isNotEmpty()) {
                    latestEeg = packet.samples.last().toFloat()
                    samplesTotal += packet.samples.size
                    eegBuffer.appendAll(packet.samples, packet.rate)
                }
                // raw 约 2 包/秒，逐包记录不会刷屏，但要打摘要而不是 256 个采样点
                if (rawPackets <= LOG_FIRST_PACKETS || rawPackets % LOG_EVERY_N_RAW == 0L) {
                    Log.d(
                        TAG,
                        "[raw] #$rawPackets seq=${packet.seq} rate=${packet.rate}Hz " +
                            "samples=${packet.samples.size} last=${latestEeg} " +
                            "total=$samplesTotal lost=$lostPackets"
                    )
                }
            }
            is EegPacket.Packet.Result -> {
                resultPackets++
                countLost(packet.seq, lastResultSeq)?.let { lastResultSeq = it }
                latestQuality = packet.quality
                if (packet.valid) {
                    packet.emotion?.let { emotion ->
                        latestEmotion = emotion
                        latestConfidence = packet.confidence
                        latestArtifact = packet.artifact
                        lastValidEmotionAtMs = now
                        // result 约 1 包/秒，仍按秒去重，避免重复包把曲线拉平
                        val second = now / 1000
                        if (second != lastEmotionSecond) {
                            lastEmotionSecond = second
                            emotionBuffer.append(emotion.toFloat())
                        }
                    }
                } else {
                    // 产品决定（2026-12-04）：无有效值时按 0 落点，让曲线保持连续。
                    //
                    // 代价已知：`emotion=0` 也是合法低值，两者在曲线上无法区分；
                    // 因此 `latestEmotion` **不**被置 0（否则数值区会显示假的 0），
                    // 只在缓冲里补一个 0 点，用于占位。
                    val second = now / 1000
                    if (second != lastEmotionSecond) {
                        lastEmotionSecond = second
                        emotionBuffer.append(0f)
                    }
                }
                // 有效与无效用不同级别，便于在 Logcat 里一眼区分
                if (packet.valid) {
                    Log.i(
                        TAG,
                        "[result] #$resultPackets seq=${packet.seq} emotion=${packet.emotion} " +
                            "confidence=${packet.confidence} artifact=${packet.artifact} " +
                            "quality=${packet.quality}"
                    )
                } else {
                    Log.d(
                        TAG,
                        "[result] #$resultPackets seq=${packet.seq} valid=false " +
                            "(emotion/confidence/artifact 均为 null) quality=${packet.quality} " +
                            "无效包累计=${resultPackets - validResultPackets}"
                    )
                }
                if (packet.valid) validResultPackets++
                if (resultPackets <= LOG_FIRST_PACKETS || resultPackets % LOG_EVERY_N_RESULT == 0L) {
                    Log.d(
                        TAG,
                        "[stats] raw=$rawPackets result=$resultPackets valid=$validResultPackets " +
                            "samples=$samplesTotal bad=$badPackets lost=$lostPackets " +
                            "rate=${sampleRate}Hz"
                    )
                }
            }
        }

        // 会话在这期间被停止/重启了：不再往外推状态。
        // 不校验的话，停止瞬间在途的一个包会把 Idle 改回 Streaming，
        // 界面于是继续显示「停止采集」，看起来像「点了停止没反应」。
        if (gen != generation) return

        lastFrameAtMs = now
        if (firstPacketAtMs == 0L) firstPacketAtMs = now
        if (now - lastStatePushMs >= 1_000L || _state.value !is EegState.Streaming) {
            lastStatePushMs = now
            _state.value = EegState.Streaming(packets, now)
        }
    }

    /**
     * 按无符号 32 位序号累计丢包，返回新的 lastSeq。
     *
     * 差值 > 2^31 视为乱序旧包，直接忽略；否则缺口计入 [lostPackets]。
     */
    private fun countLost(seq: Long, lastSeq: Long): Long? {
        if (seq == EegPacket.SEQ_UNKNOWN) return lastSeq
        if (lastSeq != EegPacket.SEQ_UNKNOWN) {
            val delta = EegPacket.seqDelta(seq, lastSeq)
            if (delta > 0 && delta < Int.MAX_VALUE) {
                if (delta > 1) lostPackets += delta - 1
            } else if (delta >= Int.MAX_VALUE) {
                // 乱序或回退，忽略本包序号
                return lastSeq
            }
        }
        return seq
    }

    private fun resetCounters() {
        eegBuffer.clear()
        emotionBuffer.clear()
        rawPackets = 0
        resultPackets = 0
        validResultPackets = 0
        lastValidEmotionAtMs = 0
        samplesTotal = 0
        badPackets = 0
        lostPackets = 0
        latestEeg = null
        latestEmotion = null
        latestConfidence = null
        latestArtifact = null
        latestQuality = null
        sampleRate = EegPacket.DEFAULT_RATE
        lastRawSeq = EegPacket.SEQ_UNKNOWN
        lastResultSeq = EegPacket.SEQ_UNKNOWN
        lastEmotionSecond = 0
        firstPacketAtMs = 0
        lastFrameAtMs = 0
    }

    fun stop() {
        teardown(sendStop = true)
        _state.value = EegState.Idle
    }

    /**
     * 收尾的公共部分：停接收、发 `eeg_stop`、落盘。
     *
     * 拆出来是因为「用户主动停止」与「等首包超时」都要做同样的清理，
     * 只是结束后的状态不同（[EegState.Idle] vs [EegState.Error]）。
     *
     * @param sendStop 是否向眼镜下发 `eeg_stop`。断线/回放时没有可用的 BLE，传 false。
     */
    private fun teardown(sendStop: Boolean) {
        generation++
        // 会话已经收尾，首包超时不能再把状态改回 Error
        prepareTimeoutJob?.cancel()
        prepareTimeoutJob = null
        receiver?.close()
        receiver = null
        val id = sessionId
        if (sendStop && id != null && link.isConnected()) {
            val message = EegCommands.stopMessage(id)
            Log.i(TAG, "[ble] 发送 eeg_stop → ${EegCommands.describe(message)}")
            EegCommands.send(message)
        }
        Log.i(TAG, "[session] 已停止 raw=$rawPackets result=$resultPackets valid=$validResultPackets")
        lastRecording = recorder.stop()
        sessionId = null
    }

    private fun stopLocalOnly() {
        teardown(sendStop = false)
        _state.value = EegState.Idle
    }

    // ---------- 回放（EegReplay 专用，不经过 BLE / UDP） ----------

    /**
     * 进入回放准备态：清掉上一次会话的数据与计数，界面切到 `Preparing`。
     *
     * 只清本地，**不下发** `eeg_stop`——回放时根本没有 BLE 连接，也不该动眼镜。
     */
    internal fun beginReplay() {
        stopLocalOnly()
        resetCounters()
        _state.value = EegState.Preparing
    }

    /**
     * 把一个回放包喂进**真实的数据通路**。
     *
     * 直接调用私有的 `onPacket`，因此环形缓冲、丢包统计、`raw`/`result` 分流、
     * 情绪按秒去重与「无效包落 0」等行为，与真机收到 UDP 时**完全一致**；
     * 不需要维护第二套「回放专用」逻辑。
     */
    internal fun ingestReplay(packet: EegPacket.Packet) {
        onPacket(packet)
    }

    /** 回放结束：清空缓冲并回到 `Idle`。 */
    internal fun endReplay() {
        resetCounters()
        _state.value = EegState.Idle
    }

    private fun handleAppData(json: String) {
        val event = runCatching {
            com.google.gson.JsonParser.parseString(json).asJsonObject.get("event")?.asString
        }.getOrNull()
        // 眼镜端上报的会话事件（eeg_status / eeg_first_packet / error）
        if (event != null) Log.i(TAG, "[event] $event ← $json")
    }

    /**
     * 情绪是否「当前有效」。
     *
     * `valid=false` 的包不会更新 [latestEmotion]，所以界面若一直显示旧值，
     * 看起来像实时数据，实际已停止更新。这里用「最近一次有效值距今多久」判断，
     * 超过 [emotionStaleMs] 就认为当前无有效情绪。
     */
    fun isEmotionFresh(nowMs: Long = System.currentTimeMillis()): Boolean {
        if (lastValidEmotionAtMs == 0L) return false
        return nowMs - lastValidEmotionAtMs <= emotionStaleMs
    }

    /**
     * 阈值：情绪包约 1 秒一条。
     *
     * 现在无有效值也会落 0 点，时间轴保持连续，此阈值只用于「数值区是否显示」，
     * 不再影响曲线断开（曲线已无缺口）。
     */
    var emotionStaleMs: Long = 3_000L

    /** 5 分钟差值：当前 - 300 秒前的秒级点；窗口未满返回 null。 */
    fun emotionDelta(): Int? {
        val current = latestEmotion ?: return null
        val past = emotionBuffer.valueSecondsAgo(300) ?: return null
        return current - past.toInt()
    }

    private companion object {
        private const val TAG = "G520Eeg"
        private const val STALL_MS = 3_000L

        /**
         * 等首包的上限。
         *
         * 真机首包通常在 1 秒内到达，留 10 秒是给「眼镜刚唤醒 + Wi-Fi 刚连上」的余量。
         * 超时既不该太长（用户要干等），也不能太短（把慢启动误判成失败）。
         */
        private const val PREPARE_TIMEOUT_MS = 10_000L

        /** 512 Hz × 30 s ≈ 15360，取 16384 留余量。 */
        private const val RAW_CAPACITY = 16_384

        /** 会话开始后的前若干个包都逐包打印，便于确认格式与首包时间。 */
        private const val LOG_FIRST_PACKETS = 10L

        /** 之后 raw 每 N 包打一次摘要（2 包/秒 × 5 = 约 2.5 秒一次）。 */
        private const val LOG_EVERY_N_RAW = 5L

        /** 之后 result 每 N 包打一次统计（1 包/秒 × 10 = 约 10 秒一次）。 */
        private const val LOG_EVERY_N_RESULT = 10L
    }
}

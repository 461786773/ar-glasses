package com.goolton.g520.core.eeg

import android.content.Context
import android.util.Log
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
import java.io.BufferedReader

/**
 * 录音回放：把真实抓包按原来的节奏重新灌进 [EegSession]，**不经过 BLE 与 UDP**。
 *
 * ## 为什么要它
 *
 * 现场演示、或眼镜不在手边时，界面是一屏空白，看不出波形与情绪的实际观感。
 * 回放让 Pad 用**真实录制数据**跑完整条链路：解析 → 环形缓冲 → 0.1–45 Hz 带通 →
 * 绘制 → 情绪聚合，与真机收到的数据走的是同一段代码（[EegSession.ingestReplay]
 * 直接调用真实包的同一个处理函数）。
 *
 * ## 素材
 *
 * 录制是每行一个完整 UDP JSON 包（与线上协议逐字节相同，因此复用 [EegPacket.parse]，
 * 不存在「回放格式」与「真实格式」两套解析）的 `.jsonl` 文件。来源见 [EegRecording]：
 *
 * - 内置样本：`assets/replay/` 目录下的 `.jsonl`
 * - 用户导入或历史采集：`getExternalFilesDir("g520")/recordings/` 目录下的 `.jsonl`
 *
 * 由用户在回放入口自行选择要播哪一段，不再写死单一路径。
 *
 * 内置样本 `eeg_pad_demo.jsonl` 来自 2026-12-05 16:37 的现场录制
 * （`g520-eeg-logs/live/bci_20261205_163725.jsonl`）：749 个 `raw` + 373 个
 * `result`，512 Hz，374 秒，`tick` 已按首包归零后按原顺序交错排列。
 *
 * 注意这批录制的 `result` **全部 `valid=false`**（固件当时没有输出情绪结果），
 * 所以回放时情绪数值区会一直显示「—」、曲线恒为零。这是素材本身的事实，
 * 不做任何伪造；需要看情绪曲线请选带 `valid=true` 的录制。
 *
 * 内置样本 `eeg_demo_rest_alpha.jsonl` 是**合成**的静息态素材（4 分钟，
 * 480 帧波形 / 240 条情绪，其中 216 条有效），由 `pc脚本/gen_replay_demo.py`
 * 按脑电的生理特征生成：1/f 背景、10 Hz α 纺锤（含两段睁眼抑制）、
 * 呼吸与电极漂移、眨眼（少量削顶）、肌电爆发；情绪值由 α 包络推导而非随机数。
 * 它同样走真实协议（字段、节奏、`valid` 语义都一致），因此适合用来
 * 观察波形与情绪曲线的观感，不必依赖现场录制。
 *
 * ## 节奏
 *
 * 按素材里每个包的 `tick`（毫秒）**差分**决定延时，所以回放速度与录制时完全一致：
 * `raw` 每 500 ms 一包、`result` 每 1000 ms 一包。不做倍速——图表窗口是按真实时间
 * 裁剪的（30 秒窗口），倍速会让窗口内塞进几十秒的数据，波形被横向压扁，观感失真。
 */
class EegReplay(
    context: Context,
    private val session: EegSession
) {

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var job: Job? = null

    /** 录制枚举与打开，统一走这里，回放本身不关心文件在哪。 */
    private val store: EegRecordingStore = EegRecordingStore(context)

    /** 当前正在回放的录制；空闲时为 null。界面用它显示「在放哪一段」。 */
    @Volatile
    var current: EegRecording? = null
        private set

    /**
     * 回放运行状态。
     *
     * 用 `StateFlow` 而不是普通字段：界面要靠它把「数据演示 / 真实连接」的
     * 切换按钮、状态胶囊、图表空态一起重绘；**自然播完**（不再有包投喂）
     * 也必须回调一次，否则界面会停在「播放中」。
     */
    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    val isRunning: Boolean get() = _running.value

    /** 可选录制的清单，供选择弹窗展示。 */
    fun recordings(): List<EegRecording> = store.list()

    /**
     * 开始回放一段录制。
     *
     * @return 成功开始返回 true；文件不存在或解析出空列表返回 false（并已记日志）。
     */
    fun start(recording: EegRecording): Boolean {
        stop()
        val packets = runCatching { load(recording) }.getOrElse { error ->
            Log.e(TAG, "[replay] 读取 ${recording.id} 失败：${error.message}")
            return false
        }
        if (packets.isEmpty()) {
            Log.e(TAG, "[replay] ${recording.id} 没有可用包")
            return false
        }

        current = recording
        _running.value = true
        session.beginReplay()
        Log.i(TAG, "[replay] 开始回放 ${recording.name}，共 ${packets.size} 包")

        job = scope.launch {
            var previousTick = packets.first().packet.tick
            var played = 0
            for (item in packets) {
                if (!isActive) break
                val tick = item.packet.tick
                // tick 是固件毫秒时间戳；回放按差分还原原始节奏
                if (tick >= 0 && previousTick >= 0) {
                    val delta = (tick - previousTick).coerceIn(0L, MAX_GAP_MS)
                    if (delta > 0) delay(delta)
                }
                previousTick = tick
                session.ingestReplay(item.packet)
                played++
            }
            Log.i(TAG, "[replay] 播放结束，共 $played 包")
            _running.value = false
            current = null
            session.endReplay()
        }
        return true
    }

    fun stop() {
        job?.cancel()
        job = null
        if (_running.value) {
            _running.value = false
            current = null
            session.endReplay()
            Log.i(TAG, "[replay] 已停止")
        }
    }

    private class Item(val packet: EegPacket.Packet)

    /** 逐行读取并用真实解析器解析；非法行跳过而不是整体失败。 */
    private fun load(recording: EegRecording): List<Item> {
        val out = ArrayList<Item>()
        var skipped = 0
        val reader = store.open(recording.id) ?: error("录制文件不存在：${recording.id}")
        reader.use { r: BufferedReader ->
            r.lineSequence().forEach { line ->
                val text = line.trim()
                if (text.isEmpty()) return@forEach
                when (val result = EegPacket.parse(text.toByteArray(Charsets.UTF_8))) {
                    is EegPacket.ParseResult.Ok -> out.add(Item(result.packet))
                    is EegPacket.ParseResult.Rejected -> skipped++
                }
            }
        }
        if (skipped > 0) Log.w(TAG, "[replay] 跳过 $skipped 行无法解析的内容")
        return out
    }

    private companion object {
        const val TAG = "G520EegReplay"

        /** 单次等待上限：素材里若有异常大的 tick 间隔，不让回放卡住。 */
        const val MAX_GAP_MS = 2_000L
    }
}

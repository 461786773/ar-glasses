package com.goolton.g520.core.eeg

import android.util.Log
import java.io.BufferedWriter
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 采集落盘：把一次真实会话收到的每个包**原样**写成一行 JSON。
 *
 * ## 为什么原样写
 *
 * 回放（[EegReplay]）解析的就是这种文件，用的是同一个 [EegPacket.parse]。
 * 落盘时不重新序列化、不加字段、不调整顺序，因此
 *
 * ```
 * 落盘 → [EegRecordingStore] 列出来 → 用户选它回放
 * ```
 *
 * 走的是与线上 UDP 完全相同的解析路径，不存在「录制格式」与「回放格式」两套东西。
 * 文件名 `bci_yyyyMMdd_HHmmss.jsonl` 也与历史 PC 脚本的命名一致，
 * 两者混在同一个目录里不会冲突。
 *
 * ## 何时录
 *
 * 只由 [EegSession.start] 打开，即**只在真实会话**里录。
 * 回放走 `beginReplay()`（内部先 `stopLocalOnly()`），不会打开录制器，
 * 所以不会出现「回放的数据又被录一遍」。
 *
 * ## 线程与可靠性
 *
 * 写入发生在 UDP 接收线程（约 3 行/秒：2 个 `raw` + 1 个 `result`），
 * 用带缓冲的 `BufferedWriter` 加锁即可，不值得为它开独立线程。
 * 每 [FLUSH_EVERY] 个包 flush 一次，兼顾「崩溃时少丢」与「少做系统调用」。
 *
 * 任何 IO 异常都只记一次日志并**自动停录**，绝不影响采集主流程——
 * 录不下来是次要问题，把脑电采集搞挂是严重问题。
 */
class EegRecorder {

    private val lock = Any()
    private var writer: BufferedWriter? = null
    private var file: File? = null
    private var pending = 0
    private var packetCount = 0
    private var failed = false

    /** 首/末包的 tick（固件毫秒），用于算录制时长；缺失时为 -1。 */
    private var firstTick = -1L
    private var lastTick = -1L

    /** 首/末包的系统时刻，tick 不可用时的兜底。 */
    private var firstWallMs = 0L
    private var lastWallMs = 0L

    /** 当前是否在录。 */
    @Volatile
    var isRecording: Boolean = false
        private set

    /** 正在写的文件；未录制时为 null。 */
    val currentFile: File? get() = file

    /**
     * 开始一段新录制。
     *
     * @param dir 落盘目录，通常取 [EegRecordingStore.dir]。
     * @return 新建的文件；已经开好或打开失败时返回 null。
     */
    fun start(dir: File): File? = synchronized(lock) {
        if (isRecording) return null
        failed = false

        val target = runCatching {
            if (!dir.exists()) dir.mkdirs()
            File(dir, nextName(dir))
        }.getOrElse { error ->
            Log.w(TAG, "无法创建录制文件：${error.message}")
            return null
        }

        val opened = runCatching {
            BufferedWriter(target.writer(Charsets.UTF_8), BUFFER_SIZE)
        }.getOrElse { error ->
            Log.w(TAG, "无法写入 ${target.name}：${error.message}")
            return null
        }

        writer = opened
        file = target
        pending = 0
        packetCount = 0
        firstTick = -1L
        lastTick = -1L
        firstWallMs = 0L
        lastWallMs = 0L
        isRecording = true
        Log.i(TAG, "开始录制 ${target.name}")
        target
    }

    /**
     * 记录一个包。非真实会话或未开始时静默忽略。
     *
     * 写成 `raw` 字段的原文——它已经是完整的一行 JSON。
     */
    fun record(packet: EegPacket.Packet) {
        if (!isRecording) return
        synchronized(lock) {
            val w = writer ?: return
            if (failed) return
            runCatching {
                w.write(packet.raw)
                w.write("\n")
                packetCount++
                val tick = packet.tick
                if (tick >= 0) {
                    if (firstTick < 0) firstTick = tick
                    lastTick = tick
                }
                val wall = System.currentTimeMillis()
                if (firstWallMs == 0L) firstWallMs = wall
                lastWallMs = wall
                pending++
                if (pending >= FLUSH_EVERY) {
                    w.flush()
                    pending = 0
                }
            }.onFailure { error ->
                // 只记一次，之后静默丢弃：磁盘满或拔卡时不要每分钟刷日志
                failed = true
                Log.e(TAG, "录制写入失败，已停止录制：${error.message}")
                runCatching { w.close() }
                writer = null
                isRecording = false
            }
        }
    }

    /**
     * 结束录制并落盘。
     *
     * 两种情况会丢弃文件：
     * - 一个包都没收到（连接失败、眼镜没推流）
     * - 时长不足 [MIN_DURATION_MS]（误连一下就断，留着只会堆碎文件）
     *
     * 落盘成功后按 [MAX_RECORDINGS] 清理最旧的自动录制。
     *
     * @return 实际写出的文件；被丢弃时返回 null。
     */
    fun stop(): File? {
        val finished: File?
        val count: Int
        val durationMs: Long
        synchronized(lock) {
            val w = writer ?: return null
            val target = file
            count = packetCount
            // tick 是固件毫秒时间戳，同一会话内可靠；缺失时退回系统时刻
            durationMs = if (firstTick >= 0 && lastTick > firstTick) {
                lastTick - firstTick
            } else if (firstWallMs > 0 && lastWallMs > firstWallMs) {
                lastWallMs - firstWallMs
            } else {
                0L
            }
            runCatching {
                w.flush()
                w.close()
            }.onFailure { Log.w(TAG, "关闭录制文件失败：${it.message}") }
            writer = null
            file = null
            isRecording = false
            pending = 0
            packetCount = 0
            finished = target
        }

        if (finished == null) return null
        if (count == 0 || failed) {
            // 空文件留在列表里只会让用户困惑，直接删掉
            runCatching { finished.delete() }
            Log.i(TAG, "${finished.name} 没有可用包，已删除")
            return null
        }
        if (durationMs < MIN_DURATION_MS) {
            runCatching { finished.delete() }
            Log.i(TAG, "${finished.name} 只有 ${durationMs}ms（< ${MIN_DURATION_MS}ms），已丢弃")
            return null
        }

        Log.i(
            TAG,
            "结束录制 ${finished.name}，共 $count 包 / ${durationMs / 1000} 秒" +
                "（${finished.length() / 1024} KB）"
        )
        prune(finished.parentFile)
        return finished
    }

    /**
     * 只保留最近 [MAX_RECORDINGS] 段**本应用录的**文件。
     *
     * 只认 [PREFIX] 开头的文件：用户从 PC 导入或通过「导入文件」进来的录制
     * （例如 `bci_20261205_163725.jsonl`）不会被自动清理删掉——那是用户的数据，
     * 删了无法恢复。
     */
    private fun prune(dir: File?) {
        if (dir == null) return
        val mine = runCatching {
            dir.listFiles()
                ?.filter { it.isFile && it.name.startsWith(PREFIX) && it.name.endsWith(EXT) }
                ?.sortedByDescending { it.lastModified() }
                .orEmpty()
        }.getOrElse { error ->
            Log.w(TAG, "清理旧录制失败：${error.message}")
            return
        }
        if (mine.size <= MAX_RECORDINGS) return

        mine.drop(MAX_RECORDINGS).forEach { old ->
            val deleted = runCatching { old.delete() }.getOrDefault(false)
            Log.i(TAG, "超出 $MAX_RECORDINGS 段，删除最旧的 ${old.name}（${deleted}）")
        }
    }

    /** `rec_yyyyMMdd_HHmmss.jsonl`；重名时追加序号。 */
    private fun nextName(dir: File): String {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        var target = File(dir, "$PREFIX$stamp$EXT")
        var index = 2
        while (target.exists()) {
            target = File(dir, "${PREFIX}${stamp}_$index$EXT")
            index++
        }
        return target.name
    }

    private companion object {
        const val TAG = "G520Recorder"
        const val BUFFER_SIZE = 32 * 1024

        /**
         * 文件名前缀。
         *
         * 特意与 PC 脚本的 `bci_` 区分开：本应用自动录制的文件可以被清理策略删除，
         * 用户导入的 `bci_*` 是个人数据，绝不能动。回放列表的 `displayName()`
         * 按 `\d{8}_\d{6}` 匹配，两种前缀都能正确显示成日期时间。
         */
        const val PREFIX = "rec_"
        const val EXT = ".jsonl"

        /** 每几个包 flush 一次；约 3 包/秒，即最多 3 秒数据有丢失风险。 */
        const val FLUSH_EVERY = 10

        /** 短于这个时长的录制视为误操作，直接丢弃。 */
        const val MIN_DURATION_MS = 10_000L

        /** 自动录制最多保留的段数，超出删最旧。 */
        const val MAX_RECORDINGS = 20
    }
}

package com.goolton.g520.core.eeg

import android.content.Context
import android.util.Log
import java.io.File
import java.io.InputStream
import java.util.Locale

/**
 * 一段可回放的脑电录制。
 *
 * 录制就是**每行一个原始 UDP JSON 包**的 `.jsonl` 文件（`raw` 与 `result` 混排，
 * 与线上协议逐字节相同），所以回放不需要单独的解析器，直接复用 [EegPacket.parse]。
 *
 * 两个来源：
 * - [Kind.ASSET] 随包内置的样本，装机即可用
 * - [Kind.FILE]  用户导入或历史采集后放进录制目录的文件
 */
data class EegRecording(
    val id: String,
    val name: String,
    val kind: Kind,
    val sizeBytes: Long,
    val durationMs: Long,
    val rawFrames: Int,
    val resultFrames: Int,
    val validResults: Int
) {

    enum class Kind {
        /** `assets/replay/` 下的内置样本。 */
        ASSET,

        /** 录制目录里的文件。 */
        FILE
    }

    /** 例如 `6 分 14 秒`；不足 1 分钟时只显示秒。 */
    val durationLabel: String
        get() {
            val totalSeconds = (durationMs / 1000).coerceAtLeast(0)
            val minutes = totalSeconds / 60
            val seconds = totalSeconds % 60
            return if (minutes > 0) "$minutes 分 $seconds 秒" else "$seconds 秒"
        }

    /** 例如 `1.1 MB`。 */
    val sizeLabel: String
        get() = when {
            sizeBytes >= 1024 * 1024 -> String.format(
                Locale.US, "%.1f MB", sizeBytes / 1024.0 / 1024.0
            )
            else -> String.format(Locale.US, "%.0f KB", sizeBytes / 1024.0)
        }

    /** 包数概要，用于在列表里快速判断这段录制是否含情绪结果。 */
    val framesLabel: String
        get() = if (resultFrames == 0) {
            "$rawFrames 帧波形"
        } else {
            "$rawFrames 帧波形 · $resultFrames 条情绪（有效 $validResults）"
        }

    /** 有情绪结果时才值得期待情绪曲线。 */
    val hasValidEmotion: Boolean get() = validResults > 0
}

/**
 * 录制的存放与枚举。
 *
 * ## 目录
 *
 * `getExternalFilesDir("g520")/recordings/`，即
 *
 * ```
 * /sdcard/Android/data/com.goolton.g520.phone/files/g520/recordings/
 * ```
 *
 * 用外部私有目录而不是 `filesDir`：**免 root 就能 adb push**，现场采集完直接把文件丢进去，
 * 不用重装 APK。写权限仍归应用自己，不涉及存储权限。
 *
 * ## 导入方式
 *
 * 1. `adb push xxx.jsonl /sdcard/Android/data/com.goolton.g520.phone/files/g520/recordings/`
 * 2. 应用内「导入文件」走系统文件选择器（[import]），拷进录制目录
 */
class EegRecordingStore(context: Context) {

    private val appContext = context.applicationContext

    /** 录制目录；不存在时创建。 */
    fun dir(): File {
        val root = appContext.getExternalFilesDir("g520") ?: appContext.filesDir
        val dir = File(root, "recordings")
        if (!dir.exists()) {
            // 创建失败不抛异常：list() 会返回空列表，由界面提示导入
            dir.mkdirs()
        }
        return dir
    }

    /**
     * 列出所有可回放的录制：内置样本在前，文件按修改时间倒序。
     *
     * 会读取每个文件的包数与时长，因此**不要在 UI 线程直接调用**；
     * 单文件约 1 MB 时耗时在几毫秒级，几十个文件也仍可接受。
     */
    fun list(): List<EegRecording> {
        val out = ArrayList<EegRecording>()
        out += assetRecordings()
        out += fileRecordings()
        return out
    }

    private fun assetRecordings(): List<EegRecording> {
        val manager = appContext.assets
        val names = runCatching { manager.list(ASSET_DIR)?.toList().orEmpty() }
            .getOrElse { emptyList() }
            .filter { it.endsWith(JSONL, ignoreCase = true) && !it.startsWith(".") }
            .sorted()

        return names.mapNotNull { fileName ->
            val path = "$ASSET_DIR/$fileName"
            runCatching {
                val stat = manager.open(path).bufferedReader().use { scan(it.lineSequence()) }
                EegRecording(
                    id = "asset:$fileName",
                    name = displayName(fileName),
                    kind = EegRecording.Kind.ASSET,
                    sizeBytes = stat.bytes,
                    durationMs = stat.durationMs,
                    rawFrames = stat.rawFrames,
                    resultFrames = stat.resultFrames,
                    validResults = stat.validResults
                )
            }.onFailure { Log.w(TAG, "内置样本 $path 读取失败：${it.message}") }
                .getOrNull()
        }
    }

    private fun fileRecordings(): List<EegRecording> {
        val files = runCatching {
            dir().listFiles()
                ?.filter { it.isFile && it.name.endsWith(JSONL, ignoreCase = true) }
                // 0 字节文件只可能来自「进程被杀」这类异常结束：录制器 stop() 会自己删空文件，
                // 但 force-stop / 崩溃时来不及。留在列表里会显示成「0 秒 · 0 KB · 0 帧」，
                // 用户点进去什么也看不到，所以直接跳过。
                ?.filterNot { it.length() == 0L }
                ?.sortedByDescending { it.lastModified() }
                .orEmpty()
        }.getOrElse {
            Log.w(TAG, "录制目录读取失败：${it.message}")
            emptyList()
        }

        return files.mapNotNull { file ->
            runCatching {
                val stat = file.bufferedReader().use { scan(it.lineSequence()) }
                EegRecording(
                    id = "file:${file.name}",
                    name = displayName(file.name),
                    kind = EegRecording.Kind.FILE,
                    sizeBytes = file.length(),
                    durationMs = stat.durationMs,
                    rawFrames = stat.rawFrames,
                    resultFrames = stat.resultFrames,
                    validResults = stat.validResults
                )
            }.onFailure { Log.w(TAG, "${file.name} 读取失败：${it.message}") }
                .getOrNull()
        }
    }

    /** 按 id 重新定位录制；文件被删或改名时返回 null。 */
    fun find(id: String): EegRecording? = list().firstOrNull { it.id == id }

    /**
     * 打开录制的数据流。调用方负责关闭。
     *
     * @return 文件不存在时返回 null。
     */
    fun open(id: String): java.io.BufferedReader? {
        val base = id.substringAfter(':', "")
        if (base.isEmpty()) return null
        return runCatching {
            if (id.startsWith("asset:")) {
                appContext.assets.open("$ASSET_DIR/$base").bufferedReader()
            } else {
                val file = File(dir(), base)
                if (!file.isFile) null else file.bufferedReader()
            }
        }.getOrNull()
    }

    /**
     * 从任意输入流导入一份录制，落到录制目录。
     *
     * 先写 `.part` 再改名，避免导入中断后留下半个文件被当成可用录制。
     *
     * @param suggestedName 系统文件选择器给的名字，会做一次安全化处理。
     */
    fun import(input: InputStream, suggestedName: String?): Result<EegRecording> = runCatching {
        val dir = dir()
        val target = uniqueTarget(dir, safeName(suggestedName))
        val part = File(dir, "${target.name}.part")

        input.use { ins ->
            part.outputStream().use { out -> ins.copyTo(out, DEFAULT_BUFFER) }
        }
        if (part.length() == 0L) {
            part.delete()
            error("文件为空")
        }
        if (!part.renameTo(target)) {
            part.delete()
            error("无法写入录制目录")
        }
        Log.i(TAG, "已导入录制 ${target.name}（${target.length()} 字节）")

        val stat = target.bufferedReader().use { scan(it.lineSequence()) }
        if (stat.rawFrames == 0) {
            // 没有任何波形帧的文件留着也没用，直接回滚
            target.delete()
            error("文件里没有可识别的 raw 包")
        }
        EegRecording(
            id = "file:${target.name}",
            name = displayName(target.name),
            kind = EegRecording.Kind.FILE,
            sizeBytes = target.length(),
            durationMs = stat.durationMs,
            rawFrames = stat.rawFrames,
            resultFrames = stat.resultFrames,
            validResults = stat.validResults
        )
    }

    /** 删除一份文件录制；内置样本不可删。 */
    fun delete(id: String): Boolean {
        if (id.startsWith("asset:")) return false
        val base = id.substringAfter(':', "")
        if (base.isEmpty()) return false
        return runCatching { File(dir(), base).delete() }.getOrDefault(false)
    }

    // ---------- 内部 ----------

    private class Stat(
        val bytes: Long,
        var durationMs: Long,
        var rawFrames: Int,
        var resultFrames: Int,
        var validResults: Int
    )

    /**
     * 逐行统计包数与时长。
     *
     * 用真实的 [EegPacket.parse]：统计口径与回放完全一致，
     * 不会出现「列表说有 749 帧、回放只播了 700 帧」这种对不上的情况。
     *
     * 参数是**已经打开**的序列：`lineSequence()` 是惰性的，若在 `use {}` 里
     * 只返回序列，读出第一行时流已被关闭（表现为 `Stream closed`）。
     * 因此调用方负责 `use`，本函数只消费。
     */
    private fun scan(lines: Sequence<String>): Stat {
        var raw = 0
        var result = 0
        var valid = 0
        var minTick = Long.MAX_VALUE
        var maxTick = Long.MIN_VALUE
        var bytes = 0L

        for (line in lines) {
            bytes += line.length + 1L
            if (line.isBlank()) continue
            when (val parsed = EegPacket.parse(line.trim().toByteArray(Charsets.UTF_8))) {
                is EegPacket.ParseResult.Ok -> when (val packet = parsed.packet) {
                    is EegPacket.Packet.Raw -> raw++
                    is EegPacket.Packet.Result -> {
                        result++
                        if (packet.valid) valid++
                    }
                }
                is EegPacket.ParseResult.Rejected -> Unit
            }
            val tick = runCatching {
                com.google.gson.JsonParser.parseString(line).asJsonObject.get("tick")
                    ?.takeIf { it.isJsonPrimitive }?.asLong ?: -1L
            }.getOrDefault(-1L)
            if (tick >= 0) {
                if (tick < minTick) minTick = tick
                if (tick > maxTick) maxTick = tick
            }
        }

        val duration = if (minTick != Long.MAX_VALUE && maxTick > minTick) maxTick - minTick else 0L
        return Stat(bytes, duration, raw, result, valid)
    }

    /** 去掉扩展名与目录前缀，把 `bci_20261205_163725` 显示成 `2026-12-05 16:37:25`。 */
    private fun displayName(fileName: String): String {
        val base = fileName.substringBeforeLast('.')
        val match = Regex("""(\d{8})_(\d{6})""").find(base)
        if (match != null) {
            val (date, time) = match.destructured
            return buildString {
                append(date.substring(0, 4)).append('-')
                append(date.substring(4, 6)).append('-')
                append(date.substring(6, 8)).append(' ')
                append(time.substring(0, 2)).append(':')
                append(time.substring(2, 4)).append(':')
                append(time.substring(4, 6))
            }
        }
        return base
    }

    /** 只保留安全字符，避免路径穿越与系统不认的字符。 */
    private fun safeName(raw: String?): String {
        val fallback = "recording_${System.currentTimeMillis()}$JSONL"
        val name = raw?.trim().orEmpty()
        if (name.isEmpty()) return fallback
        val cleaned = name.replace(Regex("""[\\/:*?"<>|]"""), "_").take(80)
        if (cleaned.isEmpty()) return fallback
        return if (cleaned.endsWith(JSONL, ignoreCase = true)) cleaned else cleaned + JSONL
    }

    /** 同名时追加 `-2`、`-3`，不覆盖已有录制。 */
    private fun uniqueTarget(dir: File, name: String): File {
        var target = File(dir, name)
        if (!target.exists()) return target
        val base = name.removeSuffix(JSONL)
        var index = 2
        while (target.exists()) {
            target = File(dir, "$base-$index$JSONL")
            index++
        }
        return target
    }

    private companion object {
        const val TAG = "G520Recording"
        const val ASSET_DIR = "replay"
        const val JSONL = ".jsonl"
        const val DEFAULT_BUFFER = 64 * 1024
    }
}

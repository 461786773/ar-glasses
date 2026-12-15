package com.goolton.g520.core.eeg

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.Locale

/**
 * 眼镜端 EEG UDP 包解析（2026-12-02 定稿，见《BCI服务Pad端对接修改说明》§5）。
 *
 * 一个 UDP 包是一个完整 UTF-8 JSON 对象，用 `type` 区分两类，**交替到达，不要假设顺序**：
 *
 * ```json
 * {"type":"result","seq":12,"tick":12000,"quality":2,"emotion":75,"confidence":80,"artifact":0,"valid":true}
 * {"type":"raw","seq":100,"tick":12500,"rate":512,"samples":[12,-8,35,...]}
 * ```
 *
 * - `result`：约 1 包/秒，情绪结果；`valid=false` 时 `emotion`/`confidence`/`artifact` 为 null
 * - `raw`：约 2 包/秒，原始脑电波形；`samples` 最多 256 点，16 位有符号原始值
 * - 旧的 `{"eeg":21,"es":4}` 单点格式已删除
 *
 * `seq` 与 `tick` 都是**无符号 32 位**，会回绕，统一用 `Long` 承载。
 * 任何解析失败只返回 [ParseResult.Rejected]，绝不抛异常打断接收线程。
 */
object EegPacket {

    private const val TYPE_RESULT = "result"
    private const val TYPE_RAW = "raw"

    /** 固件当前固定 512 Hz（§5.2），缺失 `rate` 时按此兜底。 */
    const val DEFAULT_RATE = 512

    /** 单包采样点上限（§5.2）。 */
    const val MAX_SAMPLES = 256

    /** 未知序号占位，调用方据此退化为按包计数。 */
    const val SEQ_UNKNOWN = -1L

    /** 无符号 32 位掩码。 */
    private const val U32 = 0xFFFFFFFFL

    /** 16 位无符号上限，用于十六进制字符串范围校验。 */
    private const val U16 = 0xFFFFL

    /** 一个已解析的 UDP 包。 */
    sealed interface Packet {
        /** 包序号，无符号 32 位，可能回绕；缺失为 [SEQ_UNKNOWN]。 */
        val seq: Long

        /** 固件时间戳（ms，无符号 32 位，可能回绕）；不是日期时间；缺失为 -1。 */
        val tick: Long

        /** 原始报文，用于日志核对。 */
        val raw: String

        /** 情绪结果包（约 1 包/秒）。 */
        data class Result(
            override val seq: Long,
            override val tick: Long,
            val quality: Int?,
            /** 情绪值；`valid=false` 时为 null。 */
            val emotion: Int?,
            val confidence: Int?,
            /** 伪迹检测，0 表示无伪迹。 */
            val artifact: Int?,
            val valid: Boolean,
            override val raw: String
        ) : Packet {
            fun toLogString(): String = buildString {
                append(raw)
                append(" → emotion=").append(emotion?.toString() ?: "-")
                append(" confidence=").append(confidence?.toString() ?: "-")
                append(" artifact=").append(artifact?.toString() ?: "-")
                append(" valid=").append(valid)
            }
        }

        /** 原始脑电波形包（约 2 包/秒）。 */
        data class Raw(
            override val seq: Long,
            override val tick: Long,
            /** 采样率，当前固定 512 Hz。 */
            val rate: Int,
            /** 按时间顺序的采样点，**普通整数**（实测 -2048~2047，12 位 ADC），已做 16 位符号归一。 */
            val samples: IntArray,
            override val raw: String
        ) : Packet {
            fun toLogString(): String = buildString {
                append("raw seq=").append(seq)
                append(" tick=").append(tick)
                append(" rate=").append(rate)
                append(" samples=").append(samples.size)
                if (samples.isNotEmpty()) {
                    append(" [").append(samples.first()).append("..").append(samples.last()).append("]")
                }
            }

            // IntArray 的 equals 是引用比较，data class 必须显式覆盖
            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is Raw) return false
                return seq == other.seq && tick == other.tick && rate == other.rate &&
                    samples.contentEquals(other.samples) && raw == other.raw
            }

            override fun hashCode(): Int {
                var result = seq.hashCode()
                result = 31 * result + tick.hashCode()
                result = 31 * result + rate
                result = 31 * result + samples.contentHashCode()
                result = 31 * result + raw.hashCode()
                return result
            }
        }
    }

    sealed interface ParseResult {
        data class Ok(val packet: Packet) : ParseResult
        data class Rejected(val reason: String) : ParseResult
    }

    fun parse(data: ByteArray, length: Int = data.size): ParseResult {
        if (length <= 0) return ParseResult.Rejected("空包")

        // 跳过前导空白与 \0 填充，首个有效字节必须是 '{'
        var start = -1
        for (i in 0 until length) {
            when (data[i]) {
                ' '.code.toByte(), '\n'.code.toByte(), '\r'.code.toByte(),
                '\t'.code.toByte(), 0.toByte() -> continue
                else -> {
                    start = i
                    break
                }
            }
        }
        if (start < 0) return ParseResult.Rejected("空包")

        if (data[start] != '{'.code.toByte()) {
            val hint = if (data[start] == 0xEC.toByte()) {
                "（收到 EC 45 二进制帧，当前只接受 JSON）"
            } else {
                "（首字节 0x%02X）".format(Locale.US, data[start].toInt() and 0xFF)
            }
            return ParseResult.Rejected("不是 JSON 帧$hint")
        }

        // 尾部可能有 \0 填充，定位最后一个 '}'
        var end = -1
        for (i in length - 1 downTo start) {
            if (data[i] == '}'.code.toByte()) {
                end = i
                break
            }
        }
        if (end < 0) return ParseResult.Rejected("JSON 不完整（缺右花括号）")

        val text = String(data, start, end - start + 1, Charsets.UTF_8)
        val obj = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull()
            ?: return ParseResult.Rejected("JSON 解析失败：$text")

        return when (val type = obj.stringOf("type")) {
            TYPE_RESULT -> parseResult(obj, text)
            TYPE_RAW -> parseRaw(obj, text)
            null -> ParseResult.Rejected(
                "缺少 type 字段：$text（旧版 {\"eeg\":..,\"es\":..} 格式已废弃）"
            )
            else -> ParseResult.Rejected("未知包类型 type=$type（未知类型应忽略，便于扩展）")
        }
    }

    private fun parseResult(obj: JsonObject, text: String): ParseResult {
        val seq = obj.u32Of("seq") ?: SEQ_UNKNOWN
        val tick = obj.u32Of("tick") ?: -1L
        val emotion = obj.intOrNull("emotion")
        val confidence = obj.intOrNull("confidence")
        val artifact = obj.intOrNull("artifact")
        // valid 缺失时按 emotion 是否给值推断，便于固件漏发字段时不丢数据
        val valid = obj.boolOf("valid") ?: (emotion != null)
        return ParseResult.Ok(
            Packet.Result(
                seq = seq,
                tick = tick,
                quality = obj.intOrNull("quality"),
                emotion = emotion,
                confidence = confidence,
                artifact = artifact,
                valid = valid,
                raw = text
            )
        )
    }

    private fun parseRaw(obj: JsonObject, text: String): ParseResult {
        val array: JsonArray = obj.get("samples")?.takeIf { it.isJsonArray }?.asJsonArray
            ?: return ParseResult.Rejected("raw 包缺少 samples 数组：$text")
        if (array.size() == 0) return ParseResult.Rejected("raw 包 samples 为空")

        val samples = IntArray(array.size())
        var count = 0
        for (element in array) {
            val value = sampleOf(element) ?: continue
            samples[count++] = value
        }
        if (count == 0) return ParseResult.Rejected("raw 包 samples 全为非数值")

        val rate = obj.intOrNull("rate")?.takeIf { it in 1..100_000 } ?: DEFAULT_RATE
        return ParseResult.Ok(
            Packet.Raw(
                seq = obj.u32Of("seq") ?: SEQ_UNKNOWN,
                tick = obj.u32Of("tick") ?: -1L,
                rate = rate,
                samples = if (count == samples.size) samples else samples.copyOf(count),
                raw = if (count == samples.size) text else "$text (${samples.size - count} 个非数值已跳过)"
            )
        )
    }

    /**
     * 解析单个采样点。
     *
     * `samples` 是**普通 JSON 整数**（2026-12-03 用真实抓包核实）：
     *
     * ```json
     * {"type":"raw","seq":10130,"rate":512,"samples":[2047,2047,2028,1960,-2048,...]}
     * ```
     *
     * 取值域实测严格落在 **-2048 ~ 2047**（12 位有符号 ADC），不是十六进制文本。
     *
     * > 曾经的错误：把整数当十六进制字面量解释（`2047` → `0x2047` = 8263），
     * > 导致幅度被整体放大约 4 倍。实测日志里的 `8263 / -8264`
     * > 正是 `0x2047 / -0x2048` 的结果，已纠正。
     *
     * 仍兼容十六进制字符串（`"0x1234"` / `"1234"`），以防固件改用文本形态。
     */
    internal fun sampleOf(element: JsonElement): Int? {
        if (!element.isJsonPrimitive) return null
        val prim = element.asJsonPrimitive
        if (prim.isNumber) {
            // 普通整数：原样取值，只做 16 位符号归一（兼容固件以无符号形式下发负值）
            val value = runCatching { prim.asInt }.getOrNull() ?: return null
            return normalizeUnsigned(value)
        }
        if (prim.isString) {
            val raw = prim.asString.trim()
            if (raw.isEmpty()) return null
            return parseHexString(raw)?.let(::normalizeUnsigned)
        }
        return null
    }

    /**
     * 十六进制字符串 → 无符号整数值（兼容形态）。
     *
     * 允许 `0x` / `0X` 前缀。显式负数（`"-8"`）按十进制读，保留符号。
     */
    private fun parseHexString(raw: String): Int? {
        val negative = raw.startsWith('-')
        val body = (if (negative) raw.substring(1) else raw)
            .removePrefix("0x")
            .removePrefix("0X")
        if (body.isEmpty()) return null
        if (negative) {
            val magnitude = body.toIntOrNull() ?: return null
            return normalizeUnsigned(-magnitude)
        }
        val parsed = body.toLongOrNull(16) ?: return null
        if (parsed > U16) return null
        return parsed.toInt()
    }

    /**
     * 防御性兜底：把「以无符号形式下发的负值」还原成负数。
     *
     * 固件正常下发的是**已有符号的整数**（实测 -2048 ~ 2047），此时本函数原样返回，
     * 不做任何位宽转换——JSON 里也没有位宽概念。
     *
     * 只有当固件某天改用无符号表示（例如把 -1 写成 65535）时才会生效。
     */
    private fun normalizeUnsigned(value: Int): Int = when {
        value in 0x8000..0xFFFF -> value - 0x10000
        else -> value
    }

    /**
     * 无符号 32 位序号的**前向差值**，处理回绕。
     *
     * 返回 `(new - old) mod 2^32`；超过 2^31 视为乱序（旧包），调用方应忽略。
     */
    fun seqDelta(newSeq: Long, oldSeq: Long): Long =
        (newSeq - oldSeq) and U32

    private fun JsonObject.stringOf(key: String): String? {
        val element = get(key) ?: return null
        if (element.isJsonNull || !element.isJsonPrimitive) return null
        return element.asString.trim().takeIf { it.isNotEmpty() }
    }

    /** 无符号 32 位整数；超出范围按掩码截断，负数按 0 处理。 */
    private fun JsonObject.u32Of(key: String): Long? {
        val element = get(key) ?: return null
        if (element.isJsonNull || !element.isJsonPrimitive) return null
        val prim = element.asJsonPrimitive
        val value = when {
            prim.isNumber -> runCatching { prim.asLong }.getOrNull()
            prim.isString -> prim.asString.trim().toLongOrNull()
            else -> null
        } ?: return null
        if (value < 0) return null
        return value and U32
    }

    private fun JsonObject.intOrNull(key: String): Int? {
        val element = get(key) ?: return null
        if (element.isJsonNull || !element.isJsonPrimitive) return null
        val prim = element.asJsonPrimitive
        return when {
            prim.isNumber -> runCatching { prim.asInt }.getOrNull()
            prim.isString -> prim.asString.trim().toIntOrNull()
            else -> null
        }
    }

    private fun JsonObject.boolOf(key: String): Boolean? {
        val element = get(key) ?: return null
        if (element.isJsonNull || !element.isJsonPrimitive) return null
        val prim = element.asJsonPrimitive
        return when {
            prim.isBoolean -> prim.asBoolean
            prim.isString -> when (prim.asString.trim().lowercase(Locale.US)) {
                "true", "1" -> true
                "false", "0" -> false
                else -> null
            }
            prim.isNumber -> prim.asInt != 0
            else -> null
        }
    }
}

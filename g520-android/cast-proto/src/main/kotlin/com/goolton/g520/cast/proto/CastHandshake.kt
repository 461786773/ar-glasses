package com.goolton.g520.cast.proto

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.util.Base64

/**
 * TCP 握手与两段 JSON 负载（server hello / config 帧）。
 *
 * 线路格式（§7.1、§7.3）：
 * ```
 * Pad  → 眼镜：  "G520CAST 1 <token>\n"
 * 眼镜 → Pad：   {"w":1280,"h":720,"fps":30,"codec":"avc1"}\n
 * config 帧：    {"w":1280,"h":720,"fps":30,"sps":"<base64>","pps":"<base64>"}
 * ```
 */
object CastHandshake {

    const val VERSION = 1

    /** 握手行上限。正常只有几十字节，超长直接判协议错误。 */
    const val MAX_LINE = 512

    private const val MAGIC = "G520CAST"
    private const val MAX_TOKEN = 64

    /** 眼镜端的 server hello。 */
    data class Hello(
        val width: Int,
        val height: Int,
        val fps: Int,
        val codec: String
    )

    /** config 帧里的 SPS/PPS 与尺寸。 */
    data class Config(
        val width: Int,
        val height: Int,
        val fps: Int,
        val sps: ByteArray?,
        val pps: ByteArray?
    ) {
        // data class 带 ByteArray 时手写 equals/hashCode 没有实际用途，
        // 这里只保留结构语义，避免误用结构相等比较码流。
        override fun equals(other: Any?): Boolean = this === other
        override fun hashCode(): Int = System.identityHashCode(this)
    }

    /** Pad 发出的握手行。 */
    fun requestLine(token: String): String = "$MAGIC $VERSION $token\n"

    /**
     * 眼镜端校验握手行。
     *
     * @return 合法时返回 token；版本不符、魔术字不对、token 非法时返回 null。
     */
    fun parseRequest(line: String): String? {
        val parts = line.trim().split(' ').filter { it.isNotEmpty() }
        if (parts.size != 3) return null
        if (parts[0] != MAGIC) return null
        if (parts[1].toIntOrNull() != VERSION) return null

        val token = parts[2]
        if (token.length !in 1..MAX_TOKEN) return null
        // token 只允许可见 ASCII，避免换行/空白破坏按行读取
        if (token.any { it.code < 0x21 || it.code > 0x7E }) return null
        return token
    }

    fun parseHello(json: String): Hello? {
        val obj = parseObject(json) ?: return null
        val w = obj.intOrNull("w") ?: return null
        val h = obj.intOrNull("h") ?: return null
        if (!validSize(w, h)) return null
        val fps = obj.intOrNull("fps")?.takeIf { it in 1..240 } ?: 30
        val codec = obj.stringOrNull("codec") ?: "avc1"
        return Hello(w, h, fps, codec)
    }

    fun parseConfig(json: String): Config? {
        val obj = parseObject(json) ?: return null
        val w = obj.intOrNull("w") ?: return null
        val h = obj.intOrNull("h") ?: return null
        if (!validSize(w, h)) return null
        val fps = obj.intOrNull("fps")?.takeIf { it in 1..240 } ?: 30
        return Config(
            width = w,
            height = h,
            fps = fps,
            sps = obj.base64OrNull("sps"),
            pps = obj.base64OrNull("pps")
        )
    }

    private fun validSize(w: Int, h: Int): Boolean =
        w in 16..8192 && h in 16..8192

    private fun parseObject(json: String): JsonObject? = runCatching {
        JsonParser.parseString(json).takeIf { it.isJsonObject }?.asJsonObject
    }.getOrNull()

    private fun JsonObject.intOrNull(key: String): Int? = runCatching {
        if (!has(key)) null else get(key).asInt
    }.getOrNull()

    private fun JsonObject.stringOrNull(key: String): String? = runCatching {
        if (!has(key) || get(key).isJsonNull) null else get(key).asString
    }.getOrNull()

    private fun JsonObject.base64OrNull(key: String): ByteArray? {
        val text = stringOrNull(key)?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { Base64.getDecoder().decode(text) }.getOrNull()
    }
}

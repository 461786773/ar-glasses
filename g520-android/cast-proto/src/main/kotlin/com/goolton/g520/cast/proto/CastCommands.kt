package com.goolton.g520.cast.proto

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * 投屏的 BLE 业务指令与回执（§8.4）。
 *
 * Pad → 眼镜的指令放在 `Action.APP_DATA` 的 `Payload.data` 里，
 * 外层 `pkg` 固定为 [TARGET_PKG]；眼镜 → Pad 的回执靠 `event` / `request_id`
 * 让 Pad 认领（SDK 会把 `pkg` 填成眼镜 App 自己的包名，不能用来路由）。
 */
object CastCommands {

    /** 眼镜端 BLE 服务包名，与 EEG / 相册指令一致；眼镜端按它路由 APP_DATA。 */
    const val TARGET_PKG = "com.goolton.eegservice"

    /** 投屏 TCP 端口，与握手/帧协议一起属于对外契约。 */
    const val DEFAULT_PORT = 8090

    const val PRESET_720P = "720p"
    const val PRESET_480P = "480p"

    const val STATE_PREPARING = "PREPARING"
    const val STATE_LISTENING = "LISTENING"
    const val STATE_STREAMING = "STREAMING"
    const val STATE_IDLE = "IDLE"

    const val EVENT_STOPPED = "stopped"
    const val EVENT_ERROR = "error"
    const val EVENT_VIEWER_JOINED = "viewer_joined"
    const val EVENT_VIEWER_LEFT = "viewer_left"

    /** 已知错误码；Pad 据此给不同提示，未列出的按“不支持”兜底。 */
    const val CODE_BAD_REQUEST = "CAST_4002"

    /** 眼镜端没能开启 USB 网络共享（数据线通道建立失败）。 */
    const val CODE_TETHER_UNAVAILABLE = "CAST_4507"

    /** 眼镜端拿不到任何可直连的本机 IPv4（既无 Wi-Fi 也无数据线）。 */
    const val CODE_NO_NETWORK = "CAST_4508"

    /** 已在投屏中：Pad 按“复用现有会话”处理，不当失败。 */
    const val CODE_ALREADY_CASTING = "CAST_4504"

    /** 编码分辨率上限：Pad 只显示，不参与编码，但要在 cast_start 里给出期望值。 */
    const val DEFAULT_WIDTH = 1280
    const val DEFAULT_HEIGHT = 720
    const val DEFAULT_FPS = 30

    fun start(
        requestId: String,
        token: String,
        port: Int = DEFAULT_PORT,
        maxWidth: Int = DEFAULT_WIDTH,
        maxHeight: Int = DEFAULT_HEIGHT,
        fps: Int = DEFAULT_FPS,
        preset: String = PRESET_720P
    ): String = JsonObject().apply {
        addProperty("cmd", "cast_start")
        addProperty("request_id", requestId)
        addProperty("token", token)
        addProperty("port", port)
        addProperty("max_width", maxWidth)
        addProperty("max_height", maxHeight)
        addProperty("fps", fps)
        addProperty("preset", preset)
    }.toString()

    fun stop(requestId: String, sessionId: String): String = JsonObject().apply {
        addProperty("cmd", "cast_stop")
        addProperty("request_id", requestId)
        addProperty("session_id", sessionId)
    }.toString()

    fun setQuality(requestId: String, sessionId: String, preset: String): String =
        JsonObject().apply {
            addProperty("cmd", "cast_set_quality")
            addProperty("request_id", requestId)
            addProperty("session_id", sessionId)
            addProperty("preset", preset)
        }.toString()

    fun requestIdr(requestId: String, sessionId: String): String = JsonObject().apply {
        addProperty("cmd", "cast_req_idr")
        addProperty("request_id", requestId)
        addProperty("session_id", sessionId)
    }.toString()

    fun ping(requestId: String): String = JsonObject().apply {
        addProperty("cmd", "cast_ping")
        addProperty("request_id", requestId)
    }.toString()

    /** 眼镜 → Pad 的回执。 */
    sealed interface Inbound {

        /** `cast_status`：会话状态机推进。 */
        data class Status(
            val requestId: String?,
            val sessionId: String?,
            val state: String,
            val port: Int,
            val width: Int,
            val height: Int,
            val fps: Int,
            /** 眼镜本机可直连的 IPv4（Wi-Fi 优先）；缺省时 Pad 回退数据线网关。 */
            val ip: String? = null
        ) : Inbound

        /** `cast_event`：观众进出、眼镜主动停止/报错。 */
        data class Event(
            val sessionId: String?,
            val event: String,
            val message: String?
        ) : Inbound

        /** `cast_error`：指令被拒，带错误码。 */
        data class Failure(
            val requestId: String?,
            val code: String?,
            val message: String?
        ) : Inbound
    }

    /**
     * 解析眼镜回执。未知结构返回 null（前向兼容：新事件直接忽略，不崩）。
     */
    fun parseInbound(json: String): Inbound? {
        val obj = runCatching {
            JsonParser.parseString(json).takeIf { it.isJsonObject }?.asJsonObject
        }.getOrNull() ?: return null

        // 有 code 就是拒绝；其次看 state；最后才当普通 event
        val code = obj.string("code")
        if (code != null) {
            return Inbound.Failure(
                requestId = obj.string("request_id"),
                code = code,
                message = obj.string("message")
            )
        }

        val state = obj.string("state")
        if (state != null) {
            return Inbound.Status(
                requestId = obj.string("request_id"),
                sessionId = obj.string("session_id"),
                state = state,
                port = obj.int("port") ?: DEFAULT_PORT,
                width = obj.int("w") ?: DEFAULT_WIDTH,
                height = obj.int("h") ?: DEFAULT_HEIGHT,
                fps = obj.int("fps") ?: DEFAULT_FPS,
                ip = obj.string("ip")?.takeIf { it.isNotBlank() }
            )
        }

        val event = obj.string("event") ?: return null
        return Inbound.Event(
            sessionId = obj.string("session_id"),
            event = event,
            message = obj.string("message")
        )
    }

    private fun JsonObject.string(key: String): String? = runCatching {
        if (!has(key) || get(key).isJsonNull) return null
        val primitive = get(key).asJsonPrimitive
        if (!primitive.isString) return null
        primitive.asString
    }.getOrNull()

    private fun JsonObject.int(key: String): Int? = runCatching {
        if (!has(key) || get(key).isJsonNull) null else get(key).asInt
    }.getOrNull()
}

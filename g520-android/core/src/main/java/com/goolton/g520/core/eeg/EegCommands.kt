package com.goolton.g520.core.eeg

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.goolton.ble.GDBleSdk
import com.goolton.ble.protocol.Action
import com.goolton.ble.protocol.BleMsg
import com.goolton.ble.protocol.Payload
import java.util.UUID

/**
 * EEG 会话的 BLE 指令：`eeg_start` / `eeg_stop`。
 *
 * 走 `Action.APP_DATA` 路由到眼镜端 `com.goolton.eegservice`，
 * 业务 JSON 放在 `Payload.data` 里（不是顶层，外层由 `BleMsg` 自己序列化）。
 */
object EegCommands {

    /** 眼镜端 EEG 服务包名，必须与眼镜侧路由配置一致。 */
    const val TARGET_PKG = "com.goolton.eegservice"

    private const val PROTOCOL_VERSION = 1
    private val gson = Gson()

    /**
     * 构造 `eeg_start`。
     *
     * 固件已删除 `test_mode` / `test_capture`，继续下发会被忽略（§7 第 4 条），
     * 所以这里不再提供这两个参数。
     */
    fun startMessage(
        ip: String,
        port: Int,
        requestId: String = UUID.randomUUID().toString(),
        sessionId: String = UUID.randomUUID().toString()
    ): BleMsg {
        val payload = JsonObject().apply {
            addProperty("cmd", "eeg_start")
            addProperty("request_id", requestId)
            addProperty("session_id", sessionId)
            addProperty("ip", ip)
            addProperty("port", port)
            addProperty("protocol_version", PROTOCOL_VERSION)
        }
        return build(payload)
    }

    fun stopMessage(
        sessionId: String,
        requestId: String = UUID.randomUUID().toString()
    ): BleMsg {
        val payload = JsonObject().apply {
            addProperty("cmd", "eeg_stop")
            addProperty("request_id", requestId)
            addProperty("session_id", sessionId)
        }
        return build(payload)
    }

    private fun build(payload: JsonObject): BleMsg = BleMsg(
        action = Action.APP_DATA,
        pkg = TARGET_PKG,
        data = Payload(data = payload.toString())
    )

    /** 日志用：把内层业务 JSON 取出来，便于和眼镜端对照。 */
    fun describe(message: BleMsg): String = message.data?.data ?: "(空)"

    /**
     * 发送。
     *
     * 注意：本项目 `gd-ble-sdk-1.0.0.aar` 里 `sendMessage` 返回 `void`，内部自己
     * catch 后走 `GDBleListener.onError`，所以无法用返回值判断成败；这里只在链路
     * 未连接时直接拦下，其余交给 `onError` 回调。
     */
    fun send(message: BleMsg): Throwable? = try {
        if (!GDBleSdk.isConnected()) {
            IllegalStateException("蓝牙未连接")
        } else {
            GDBleSdk.sendMessage(message)
            null
        }
    } catch (e: Throwable) {
        e
    }
}

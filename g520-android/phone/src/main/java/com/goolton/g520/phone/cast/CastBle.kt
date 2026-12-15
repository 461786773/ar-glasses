package com.goolton.g520.phone.cast

import com.goolton.ble.protocol.Action
import com.goolton.ble.protocol.BleMsg
import com.goolton.ble.protocol.Payload
import com.goolton.g520.cast.proto.CastCommands
import java.util.UUID

/**
 * 投屏指令的 BLE 封套。
 *
 * 业务 JSON 放在 `Payload.data`（字符串）里，外层 `pkg` 固定 [CastCommands.TARGET_PKG]；
 * 与 `EegCommands` 的组包方式保持一致。
 */
internal object CastBle {

    fun start(
        token: String,
        requestId: String = UUID.randomUUID().toString(),
        port: Int = CastCommands.DEFAULT_PORT,
        preset: String = CastCommands.PRESET_720P
    ): BleMsg = wrap(        CastCommands.start(
            requestId = requestId,
            token = token,
            port = port,
            preset = preset
        )
    )

    fun stop(sessionId: String, requestId: String = UUID.randomUUID().toString()): BleMsg =
        wrap(CastCommands.stop(requestId, sessionId))

    fun requestIdr(sessionId: String, requestId: String = UUID.randomUUID().toString()): BleMsg =
        wrap(CastCommands.requestIdr(requestId, sessionId))

    private fun wrap(json: String): BleMsg {
        // 联调排查：打印实际下发给眼镜的 BLE 封套与业务 JSON，logcat 过滤 G520CastBle 即可查看
        android.util.Log.i(
            TAG,
            "[send] pkg=${CastCommands.TARGET_PKG} action=${Action.APP_DATA} json=$json"
        )
        return BleMsg(
            action = Action.APP_DATA,
            pkg = CastCommands.TARGET_PKG,
            data = Payload(data = json)
        )
    }

    private const val TAG = "G520CastBle"
}

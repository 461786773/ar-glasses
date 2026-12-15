package com.goolton.g520.core.media

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.goolton.ble.GDBleSdk
import com.goolton.ble.protocol.Action
import com.goolton.ble.protocol.BleMsg
import com.goolton.ble.protocol.Payload

/**
 * 删除确认：告诉眼镜「这些照片我已经存好了，可以删」。
 *
 * 报文只有两个字段，不要加别的：
 * ```json
 * {"cmd":"photo_received","photo_ids":["b004_i001","b004_i002"]}
 * ```
 *
 * **ID 口径**：`photo_ids` 里只能是原图 EXIF 业务 JSON 的 `id`（如 `b004_i001`），
 * 类型为字符串。媒体列表的 `file.id`（数字）只用于拼 `/raw/image/{id}` 下载地址，
 * **绝不能**混进 `photo_ids`。
 *
 * 发送必须走 [GDBleSdk.sendMessage]（`BleMsg` + [Payload]）：`sendRawJson` 是原样写入，
 * 缺外层信封，眼镜端从 `message.data?.data` 取不到业务 JSON。
 * 实际线路报文形如：
 * ```json
 * {"action":"app_data","pkg":"com.goolton.eegservice",
 *  "data":{"data":"{\"cmd\":\"photo_received\",\"photo_ids\":[\"b004_i001\"]}"},"cmd":"ack"}
 * ```
 */
object PhotoReport {

    /** 业务命令字。 */
    const val CMD_RECEIVED = "photo_received"

    /** 眼镜端处理照片确认的服务包名。 */
    const val TARGET_PKG = "com.goolton.eegservice"

    /** 业务 JSON（放进 `Payload.data`）。[photoIds] 为业务 photo_id，调用方保证已去重。 */
    fun build(photoIds: List<String>): String {
        val root = JsonObject()
        root.addProperty("cmd", CMD_RECEIVED)
        val ids = JsonArray()
        photoIds.forEach { ids.add(it) }
        root.add("photo_ids", ids)
        return root.toString()
    }

    /** 组装成 `BleMsg`。 */
    fun message(json: String): BleMsg = BleMsg(
        action = Action.APP_DATA,
        pkg = TARGET_PKG,
        data = Payload(data = json)
    )

    /**
     * 发出去。
     *
     * `sendMessage` 在本项目的 `gd-ble-sdk-1.0.0.aar` 里返回 `void`，内部自行 catch
     * 后走 `GDBleListener.onError`，所以只能在链路未连接时或空列表时直接拦下。
     */
    fun send(photoIds: List<String>): Throwable? = try {
        when {
            photoIds.isEmpty() -> IllegalStateException("photo_ids 为空")
            !GDBleSdk.isConnected() -> IllegalStateException("蓝牙未连接")
            else -> {
                GDBleSdk.sendMessage(message(build(photoIds)))
                null
            }
        }
    } catch (e: Throwable) {
        e
    }
}

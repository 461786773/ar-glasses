package com.goolton.g520.phone.cast

/**
 * 投屏会话的界面状态。
 *
 * 只在 Pad 本地使用，不走线上协议；线上的 state 取值见
 * [com.goolton.g520.cast.proto.CastCommands] 的 `STATE_*`。
 */
sealed interface CastState {

    /** 没在投屏（进入页面但画面还没开始，或已经退出）。 */
    data object Idle : CastState

    /** 已通过 BLE 下发 `cast_start`，等眼镜回 `LISTENING`。 */
    data object Preparing : CastState

    /** 正在建立 TCP 连接 / 握手。 */
    data class Connecting(
        val host: String,
        val transport: CastTransport = CastTransport.WIFI
    ) : CastState

    /** 已经在出画面。`frames` 用于判断是否还在推进，`lastAtMs` 是本地单调时钟。 */
    data class Streaming(
        val width: Int,
        val height: Int,
        val fps: Int,
        val frames: Long,
        val lastAtMs: Long,
        val transport: CastTransport = CastTransport.WIFI
    ) : CastState

    /** 失败。`detail` 只用于日志/诊断文案，不展示给普通用户。 */
    data class Failed(
        val failure: CastFailure,
        val detail: String? = null,
        /**
         * 第几次失败。
         *
         * 重试常常以同一个原因再次失败，而 [CastState] 走 StateFlow 的值去重：
         * 两次 `Failed` 完全相等时界面收不到回调，表现为「点了重试没反应」。
         * 带上尝试次数后每次失败都是新值，界面才会重绘并给出反馈。
         */
        val attempt: Int = 0
    ) : CastState
}

/** 失败原因。界面按它选文案，避免把英文异常直接抛给用户。 */
enum class CastFailure {
    /** 蓝牙未连接，`cast_start` 发不出去。 */
    BLE_OFFLINE,

    /** 眼镜端拒绝或还没有实现 cast_start（例如回 CAST_4001）。 */
    UNSUPPORTED,

    /** 拿不到眼镜地址：既没上报 ip，也没有数据线通道（CAST_4508）。 */
    NO_NETWORK,

    /** 数据线插着，但眼镜端没能开起 USB 网络共享。 */
    TETHER_UNAVAILABLE,

    /** TCP 连不上 / 中途断开。 */
    TRANSPORT,

    /** 握手或帧头不认识。 */
    PROTOCOL,

    /** 眼镜端主动停止，或观众被踢。 */
    STOPPED_BY_GLASSES,

    /** 等眼镜响应超时，且 TCP 也没连上。 */
    TIMEOUT
}

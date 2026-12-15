package com.goolton.g520.core.model

/** 首页三台状态机的组合（§5.1）。 */
sealed interface LinkState {
    data object Offline : LinkState
    data object Scanning : LinkState
    data object Connecting : LinkState
    data class Connected(val deviceName: String) : LinkState
    data class MediaReady(val baseUrl: String, val deviceName: String) : LinkState
    data class Failed(val reason: FailReason) : LinkState
}

enum class FailReason {
    NOT_FOUND,
    TIMEOUT,
    BLUETOOTH_OFF,
    SERVICE_UNREACHABLE,
    PROTOCOL
}

sealed interface EegState {
    data object Idle : EegState
    data object Preparing : EegState
    data class Streaming(val packets: Long, val lastAtMs: Long) : EegState
    data class Stalled(val sinceMs: Long) : EegState
    data class Error(val reason: String) : EegState
}

sealed interface SyncState {
    data object Idle : SyncState
    data object Listing : SyncState
    data class Downloading(val done: Int, val total: Int, val bytes: Long) : SyncState
    data class Done(val added: Int) : SyncState
    data class Timeout(val cached: Int) : SyncState
    data class Failed(val reason: String) : SyncState
}

/**
 * 一张已落盘的照片。
 *
 * [mediaId] 只用于拼 `/raw/image/{id}`。[photoId] 是 EXIF 里的业务 id，
 * 用来回执 `photo_received`，以及相册软删除后避免同一张再被同步下来。
 * 两者不能混用。
 */
data class PhotoItem(
    val localPath: String,
    val fileName: String,
    val mediaId: Int?,
    val photoId: String?,
    val takenAtMs: Long,
    val emotion: Int?,
    val latitude: Double?,
    val longitude: Double?,
    val metaOk: Boolean
)

/**
 * 扫描到的候选设备（对应 `GDBleDevice`）。
 *
 * 单独建模而不直接复用 SDK 类型：`:phone` 不需要依赖 `gd-ble-sdk` 的具体类，
 * 也便于在 UI 层按 RSSI 排序与去重。
 */
data class ScannedDevice(
    val name: String,
    val address: String,
    /** 信号强度，越大越强（负值，如 -65）。 */
    val rssi: Int
) {
    /** 展示用：无名设备用地址末段占位。 */
    val displayName: String
        get() = name.ifBlank { "未知设备 (${address.takeLast(5)})" }
}

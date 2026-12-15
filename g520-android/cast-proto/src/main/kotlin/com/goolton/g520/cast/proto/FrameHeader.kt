package com.goolton.g520.cast.proto

/**
 * 一帧的 16 字节头（大端）解析结果。
 *
 * 字段定义见投屏方案 §7.2：
 * `type`(u8)、`flags`(u8)、`reserved`(u16)、`ptsMs`(u32)、`size`(u32)、`reserved2`(u32)。
 */
data class CastFrameHeader(
    val type: Int,
    val flags: Int,
    val ptsMs: Long,
    val size: Int
) {
    /** bit0 = 关键帧（IDR）。 */
    val isKeyframe: Boolean get() = (flags and FrameHeader.FLAG_KEYFRAME) != 0
}

/**
 * 帧头编解码。
 *
 * 两端共用这一份实现，任何格式调整都必须同步升级 Pad 与眼镜。
 */
object FrameHeader {

    const val SIZE = 16

    /** 1 = config（SPS/PPS + 尺寸），2 = video（单个 Annex-B 访问单元），3 = end（带内控制）。 */
    const val TYPE_CONFIG = 1
    const val TYPE_VIDEO = 2
    const val TYPE_END = 3

    const val FLAG_KEYFRAME = 1

    /**
     * 单帧负载上限。
     *
     * 超限直接判协议错误：`size` 来自网络，若不设上限，一个错误长度就会让
     * 接收端去分配任意大的数组（表现为 OOM 或长时间卡死）。
     */
    const val MAX_PAYLOAD = 2 * 1024 * 1024

    /**
     * 解析帧头。
     *
     * @return 合法帧头；长度不足、`type` 未知或 `size` 越界时返回 null。
     */
    fun parse(buf: ByteArray, offset: Int = 0): CastFrameHeader? {
        if (offset < 0 || buf.size - offset < SIZE) return null

        val type = buf[offset].toInt() and 0xFF
        if (type != TYPE_CONFIG && type != TYPE_VIDEO && type != TYPE_END) return null

        val flags = buf[offset + 1].toInt() and 0xFF
        val ptsMs = readUInt(buf, offset + 4)
        val size = readUInt(buf, offset + 8)
        if (size > MAX_PAYLOAD) return null

        return CastFrameHeader(
            type = type,
            flags = flags,
            ptsMs = ptsMs,
            size = size.toInt()
        )
    }

    /** 写出帧头；保留位固定写 0，便于对端做协议校验。 */
    fun write(
        dst: ByteArray,
        type: Int,
        flags: Int,
        ptsMs: Long,
        size: Int,
        offset: Int = 0
    ) {
        require(dst.size - offset >= SIZE) { "缓冲区不足 $SIZE 字节" }
        dst[offset] = type.toByte()
        dst[offset + 1] = flags.toByte()
        dst[offset + 2] = 0
        dst[offset + 3] = 0
        writeUInt(dst, offset + 4, ptsMs)
        writeUInt(dst, offset + 8, size.toLong())
        writeUInt(dst, offset + 12, 0)
    }

    private fun readUInt(buf: ByteArray, offset: Int): Long =
        ((buf[offset].toLong() and 0xFF) shl 24) or
            ((buf[offset + 1].toLong() and 0xFF) shl 16) or
            ((buf[offset + 2].toLong() and 0xFF) shl 8) or
            (buf[offset + 3].toLong() and 0xFF)

    private fun writeUInt(dst: ByteArray, offset: Int, value: Long) {
        dst[offset] = ((value ushr 24) and 0xFF).toByte()
        dst[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        dst[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        dst[offset + 3] = (value and 0xFF).toByte()
    }
}

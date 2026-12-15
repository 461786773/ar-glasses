package com.goolton.g520.phone.cast

import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log
import android.view.Surface
import com.goolton.g520.cast.proto.FrameHeader
import java.nio.ByteBuffer

/**
 * H.264 硬解 → [Surface]。
 *
 * 只做三件事：按 config 帧建解码器、喂 Annex-B 访问单元、**解出一帧就立刻上屏**。
 * 不按 `ptsMs` 做显示节拍（方案 §14）：一旦按 PTS 排队，解码慢一帧就永久多一帧延迟，
 * 越积越多；直接 `releaseOutputBuffer(idx, true)` 才能把延迟压在“解码耗时”这一档。
 */
internal class CastDecoder(private val surface: Surface) {

    private var codec: MediaCodec? = null
    private var width = 0
    private var height = 0
    private var fps = 30
    private var hasCsd = false

    private val bufferInfo = MediaCodec.BufferInfo()

    /** 最近一次输出格式里的真实宽高（解码器可能按 crop 调整）。 */
    var outputWidth = 0
        private set
    var outputHeight = 0
        private set

    /**
     * 确保解码器存在且参数匹配。
     *
     * `sps == null` 表示“用已有解码器就够，不要因为缺 CSD 重建”——config 帧之前
     * 先到的 video 帧会走这条路，避免把正常流程打断。
     */
    fun ensure(w: Int, h: Int, fps: Int, sps: ByteArray?, pps: ByteArray?) {
        val current = codec
        if (current != null) {
            val sameSize = w == width && h == height
            val csdOk = sps == null || hasCsd
            if (sameSize && csdOk) return
        }

        // 尺寸或 CSD 变了：解码器必须重建，不能只 reconfigure 输入面
        release()

        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
            setInteger(
                MediaFormat.KEY_MAX_INPUT_SIZE,
                FrameHeader.MAX_PAYLOAD
            )
            if (sps != null && pps != null) {
                setByteBuffer("csd-0", ByteBuffer.wrap(sps))
                setByteBuffer("csd-1", ByteBuffer.wrap(pps))
            }
            // 低延迟解码：Android 11+ 支持，能把输出缓冲压到最少
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                runCatching { setInteger(MediaFormat.KEY_LOW_LATENCY, 1) }
            }
        }

        val created = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        created.configure(format, surface, null, 0)
        created.start()

        codec = created
        width = w
        height = h
        this.fps = fps
        hasCsd = sps != null && pps != null
        Log.i(TAG, "解码器就绪 ${w}x$h fps=$fps csd=$hasCsd")
    }

    /**
     * 喂一帧。
     *
     * @return false 表示解码器的输入缓冲当前不可用（这一帧被丢弃）。
     *         调用方应丢掉后续 P 帧、等关键帧，否则参考链断裂会花屏。
     */
    fun submit(data: ByteArray, ptsMs: Long): Boolean {
        val c = codec ?: return false

        val inIndex = c.dequeueInputBuffer(INPUT_TIMEOUT_US)
        if (inIndex < 0) return false

        val buf = c.getInputBuffer(inIndex) ?: return false
        if (buf.capacity() < data.size) {
            // 理论上不会发生（MAX_INPUT_SIZE 已设为 2MB）；真遇到就丢弃并等关键帧
            Log.w(TAG, "输入缓冲不足 ${buf.capacity()} < ${data.size}")
            c.queueInputBuffer(inIndex, 0, 0, ptsMs * 1000, 0)
            return false
        }

        buf.clear()
        buf.put(data)
        c.queueInputBuffer(inIndex, 0, data.size, ptsMs * 1000, 0)
        drain()
        return true
    }

    /** 取走所有已解出的帧并立刻上屏。非阻塞，未就绪时直接返回。 */
    private fun drain() {
        val c = codec ?: return
        while (true) {
            val outIndex = c.dequeueOutputBuffer(bufferInfo, 0)
            when {
                outIndex >= 0 -> {
                    // 关键：立刻释放并渲染，不排队、不 sleep
                    c.releaseOutputBuffer(outIndex, true)
                }
                outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val format = c.outputFormat
                    outputWidth = format.getInteger(MediaFormat.KEY_WIDTH)
                    outputHeight = format.getInteger(MediaFormat.KEY_HEIGHT)
                    Log.i(TAG, "输出格式 ${outputWidth}x$outputHeight")
                }
                // INFO_TRY_AGAIN_LATER / INFO_OUTPUT_BUFFERS_CHANGED
                else -> return
            }
        }
    }

    fun release() {
        val c = codec ?: return
        codec = null
        runCatching { c.stop() }
        runCatching { c.release() }
        hasCsd = false
    }

    private companion object {
        private const val TAG = "G520CastDec"

        /** 10ms：等不到就丢帧，不能在这里阻塞读线程。 */
        private const val INPUT_TIMEOUT_US = 10_000L
    }
}

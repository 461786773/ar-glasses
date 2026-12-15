package com.goolton.g520.phone.cast

import android.net.Network
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.goolton.g520.cast.proto.CastHandshake
import com.goolton.g520.cast.proto.FrameHeader
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 一条投屏会话的 TCP 接收端：连接 → 握手 → 读帧 → 交给 [CastDecoder] 上屏。
 *
 * 全部是阻塞调用，必须跑在 IO 线程上；[close] 可以从任意线程打断它。
 *
 * [network] 是这次要走的那张网卡（Wi-Fi 或数据线）。Pad 上经常两张网同时在，
 * 不把 socket 绑过去时，系统会按默认路由发到另一张网，表现为地址填对了却连不上。
 *
 * 丢帧策略：解码器输入缓冲拿不到就丢掉这一帧，并置“等关键帧”标记，
 * 在下一个 IDR 之前不喂任何 P 帧（否则参考链断裂必然花屏）。
 */
internal class CastClient(
    private val host: String,
    private val port: Int,
    private val token: String,
    surface: Surface,
    private val network: Network?,
    private val listener: Listener
) {

    interface Listener {
        fun onConnected(width: Int, height: Int, fps: Int)
        fun onStreaming(width: Int, height: Int, fps: Int, frames: Long)
        fun onNeedKeyframe()
        fun onEnded(reason: String)
        fun onFailed(failure: CastFailure, detail: String?)
    }

    @Volatile
    private var running = true

    @Volatile
    private var socket: Socket? = null

    private val decoder = CastDecoder(surface)

    /** 负载复用缓冲：每帧 new 一个 100KB 数组会给 GC 制造无谓压力。 */
    private var payload = ByteArray(64 * 1024)

    private var lastKeyframeRequestAt = 0L

    fun close() {
        running = false
        runCatching { socket?.close() }
    }

    /** 阻塞到连接结束。返回后 [CastDecoder] 已释放。 */
    fun run() {
        try {
            connectAndStream()
        } catch (e: Throwable) {
            if (!running) {
                // 自己调用 close() 打断的，不是故障
                return
            }
            val failure = if (e is ProtocolFailure) CastFailure.PROTOCOL else CastFailure.TRANSPORT
            Log.w(TAG, "投屏连接结束：${e.javaClass.simpleName} ${e.message}")
            listener.onFailed(failure, e.message ?: e.javaClass.simpleName)
        } finally {
            decoder.release()
            runCatching { socket?.close() }
            socket = null
        }
    }

    private fun connectAndStream() {
        val s = Socket()
        socket = s
        s.tcpNoDelay = true
        s.sendBufferSize = 64 * 1024

        // 指定了网卡就绑上去，避免和另一张同时在线的网络抢默认路由
        val net = network
        if (net != null) {
            val bound = runCatching { net.bindSocket(s) }
            if (bound.isFailure) {
                Log.w(TAG, "绑定网络失败：${bound.exceptionOrNull()?.message}")
            }
        }

        s.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        s.soTimeout = HANDSHAKE_TIMEOUT_MS

        val input = BufferedInputStream(s.getInputStream(), READ_BUFFER)
        val output = s.getOutputStream()

        output.write(CastHandshake.requestLine(token).toByteArray(Charsets.US_ASCII))
        output.flush()

        val helloLine = readLine(input) ?: throw ProtocolFailure("握手无响应")
        val hello = CastHandshake.parseHello(helloLine)
            ?: throw ProtocolFailure("握手响应无法解析：$helloLine")

        var width = hello.width
        var height = hello.height
        var fps = hello.fps
        listener.onConnected(width, height, fps)
        Log.i(
            TAG,
            "已连接 $host:$port ${width}x$height fps=$fps codec=${hello.codec}"
        )

        // 握手完成后不再设读超时：视频流可能短暂停顿（例如眼镜端切档重建编码器）
        s.soTimeout = 0

        val header = ByteArray(FrameHeader.SIZE)
        var frames = 0L
        var awaitingKeyframe = false
        var lastStatAt = 0L

        while (running) {
            readFully(input, header, 0, FrameHeader.SIZE)
            val frame = FrameHeader.parse(header)
                ?: throw ProtocolFailure("非法帧头")

            if (frame.size > 0) {
                if (payload.size < frame.size) payload = ByteArray(frame.size)
                readFully(input, payload, 0, frame.size)
            }

            when (frame.type) {
                FrameHeader.TYPE_CONFIG -> {
                    val config = CastHandshake.parseConfig(
                        String(payload, 0, frame.size, Charsets.UTF_8)
                    )
                    if (config == null) {
                        Log.w(TAG, "config 帧解析失败，沿用当前参数")
                        continue
                    }
                    width = config.width
                    height = config.height
                    fps = config.fps
                    decoder.ensure(width, height, fps, config.sps, config.pps)
                    // 新 SPS/PPS 生效后必须等下一个 IDR，之前的参考帧都作废
                    awaitingKeyframe = true
                }

                FrameHeader.TYPE_VIDEO -> {
                    if (frame.size == 0) continue

                    if (awaitingKeyframe && !frame.isKeyframe) {
                        continue
                    }
                    if (frame.isKeyframe) awaitingKeyframe = false

                    decoder.ensure(width, height, fps, null, null)
                    if (!decoder.submit(payload, frame.ptsMs)) {
                        if (!awaitingKeyframe) {
                            awaitingKeyframe = true
                            requestKeyframeThrottled()
                        }
                    } else {
                        frames++
                    }

                    val now = SystemClock.elapsedRealtime()
                    if (now - lastStatAt >= STAT_INTERVAL_MS) {
                        lastStatAt = now
                        val realW = decoder.outputWidth.takeIf { it > 0 } ?: width
                        val realH = decoder.outputHeight.takeIf { it > 0 } ?: height
                        listener.onStreaming(realW, realH, fps, frames)
                    }
                }

                FrameHeader.TYPE_END -> {
                    val reason = if (frame.size > 0) {
                        String(payload, 0, frame.size, Charsets.UTF_8).trim()
                    } else {
                        ""
                    }
                    if (reason == "req_idr") {
                        // 带内要求关键帧：交给解码器自然完成，不当作结束
                        Log.i(TAG, "带内 req_idr")
                        continue
                    }
                    listener.onEnded(reason.ifBlank { "bye" })
                    return
                }
            }
        }
    }

    private fun requestKeyframeThrottled() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastKeyframeRequestAt < KEYFRAME_REQUEST_INTERVAL_MS) return
        lastKeyframeRequestAt = now
        listener.onNeedKeyframe()
    }

    /** 读满 len 字节；EOF 视为对端断开（视频流长度天然是确定的，短读不能继续）。 */
    private fun readFully(input: InputStream, buf: ByteArray, offset: Int, len: Int) {
        var read = 0
        while (read < len) {
            val n = input.read(buf, offset + read, len - read)
            if (n < 0) throw IOException("对端断开")
            read += n
        }
    }

    /** 按 ASCII 读一行，超长直接判协议错误。 */
    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length >= CastHandshake.MAX_LINE) throw ProtocolFailure("握手行过长")
            sb.append(b.toChar())
        }
    }

    private class ProtocolFailure(message: String) : IOException(message)

    private companion object {
        private const val TAG = "G520CastCli"

        /** 局域网或数据线的 RTT 都很低，3 秒连不上就是对端没在听。 */
        private const val CONNECT_TIMEOUT_MS = 3_000
        private const val HANDSHAKE_TIMEOUT_MS = 5_000
        private const val READ_BUFFER = 64 * 1024
        private const val STAT_INTERVAL_MS = 500L

        /** IDR 请求节流：BLE 通道很窄，不能一丢帧就发。 */
        private const val KEYFRAME_REQUEST_INTERVAL_MS = 500L
    }
}

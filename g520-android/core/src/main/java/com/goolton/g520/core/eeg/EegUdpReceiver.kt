package com.goolton.g520.core.eeg

import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicBoolean

/**
 * EEG UDP 接收端：眼镜主动往这里推，本端不发任何数据。
 *
 * 与旧实现（手机每 1 秒发请求、眼镜回包）的区别：
 * - socket 必须绑到 Wi-Fi 网卡（`Network.bindSocket`），否则走默认网络收不到
 * - 本地端口由系统分配（bind 端口 0），拿到真实端口后再通过 BLE 告诉眼镜
 * - 只有被动 [DatagramPacket] 接收，没有任何 send
 */
class EegUdpReceiver(
    private val endpoint: EegEndpoint,
    private val listener: Listener
) {

    interface Listener {
        /** 端口绑定成功，参数即要写进 `eeg_start` 的 ip / port。 */
        fun onBound(ip: String, port: Int)

        /** 一个通过校验的包；可能是 `result` 也可能是 `raw`，交替到达。 */
        fun onPacket(packet: EegPacket.Packet)

        fun onRejected(reason: String)
        fun onError(error: Throwable)
        fun onStopped()
    }

    private val running = AtomicBoolean(false)
    private var socket: DatagramSocket? = null
    private var thread: Thread? = null

    /** 本轮已收到的合法包数，用于日志与停止时汇总。 */
    @Volatile
    private var received: Long = 0L

    var localPort: Int = -1
        private set

    fun start() {
        if (!running.compareAndSet(false, true)) return
        received = 0L
        try {
            val datagram = DatagramSocket(null)
            // 绑定到 Wi-Fi 网络：多网络并存时（如插着 SIM 卡）不加这句会走错网卡
            endpoint.network.bindSocket(datagram)
            datagram.bind(InetSocketAddress(endpoint.address, 0))
            datagram.receiveBufferSize = RECEIVE_BUFFER_BYTES
            socket = datagram
            localPort = datagram.localPort
            listener.onBound(endpoint.ip, localPort)
            thread = Thread({ loop(datagram) }, "eeg-udp-rx").apply {
                isDaemon = true
                start()
            }
        } catch (e: Exception) {
            running.set(false)
            runCatching { socket?.close() }
            socket = null
            localPort = -1
            listener.onError(e)
            // 绑定失败时不会有收包线程，这里补一次停止回调，让界面回到未开始
            listener.onStopped()
        }
    }

    private fun loop(datagram: DatagramSocket) {
        val buffer = ByteArray(MAX_DATAGRAM)
        try {
            while (running.get()) {
                val packet = DatagramPacket(buffer, buffer.size)
                datagram.receive(packet)
                // 单个包处理失败不能拖垮整个接收线程，更不能把异常抛到进程层面
                // （曾经因回调里无限递归抛 StackOverflowError 直接闪退）。
                try {
                    when (val parsed = EegPacket.parse(packet.data, packet.length)) {
                        is EegPacket.ParseResult.Ok -> {
                            received++
                            // 前若干个包把 UDP 原文完整打出来，便于在 Logcat 里直接对照协议；
                            // 之后由 EegSession 打摘要，避免 raw 包每 500 ms 刷一次全文。
                            if (received <= LOG_RAW_TEXT_PACKETS) {
                                Log.d(
                                    TAG,
                                    "[udp] #$received ${packet.length}B ← " +
                                        String(packet.data, 0, packet.length, Charsets.UTF_8)
                                )
                            }
                            listener.onPacket(parsed.packet)
                        }
                        is EegPacket.ParseResult.Rejected -> listener.onRejected(parsed.reason)
                    }
                } catch (e: Throwable) {
                    listener.onRejected("处理异常：${e.javaClass.simpleName} ${e.message}")
                }
            }
        } catch (e: Exception) {
            // close() 会打断阻塞中的 receive()，此时 running 已置 false，不算错误
            if (running.get()) listener.onError(e)
        } finally {
            running.set(false)
            runCatching { datagram.close() }
            socket = null
            Log.i(TAG, "[udp] 接收停止，本轮共 $received 个包")
            listener.onStopped()
        }
    }

    fun close() {
        running.set(false)
        // 关闭 socket 才能解除阻塞中的 receive()
        runCatching { socket?.close() }
        socket = null
        thread?.interrupt()
        thread = null
    }

    private companion object {
        const val TAG = "G520EegUdp"
        const val MAX_DATAGRAM = 65507
        const val RECEIVE_BUFFER_BYTES = 1024 * 1024

        /** 只对前若干个包打印完整 UDP 原文，避免 raw 包刷屏。 */
        const val LOG_RAW_TEXT_PACKETS = 6L
    }
}

package com.goolton.g520.phone.cast

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import com.goolton.g520.cast.proto.CastCommands
import java.net.Inet4Address
import java.net.InetAddress

/** 投屏实际使用的链路类型，只用于界面文案与日志。 */
enum class CastTransport { WIFI, USB }

/**
 * 一个可连的眼镜端点。
 *
 * [network] 是该地址所在的那张网卡：Pad 可能同时开着 Wi-Fi 与数据线，
 * 不把 socket 绑到对应网络时，系统会按默认路由把包发到别的网卡。
 */
data class CastEndpoint(
    val host: String,
    val port: Int = CastCommands.DEFAULT_PORT,
    val network: Network? = null,
    val transport: CastTransport = CastTransport.WIFI
)

/**
 * 选路：优先使用眼镜在 `cast_status.ip` 里上报的地址（Wi-Fi 优先），
 * 缺省时回退 USB 数据线的网关 `192.168.42.129`。
 *
 * 上报地址可能落在任意网段的 Wi-Fi 上，所以按“与哪个本地网络同网段”
 * 来决定 bindSocket，而不是固定绑到某类传输。
 */
class CastEndpointResolver(private val context: Context) {

    private val cm: ConnectivityManager?
        get() = context.getSystemService(ConnectivityManager::class.java)

    /**
     * 按眼镜上报的地址解析端点。
     *
     * @param ip 眼镜在 `cast_status` 里上报的 IPv4；null/空表示没上报，回退数据线
     * @param port 眼镜给出的监听端口
     * @return 无可用端点（既没有上报地址也没有数据线）时返回 null
     */
    fun endpointFor(ip: String?, port: Int = CastCommands.DEFAULT_PORT): CastEndpoint? {
        if (!ip.isNullOrBlank()) {
            val wired = wiredEndpoint()
            if (wired != null && wired.host == ip) {
                return wired.copy(port = port, transport = CastTransport.USB)
            }
            val matched = networkForAddress(ip)
            val transport = if (matched.second?.let { isWiredCaps(it) } == true) {
                CastTransport.USB
            } else {
                CastTransport.WIFI
            }
            Log.i(TAG, "[net] 选用上报地址 $ip:$port（${transport.name}），网络 ${matched.first}")
            return CastEndpoint(host = ip, port = port, network = matched.first, transport = transport)
        }
        return wiredEndpoint()?.copy(port = port)
    }

    /** 取数据线端点；没有插线或网络未就绪时返回 null。 */
    fun wiredEndpoint(): CastEndpoint? {
        val manager = cm ?: return null
        val networks = runCatching { manager.allNetworks }.getOrNull().orEmpty()

        var best: Pair<Int, CastEndpoint>? = null
        for (network in networks) {
            val caps = runCatching { manager.getNetworkCapabilities(network) }.getOrNull() ?: continue
            if (!isWiredCaps(caps)) continue
            val props = runCatching { manager.getLinkProperties(network) }.getOrNull() ?: continue
            val host = gatewayOf(props) ?: continue
            val score = scoreOf(props, host)
            val endpoint = CastEndpoint(host = host, network = network, transport = CastTransport.USB)
            Log.i(TAG, "[usb] 候选 ${props.interfaceName} 网关=$host 优先级=$score")
            if (best == null || score > best.first) best = score to endpoint
        }

        return best?.second?.also {
            Log.i(TAG, "[usb] 选用 ${it.host}，网络 ${it.network}")
        } ?: run {
            Log.i(TAG, "[usb] 没有可用的数据线网络")
            null
        }
    }

    /** 找地址所在的本地网络：链路地址与目标同网段即命中。 */
    private fun networkForAddress(ip: String): Pair<Network?, NetworkCapabilities?> {
        val target = runCatching { InetAddress.getByName(ip) }.getOrNull() ?: return null to null
        val manager = cm ?: return null to null
        val networks = runCatching { manager.allNetworks }.getOrNull().orEmpty()
        for (network in networks) {
            val props = runCatching { manager.getLinkProperties(network) }.getOrNull() ?: continue
            val sameSubnet = props.linkAddresses.any { link ->
                val addr = link.address as? Inet4Address ?: return@any false
                val a = addr.address
                val b = (target as? Inet4Address)?.address ?: return@any false
                val prefix = link.prefixLength.coerceIn(0, 32)
                var bits = prefix
                for (i in 0 until 4) {
                    val take = bits.coerceAtMost(8)
                    if (take == 0) break
                    val mask = (0xFF shl (8 - take)) and 0xFF
                    if ((a[i].toInt() and mask) != (b[i].toInt() and mask)) return@any false
                    bits -= take
                }
                true
            }
            if (sameSubnet) {
                val caps = runCatching { manager.getNetworkCapabilities(network) }.getOrNull()
                return network to caps
            }
        }
        return null to null
    }

    private fun isWiredCaps(caps: NetworkCapabilities): Boolean =
        caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_USB)

    private fun scoreOf(props: LinkProperties, gateway: String): Int {
        var score = 0
        val iface = props.interfaceName?.lowercase().orEmpty()
        if (iface.startsWith("usb") || iface.startsWith("rndis")) score += 4
        if (gateway.startsWith(TETHER_PREFIX)) score += 4
        val hasTetherSubnet = props.linkAddresses.any {
            it.address.hostAddress?.startsWith(TETHER_PREFIX) == true
        }
        if (hasTetherSubnet) score += 2
        return score
    }

    /** 默认网关地址；没有默认路由（DHCP 未完成）时按 192.168.42.0/24 推导。 */
    private fun gatewayOf(props: LinkProperties): String? {
        props.routes
            .firstOrNull { it.isDefaultRoute && it.gateway != null }
            ?.gateway
            ?.hostAddress
            ?.takeIf { it.isNotBlank() }
            ?.let { return it }

        val has42 = props.linkAddresses.any {
            it.address.hostAddress?.startsWith(TETHER_PREFIX) == true
        }
        return if (has42) TETHER_GATEWAY else null
    }

    private companion object {
        private const val TAG = "G520CastEp"

        /** 眼镜侧 USB 网络共享的固定网关地址。 */
        private const val TETHER_GATEWAY = "192.168.42.129"

        /** Android USB 网络共享的固定网段前缀。 */
        private const val TETHER_PREFIX = "192.168.42."
    }
}

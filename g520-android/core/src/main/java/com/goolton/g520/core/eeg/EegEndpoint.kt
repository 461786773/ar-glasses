package com.goolton.g520.core.eeg

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.net.Inet4Address

/**
 * 手机本机在 Wi-Fi 上的接入点。
 *
 * 眼镜推流需要知道「往哪推」，所以这里要拿到手机自己的 Wi-Fi IPv4 和对应的 [Network]。
 * 注意：这不是眼镜媒体服务 [com.goolton.ble.protocol.NetConfig] 里的 ip，那个是眼镜的地址。
 */
data class EegEndpoint(val network: Network, val address: Inet4Address) {
    val ip: String get() = address.hostAddress ?: "0.0.0.0"
}

object WifiEndpointResolver {

    /** 找不到 Wi-Fi IPv4 时返回 failure，调用方据此提示「先连 Wi-Fi」。 */
    fun resolve(context: Context): Result<EegEndpoint> = runCatching {
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        manager.allNetworks.firstNotNullOfOrNull { network -> endpointOf(manager, network) }
            ?: error("没有可用的 Wi-Fi IPv4 地址")
    }

    private fun endpointOf(manager: ConnectivityManager, network: Network): EegEndpoint? {
        val capabilities = manager.getNetworkCapabilities(network) ?: return null
        if (!capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return null
        val address = manager.getLinkProperties(network)
            ?.linkAddresses
            ?.firstOrNull { it.address is Inet4Address }
            ?.address as? Inet4Address
            ?: return null
        return EegEndpoint(network, address)
    }
}

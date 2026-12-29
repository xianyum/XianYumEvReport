package cn.xianyum.evreport.config

import java.net.Inet4Address
import java.net.NetworkInterface

/** 查找车机在局域网中的 IPv4 地址（手机与车机同一 Wi-Fi / 车机热点时才能扫码访问）。 */
object LanAddress {

    /** 只认 Wi-Fi / 热点网卡：蜂窝网（rmnet/ccmni）、VPN、USB 等地址手机连不上，不能展示。 */
    private val LAN_INTERFACE_PREFIXES = listOf("wlan", "ap", "swlan", "softap")

    /** 返回 Wi-Fi / 热点网卡上的私有 IPv4；只有蜂窝网等拿不到可被手机访问的地址时返回 null。 */
    fun find(): String? {
        val candidates = ArrayList<String>()
        runCatching {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return null
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name ?: ""
                if (LAN_INTERFACE_PREFIXES.none { name.startsWith(it) }) continue
                val addresses = nif.inetAddresses
                while (addresses.hasMoreElements()) {
                    val addr = addresses.nextElement()
                    if (addr !is Inet4Address || addr.isLoopbackAddress) continue
                    val ip = addr.hostAddress ?: continue
                    if (!isPrivateIpv4(ip)) continue
                    candidates.add(ip)
                }
            }
        }
        return candidates.firstOrNull()
    }

    private fun isPrivateIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        return a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31)
    }
}

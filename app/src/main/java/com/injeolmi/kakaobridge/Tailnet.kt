package com.injeolmi.kakaobridge
import java.net.Inet4Address
import java.net.NetworkInterface

object Tailnet {
    /** Tailscale assigns 100.64.0.0/10 (CGNAT range) addresses. Returns first such IPv4, or null. */
    fun findTailscaleIp(): String? {
        return try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return null
            for (iface in ifaces) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in iface.inetAddresses) {
                    if (addr is Inet4Address && isTailscale(addr.address)) return addr.hostAddress
                }
            }
            null
        } catch (e: Exception) { null }
    }
    private fun isTailscale(b: ByteArray): Boolean {
        if (b.size != 4) return false
        val first = b[0].toInt() and 0xFF
        val second = b[1].toInt() and 0xFF
        return first == 100 && second in 64..127
    }
}

package cr.casttodo.app.core

import java.net.Inet4Address
import java.net.NetworkInterface

object Net {
    /** IP del celular en la red local. Ignora VPN y datos móviles. */
    fun lanAddress(): String? {
        val found = mutableListOf<Pair<Int, String>>()
        for (nif in NetworkInterface.getNetworkInterfaces() ?: return null) {
            if (!nif.isUp || nif.isLoopback || nif.isPointToPoint) continue
            val rank = when {
                nif.name.startsWith("wlan") -> 0
                nif.name.startsWith("eth") -> 1
                nif.name.startsWith("ap") || nif.name.startsWith("swlan") -> 2
                nif.name.startsWith("rmnet") || nif.name.startsWith("tun") -> continue
                else -> 3
            }
            for (a in nif.inetAddresses) {
                if (a is Inet4Address && a.isSiteLocalAddress) found += rank to a.hostAddress!!
            }
        }
        return found.minByOrNull { it.first }?.second
    }
}

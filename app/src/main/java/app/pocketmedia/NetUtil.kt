package app.pocketmedia

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Collections

object NetUtil {
    /** Best guess at the LAN address (Wi-Fi, hotspot or Ethernet). */
    fun localIp(): String? {
        val candidates = ArrayList<Pair<String, String>>() // name to ip
        try {
            for (ni in Collections.list(NetworkInterface.getNetworkInterfaces() ?: return null)) {
                if (!ni.isUp || ni.isLoopback) continue
                for (a in Collections.list(ni.inetAddresses)) {
                    if (a is Inet4Address && !a.isLoopbackAddress && a.isSiteLocalAddress) {
                        candidates.add(ni.name to (a.hostAddress ?: continue))
                    }
                }
            }
        } catch (e: Exception) {
            return null
        }
        val preferred = candidates.firstOrNull { (n, _) ->
            n.startsWith("wlan") || n.startsWith("ap") || n.startsWith("eth") || n.startsWith("swlan")
        }
        return (preferred ?: candidates.firstOrNull())?.second
    }
}

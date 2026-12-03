package app.pocketmedia

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * NanoHTTPD calls getHostName() on every client address. On a home LAN without reverse-DNS records
 * that lookup can stall for seconds, and Jellyfin clients flag the server as "too slow to respond".
 * Handing out addresses that already carry a host name makes that call return instantly.
 */
class NoDnsServerSocket : ServerSocket() {
    override fun accept(): Socket {
        val s = NoDnsSocket()
        implAccept(s)
        return s
    }

    private class NoDnsSocket : Socket() {
        override fun getInetAddress(): InetAddress? {
            val a = super.getInetAddress() ?: return null
            return try {
                InetAddress.getByAddress(a.hostAddress, a.address)
            } catch (e: Exception) {
                a
            }
        }
    }
}

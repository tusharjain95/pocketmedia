package app.pocketmedia

import android.util.Log
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress

/**
 * Answers the Jellyfin client auto-discovery broadcast (UDP 7359, "who is JellyfinServer?")
 * so the server shows up in the client's "Discovered servers" list.
 */
class Discovery(private val prefs: Prefs) : Thread("jf-discovery") {
    @Volatile private var socket: DatagramSocket? = null

    override fun run() {
        try {
            val s = DatagramSocket(null)
            s.reuseAddress = true
            s.bind(InetSocketAddress(PORT))
            socket = s
            val buf = ByteArray(512)
            while (!s.isClosed) {
                val p = DatagramPacket(buf, buf.size)
                s.receive(p)
                val msg = String(p.data, 0, p.length, Charsets.UTF_8)
                if (!msg.contains("who is JellyfinServer", ignoreCase = true)) continue
                val ip = NetUtil.localIp() ?: continue
                val reply = JSONObject()
                    .put("Address", "http://$ip:${prefs.port}")
                    .put("Id", prefs.serverId)
                    .put("Name", prefs.serverName)
                    .put("EndpointAddress", JSONObject.NULL)
                    .toString().toByteArray(Charsets.UTF_8)
                s.send(DatagramPacket(reply, reply.size, p.address, p.port))
            }
        } catch (e: Exception) {
            if (socket?.isClosed != true) Log.w(TAG, "discovery stopped: ${e.message}")
        }
    }

    fun shutdown() {
        try { socket?.close() } catch (e: Exception) { /* ignore */ }
    }

    companion object {
        const val PORT = 7359
        private const val TAG = "Discovery"
    }
}

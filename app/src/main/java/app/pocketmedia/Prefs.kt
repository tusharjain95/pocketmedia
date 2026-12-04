package app.pocketmedia

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

class Prefs(context: Context) {
    private val sp: SharedPreferences =
        context.applicationContext.getSharedPreferences("pocketmedia", Context.MODE_PRIVATE)

    data class Folder(val uri: String, val name: String)

    val serverId: String
        @Synchronized get() {
            var id = sp.getString("serverId", null)
            if (id == null) {
                id = UUID.randomUUID().toString().replace("-", "")
                sp.edit().putString("serverId", id).apply()
            }
            return id
        }

    /** Random per-install secret used to derive login tokens that survive server restarts. */
    val tokenSecret: String
        @Synchronized get() {
            var v = sp.getString("tokenSecret", null)
            if (v == null) {
                val b = ByteArray(32)
                java.security.SecureRandom().nextBytes(b)
                v = b.joinToString("") { "%02x".format(it.toInt() and 0xff) }
                sp.edit().putString("tokenSecret", v).apply()
            }
            return v
        }

    /** Adopts another install's identity so existing client logins/library ids keep working (settings import). */
    fun restoreIdentity(serverId: String, tokenSecret: String) {
        sp.edit().putString("serverId", serverId).putString("tokenSecret", tokenSecret).apply()
    }

    var serverName: String
        get() = sp.getString("serverName", null) ?: "PocketMedia (${Build.MODEL})"
        set(v) = sp.edit().putString("serverName", v.ifBlank { "PocketMedia" }).apply()

    /** Version string advertised to Jellyfin clients, which refuse servers older than they expect. */
    var reportedVersion: String
        get() = sp.getString("reportedVersion", null) ?: DEFAULT_VERSION
        set(v) = sp.edit().putString("reportedVersion", if (VERSION_RE.matches(v.trim())) v.trim() else DEFAULT_VERSION).apply()

    var port: Int
        get() = sp.getInt("port", 8096)
        set(v) = sp.edit().putInt("port", v).apply()

    var userName: String
        get() = sp.getString("userName", null) ?: "user"
        set(v) = sp.edit().putString("userName", v.ifBlank { "user" }).apply()

    /** Empty = open access on the local network. */
    var password: String
        get() = sp.getString("password", null) ?: ""
        set(v) = sp.edit().putString("password", v).apply()

    var autoStart: Boolean
        get() = sp.getBoolean("autoStart", false)
        set(v) = sp.edit().putBoolean("autoStart", v).apply()

    var folders: List<Folder>
        @Synchronized get() {
            val raw = sp.getString("folders", null) ?: return emptyList()
            return try {
                val arr = JSONArray(raw)
                (0 until arr.length()).map {
                    val o = arr.getJSONObject(it)
                    Folder(o.getString("uri"), o.optString("name", "Library"))
                }
            } catch (e: Exception) {
                emptyList()
            }
        }
        @Synchronized set(v) {
            val arr = JSONArray()
            v.forEach { arr.put(JSONObject().put("uri", it.uri).put("name", it.name)) }
            sp.edit().putString("folders", arr.toString()).apply()
        }

    companion object {
        const val DEFAULT_VERSION = "12.99.0"
        private val VERSION_RE = Regex("""\d+\.\d+\.\d+""")
    }
}

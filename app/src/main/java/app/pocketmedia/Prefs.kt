package app.pocketmedia

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

class Prefs(context: Context) {
    private val app = context.applicationContext
    private val sp: SharedPreferences =
        app.getSharedPreferences("pocketmedia", Context.MODE_PRIVATE)
    private val cipher: SecretCipher = KeystoreSecretCipher(app)
    private val secretLock = Any()

    @Volatile private var cachedPassword: String? = null
    @Volatile private var cachedState: PasswordState? = null

    data class Folder(val uri: String, val name: String)

    /** Whether a password is set, and whether the one on disk can still be unlocked. */
    enum class PasswordState { NONE, SET, LOCKED }

    init {
        // Existing installs keep a plain password; move it under Keystore encryption on first start.
        migratePassword()
    }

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

    /**
     * Empty = open access on the local network. Also empty while [passwordState] is LOCKED, so callers
     * that decide whether to authenticate must check [passwordLocked] first.
     */
    var password: String
        get() = synchronized(secretLock) { resolve().second }
        set(v) = storePassword(v)

    val passwordState: PasswordState
        get() = synchronized(secretLock) { resolve().first }

    /**
     * True when a password is stored but its Keystore key is gone (device restored, backup restored to
     * another phone, screen lock changed). The server must not start in that state, and the app offers
     * "set a new password" in Server settings, which clears it.
     */
    val passwordLocked: Boolean
        get() = passwordState == PasswordState.LOCKED

    /** Stores [v] encrypted. Empty clears the password (open access on the network). */
    private fun storePassword(v: String) {
        synchronized(secretLock) {
            val sealed = if (v.isEmpty()) null else SecretBox.seal(v, cipher)
            val e = sp.edit().remove(KEY_PASSWORD_PLAIN)
            if (sealed != null) {
                e.putString(KEY_PASSWORD_SEALED, sealed)
            } else {
                e.remove(KEY_PASSWORD_SEALED)
                // No usable Keystore key: keep the password in plain preferences rather than refuse it,
                // so an old device or a wiped keystore can't lock the user out of his own server.
                if (v.isNotEmpty()) {
                    e.putString(KEY_PASSWORD_PLAIN, v)
                    DiagLog.add("SECRETS: no keystore key available; password stored unencrypted (never exported)")
                }
            }
            e.commit()
            cachedPassword = v
            cachedState = if (v.isEmpty()) PasswordState.NONE else PasswordState.SET
        }
    }

    private fun resolve(): Pair<PasswordState, String> {
        cachedState?.let { return it to (cachedPassword ?: "") }
        val sealed = sp.getString(KEY_PASSWORD_SEALED, null)
        if (sealed != null) {
            val plain = SecretBox.open(sealed, cipher)
            if (plain == null) {
                cachedState = PasswordState.LOCKED
                cachedPassword = ""
                return PasswordState.LOCKED to ""
            }
            cachedState = PasswordState.SET
            cachedPassword = plain
            return PasswordState.SET to plain
        }
        val legacy = sp.getString(KEY_PASSWORD_PLAIN, null)
        if (!legacy.isNullOrEmpty()) {
            cachedState = PasswordState.SET
            cachedPassword = legacy
            return PasswordState.SET to legacy
        }
        cachedState = PasswordState.NONE
        cachedPassword = ""
        return PasswordState.NONE to ""
    }

    /** Encrypts a plaintext password left by an older version. Best-effort: never throws, never loses it. */
    private fun migratePassword() {
        synchronized(secretLock) {
            val legacy = sp.getString(KEY_PASSWORD_PLAIN, null) ?: return
            if (legacy.isEmpty()) {
                sp.edit().remove(KEY_PASSWORD_PLAIN).apply()
                return
            }
            val sealed = SecretBox.seal(legacy, cipher)
            if (sealed == null) {
                DiagLog.add("SECRETS: keystore key unavailable; password stays in plain preferences for now (still never exported)")
                return
            }
            sp.edit().putString(KEY_PASSWORD_SEALED, sealed).remove(KEY_PASSWORD_PLAIN).commit()
            DiagLog.add("SECRETS: saved password encrypted with the Android Keystore key")
        }
    }

    /** Why the last start attempt was refused, shown in the UI after the service has stopped. Empty when fine. */
    var lastStartProblem: String
        get() = sp.getString("lastStartProblem", null) ?: ""
        set(v) = sp.edit().putString("lastStartProblem", v).apply()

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

        /** Plaintext password key used by versions before Keystore encryption. Migrated on first start. */
        private const val KEY_PASSWORD_PLAIN = "password"

        /** Sealed password, see [SecretBox]. */
        private const val KEY_PASSWORD_SEALED = "password.sealed"
    }
}

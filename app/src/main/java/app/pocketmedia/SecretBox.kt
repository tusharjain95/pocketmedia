package app.pocketmedia

/**
 * Encrypts and decrypts the small secrets this app stores locally (today: the server password).
 *
 * An implementation owns its payload framing and must be able to decrypt anything it produced.
 * Returning null means "the key is not usable on this device right now" and is never an exception:
 * callers have to stay usable in that state instead of crashing or locking the user out.
 */
interface SecretCipher {
    fun encrypt(plain: ByteArray): ByteArray?
    fun decrypt(payload: ByteArray): ByteArray?
}

/**
 * The stored form of a secret: `v1:` followed by the cipher payload in hex.
 *
 * Hex (rather than Base64) keeps this file free of Android APIs, so the framing and every failure
 * mode below are covered by plain JVM unit tests instead of only by a device.
 */
object SecretBox {
    const val PREFIX = "v1:"

    /** Returns the stored form, or null when the device can't encrypt right now. */
    fun seal(plain: String, cipher: SecretCipher): String? {
        // A Keystore that is being reset can throw instead of returning null; never let that reach the UI.
        val payload = try { cipher.encrypt(plain.toByteArray(Charsets.UTF_8)) } catch (e: Exception) { null } ?: return null
        if (payload.isEmpty()) return null
        return PREFIX + hex(payload)
    }

    /** Returns the plaintext, or null when the blob is malformed, tampered with, or its key is gone. */
    fun open(sealed: String, cipher: SecretCipher): String? {
        if (!sealed.startsWith(PREFIX)) return null
        val payload = unhex(sealed.substring(PREFIX.length)) ?: return null
        if (payload.isEmpty()) return null
        val plain = try { cipher.decrypt(payload) } catch (e: Exception) { null } ?: return null
        return String(plain, Charsets.UTF_8)
    }

    fun isSealed(value: String?): Boolean =
        value != null && value.length > PREFIX.length && value.startsWith(PREFIX)

    fun hex(bytes: ByteArray): String {
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val v = b.toInt() and 0xff
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
        }
        return sb.toString()
    }

    /** Strict hex decoder: null on odd length or any non-hex character. */
    fun unhex(s: String): ByteArray? {
        if (s.length % 2 != 0) return null
        val out = ByteArray(s.length / 2)
        for (i in out.indices) {
            val hi = nibble(s[i * 2]) ?: return null
            val lo = nibble(s[i * 2 + 1]) ?: return null
            out[i] = ((hi shl 4) or lo).toByte()
        }
        return out
    }

    private fun nibble(c: Char): Int? = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> null
    }

    private const val HEX = "0123456789abcdef"
}

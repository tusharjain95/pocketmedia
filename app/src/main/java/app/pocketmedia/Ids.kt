package app.pocketmedia

import java.security.MessageDigest

/** Jellyfin uses 32-char lowercase hex GUIDs without dashes; we derive stable ones from strings. */
object Ids {
    fun md5(s: String): String {
        val d = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(32)
        for (b in d) sb.append("%02x".format(b.toInt() and 0xff))
        return sb.toString()
    }

    /** Normalises ids that clients may send with dashes or upper case. */
    fun clean(s: String): String = s.replace("-", "").lowercase()
}

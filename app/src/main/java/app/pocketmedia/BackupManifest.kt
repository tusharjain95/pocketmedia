package app.pocketmedia

import java.io.File
import java.security.MessageDigest

/**
 * The header of a backup file: what it is, which version wrote it, and the checksums that prove the
 * archive arrived intact. Plain `key=value` lines rather than JSON so this stays free of Android
 * APIs and can be unit-tested.
 */
object BackupManifest {
    const val FORMAT = "pocketmedia-backup"
    const val VERSION = 1

    class Data(
        val version: Int,
        val createdAt: Long,
        val appVersion: String,
        val dbSha256: String,
        val dbBytes: Long,
        val configSha256: String,
    )

    fun encode(d: Data): String = buildString {
        append("format=").append(FORMAT).append('\n')
        append("version=").append(d.version).append('\n')
        append("created=").append(d.createdAt).append('\n')
        append("app=").append(d.appVersion.replace('\n', ' ')).append('\n')
        append("db.sha256=").append(d.dbSha256).append('\n')
        append("db.bytes=").append(d.dbBytes).append('\n')
        append("config.sha256=").append(d.configSha256).append('\n')
    }

    /** Throws IllegalArgumentException with a message meant for the user. */
    fun decode(text: String): Data {
        val map = HashMap<String, String>()
        text.lineSequence().forEach { line ->
            if (line.isBlank() || line.startsWith("#")) return@forEach
            val i = line.indexOf('=')
            if (i > 0) map[line.substring(0, i).trim()] = line.substring(i + 1).trim()
        }
        require(map["format"] == FORMAT) { "This isn't a PocketMedia backup file" }
        val version = map["version"]?.toIntOrNull() ?: throw IllegalArgumentException("This backup file has no version")
        require(version in 1..VERSION) { "This backup was made by a newer version of PocketMedia" }
        val dbSha = map["db.sha256"] ?: ""
        require(SHA256_RE.matches(dbSha)) { "This backup file has no usable checksum" }
        val dbBytes = map["db.bytes"]?.toLongOrNull() ?: 0L
        require(dbBytes > 0L) { "This backup file has no usable size" }
        val configSha = map["config.sha256"] ?: ""
        require(SHA256_RE.matches(configSha)) { "This backup file has no usable checksum for its settings" }
        return Data(
            version = version,
            createdAt = map["created"]?.toLongOrNull() ?: 0L,
            appVersion = map["app"] ?: "",
            dbSha256 = dbSha,
            dbBytes = dbBytes,
            configSha256 = configSha,
        )
    }

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xff) }

    fun sha256Hex(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }

    private val SHA256_RE = Regex("[0-9a-f]{64}")
}

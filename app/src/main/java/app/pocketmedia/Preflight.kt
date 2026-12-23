package app.pocketmedia

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket

/**
 * Checks that have to pass before the HTTP server is allowed to start, so a start that cannot work
 * says why instead of stopping silently.
 *
 * The decision logic is pure Kotlin over [Env] and unit-tested; [AndroidEnv] supplies the real
 * answers (free space, port, permissions) on a device.
 */
object Preflight {

    /** Below this the index, thumbnails and the app's own writes get risky. */
    const val MIN_FREE_BYTES = 50L * 1024 * 1024

    enum class Code { PASSWORD_LOCKED, STORAGE_PERMISSION, SAF_GRANT_LOST, LOW_STORAGE, PORT_IN_USE }

    data class Folder(val uri: String, val name: String)

    /**
     * @param blocking false for a problem the server can run around, such as one folder Android no
     *   longer hands back: the rest of the library keeps serving and that folder is marked unavailable.
     * @param folderUris the folders this issue is about, for marking them in the app.
     */
    data class Issue(
        val code: Code,
        val title: String,
        val message: String,
        val blocking: Boolean = true,
        val folderUris: List<String> = emptyList(),
    )

    interface Env {
        fun freeBytes(): Long
        fun portInUse(port: Int): Boolean

        /** True when a folder needs plain-path storage access that the app no longer has. */
        fun storagePermissionMissing(): Boolean

        /** Persisted SAF tree permissions the app currently holds. */
        fun grantedSafUris(): Set<String>

        fun passwordLocked(): Boolean
    }

    /** Every problem found, most important first. Empty means the server can start. */
    fun check(env: Env, port: Int, folders: List<Folder>): List<Issue> {
        val issues = ArrayList<Issue>()

        if (env.passwordLocked()) {
            issues.add(
                Issue(
                    Code.PASSWORD_LOCKED,
                    "Password locked",
                    "The saved password can't be unlocked on this device (this happens after a phone restore or a " +
                        "screen-lock change). Open Server settings and set the password again, or clear it to allow " +
                        "open access. The server stays off until then, so it never runs without the password you chose.",
                )
            )
        }

        if (folders.any { isPlainPath(it.uri) } && env.storagePermissionMissing()) {
            issues.add(
                Issue(
                    Code.STORAGE_PERMISSION,
                    "Storage access revoked",
                    "Android no longer lets PocketMedia read your internal storage, so your folder(s) can't be scanned. " +
                        "Allow \"All files access\" for PocketMedia in Android settings, then tap Start server again.",
                )
            )
        }

        val granted = env.grantedSafUris()
        val lost = folders.filter { !isPlainPath(it.uri) && it.uri !in granted }
        if (lost.isNotEmpty()) {
            issues.add(
                Issue(
                    Code.SAF_GRANT_LOST,
                    "Folder unavailable",
                    "Access to " + lost.joinToString(", ") { "\"${it.name}\"" } +
                        " was lost (USB unplugged, SD card removed, or Android reset the permission). " +
                        "The server runs without it and keeps the rest of the library. Plug it back in, or " +
                        "re-add it with \"Add folder\", or remove it if it's gone for good.",
                    blocking = false,
                    folderUris = lost.map { it.uri },
                )
            )
        }

        val free = env.freeBytes()
        if (free < MIN_FREE_BYTES) {
            issues.add(
                Issue(
                    Code.LOW_STORAGE,
                    "Not enough free storage",
                    "Only ${mb(free)} MB of free storage; the server needs at least ${MIN_FREE_BYTES / (1024 * 1024)} MB " +
                        "to keep its index. Free up space on the device (or move files off it) and tap Start server again.",
                )
            )
        }

        if (env.portInUse(port)) {
            issues.add(
                Issue(
                    Code.PORT_IN_USE,
                    "Port $port is in use",
                    "Another app on this device is already using port $port. Close that app, or change the port in " +
                        "Server settings (any free port above 1024 works), then tap Start server again.",
                )
            )
        }
        return issues
    }

    private fun isPlainPath(uri: String) = uri.startsWith("file:")

    private fun mb(bytes: Long) = (bytes / (1024 * 1024)).coerceAtLeast(0)

    /** Real device answers. */
    class AndroidEnv(private val ctx: Context, private val prefs: Prefs) : Env {
        override fun freeBytes(): Long = try {
            StatFs(ctx.filesDir.absolutePath).availableBytes
        } catch (e: Exception) {
            Long.MAX_VALUE // unknown: don't block a start over a stat that failed
        }

        override fun portInUse(port: Int): Boolean {
            if (canBind(port)) return false
            // One retry: a port we ourselves just released can still refuse the first bind.
            try { Thread.sleep(150) } catch (e: InterruptedException) { /* ignore */ }
            return !canBind(port)
        }

        private fun canBind(port: Int): Boolean = try {
            ServerSocket().use { s ->
                s.reuseAddress = true
                s.bind(InetSocketAddress(port))
            }
            true
        } catch (e: IOException) {
            false
        }

        override fun storagePermissionMissing(): Boolean = !hasAllFilesAccess(ctx)

        override fun grantedSafUris(): Set<String> =
            ctx.contentResolver.persistedUriPermissions.filter { it.isReadPermission }.map { it.uri.toString() }.toSet()

        override fun passwordLocked(): Boolean = prefs.passwordLocked
    }

    /** Same rule the UI uses for its "All files access" prompts. */
    fun hasAllFilesAccess(ctx: Context): Boolean = when {
        Build.VERSION.SDK_INT >= 30 -> Environment.isExternalStorageManager()
        Build.VERSION.SDK_INT >= 23 ->
            ctx.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        else -> true
    }

    /** Only used to describe a folder that Android won't hand back. */
    fun folderName(ctx: Context, uri: String): String =
        try { Storage.displayName(ctx, Uri.parse(uri)) } catch (e: Exception) { File(uri).name }
}

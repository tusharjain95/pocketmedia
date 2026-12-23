package app.pocketmedia

import android.content.Context
import java.io.BufferedOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * One-file backup of everything that cannot be rebuilt: the SQLite index (which also holds the watch
 * state) and the server settings. Media files are not included; the index is rebuilt by a rescan.
 *
 * Restore is deliberately paranoid, because the index is the only copy of the watch history:
 *  1. the archive is unpacked into a staging directory and checked against its own checksums,
 *  2. `PRAGMA integrity_check` runs on the staged index (plus a check that the tables are there),
 *  3. the settings in the archive are parsed but nothing is applied yet,
 *  4. the live index is copied to `media.db.rollback` and the current settings are snapshotted,
 *  5. only then is the staged index swapped in, and the swapped-in file is checked again,
 *  6. any failure puts the previous index and settings back.
 * A backup that fails any check leaves the app exactly as it was.
 */
object Backup {
    const val EXTENSION = "pmbackup"

    private const val ENTRY_MANIFEST = "manifest.txt"
    private const val ENTRY_DB = "media.db"
    private const val ENTRY_CONFIG = "config.json"
    private const val MAX_DB_BYTES = 1_000_000_000L
    private const val MAX_CONFIG_BYTES = 8_000_000L

    class Failure(message: String) : Exception(message)

    data class Outcome(val ok: Boolean, val message: String)

    /** Writes the archive to [out]. Throws [Failure] with a readable message. */
    fun write(ctx: Context, prefs: Prefs, db: MediaDb, out: OutputStream, appVersion: String) {
        val tmp = File(ctx.cacheDir, "backup-tmp").apply { deleteRecursively(); mkdirs() }
        try {
            val dbCopy = File(tmp, ENTRY_DB)
            db.exportTo(dbCopy)
            db.integrityProblem(dbCopy)?.let { throw Failure("the index copy failed its check: $it") }

            val config = ConfigIo.export(prefs, db, includeWatch = false)
            val configBytes = config.toByteArray(Charsets.UTF_8)
            val manifest = BackupManifest.Data(
                version = BackupManifest.VERSION,
                createdAt = System.currentTimeMillis(),
                appVersion = appVersion,
                dbSha256 = BackupManifest.sha256Hex(dbCopy),
                dbBytes = dbCopy.length(),
                configSha256 = BackupManifest.sha256Hex(configBytes),
            )
            ZipOutputStream(BufferedOutputStream(out)).use { zip ->
                zip.putNextEntry(ZipEntry(ENTRY_MANIFEST))
                zip.write(BackupManifest.encode(manifest).toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                zip.putNextEntry(ZipEntry(ENTRY_DB))
                dbCopy.inputStream().use { it.copyTo(zip, 64 * 1024) }
                zip.closeEntry()
                zip.putNextEntry(ZipEntry(ENTRY_CONFIG))
                zip.write(configBytes)
                zip.closeEntry()
            }
        } finally {
            tmp.deleteRecursively()
        }
    }

    /** Restores [input] over the live index and settings. Never throws; a failure means nothing changed. */
    fun restore(ctx: Context, prefs: Prefs, db: MediaDb, input: InputStream): Outcome {
        val staging = File(ctx.filesDir, "restore-staging")
        try {
            staging.deleteRecursively()
            staging.mkdirs()
            val manifestText = extract(input, staging)
            val manifest = try {
                BackupManifest.decode(manifestText)
            } catch (e: IllegalArgumentException) {
                return Outcome(false, e.message ?: "This isn't a PocketMedia backup file")
            }

            val stagedDb = File(staging, ENTRY_DB)
            if (stagedDb.length() != manifest.dbBytes) {
                return Outcome(false, "The backup is incomplete: its index is ${stagedDb.length()} bytes instead of ${manifest.dbBytes}.")
            }
            if (BackupManifest.sha256Hex(stagedDb) != manifest.dbSha256) {
                return Outcome(false, "The backup is damaged: the index doesn't match its checksum.")
            }
            val stagedConfig = File(staging, ENTRY_CONFIG)
            if (BackupManifest.sha256Hex(stagedConfig) != manifest.configSha256) {
                return Outcome(false, "The backup is damaged: the settings don't match their checksum.")
            }
            db.integrityProblem(stagedDb)?.let { return Outcome(false, "The backup can't be restored: $it.") }

            val configText = stagedConfig.readText()
            try {
                ConfigIo.parse(configText)
            } catch (e: Exception) {
                return Outcome(false, e.message ?: "The settings in the backup can't be read")
            }

            // Settings are applied first because they are reversible in memory; the index swap is last
            // and is the only step that touches files that matter.
            val settingsBefore = ConfigIo.export(prefs, db, includeWatch = false)
            // A restore replaces the settings, folders included, so the rollback below has to put the
            // previous list back exactly - the folder list is what a half-finished restore used to leave dirty.
            val foldersBefore = prefs.folders
            val unavailableBefore = prefs.unavailableFolders
            try {
                ConfigIo.import(ctx, prefs, db, configText, replaceFolders = true)
            } catch (e: Exception) {
                restoreSettings(ctx, prefs, db, settingsBefore)
                prefs.folders = foldersBefore
                prefs.unavailableFolders = unavailableBefore
                return Outcome(false, "The settings in the backup could not be applied: ${e.message ?: "unknown error"}")
            }

            db.closeForSwap()
            val result = SafeRestore.install(
                staged = stagedDb,
                target = db.dbFile(ctx),
                rollback = db.rollbackFile(ctx),
                verify = { f -> db.integrityProblem(f) },
            )
            if (!result.ok) {
                restoreSettings(ctx, prefs, db, settingsBefore)
                prefs.folders = foldersBefore
                prefs.unavailableFolders = unavailableBefore
                reopen(db)
                val why = if (result.previousRestored) "" else " The previous index could not be put back automatically; restore the settings and run a rescan."
                return Outcome(false, "Restore failed: ${result.reason}.$why Nothing was changed.")
            }

            try {
                db.reopenAfterSwap()
            } catch (e: Exception) {
                val back = SafeRestore.rollbackTo(db.rollbackFile(ctx), db.dbFile(ctx))
                restoreSettings(ctx, prefs, db, settingsBefore)
                prefs.folders = foldersBefore
                prefs.unavailableFolders = unavailableBefore
                reopen(db)
                return Outcome(
                    false,
                    if (back) "The restored index could not be opened, so the previous one is back."
                    else "The restored index could not be opened and the previous one could not be put back. Restore your backup again or rescan the library.",
                )
            }

            val items = try { db.count() } catch (e: Exception) { 0 }
            return Outcome(
                true,
                "Restored $items media items and their watch state. The index this replaced is kept as ${db.rollbackFile(ctx).name}.",
            )
        } catch (e: Exception) {
            DiagLog.error("backup restore failed", e)
            return Outcome(false, "Restore failed: ${e.message ?: e.javaClass.simpleName}. Nothing was changed.")
        } finally {
            // The staged copy is either installed (moved out) or rejected; either way it is not needed.
            staging.deleteRecursively()
        }
    }

    /** Unpacks the archive into [dir] and returns the manifest text. Rejects anything unexpected. */
    private fun extract(input: InputStream, dir: File): String {
        var manifest: String? = null
        var sawDb = false
        var sawConfig = false
        ZipInputStream(input.buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val name = entry.name.substringAfterLast('/')
                when {
                    name == ENTRY_MANIFEST -> {
                        if (entry.size > MAX_CONFIG_BYTES) throw Failure("This backup file is malformed")
                        manifest = zip.readBytesLimited(MAX_CONFIG_BYTES).toString(Charsets.UTF_8)
                    }
                    name == ENTRY_DB -> {
                        writeLimited(zip, File(dir, ENTRY_DB), MAX_DB_BYTES)
                        sawDb = true
                    }
                    name == ENTRY_CONFIG -> {
                        writeLimited(zip, File(dir, ENTRY_CONFIG), MAX_CONFIG_BYTES)
                        sawConfig = true
                    }
                    else -> { /* ignore anything we did not write ourselves */ }
                }
                zip.closeEntry()
            }
        }
        val manifestText = manifest ?: throw Failure("This file is not a PocketMedia backup (no manifest inside)")
        if (!sawDb) throw Failure("This backup has no index inside")
        if (!sawConfig) throw Failure("This backup has no settings inside")
        return manifestText
    }

    private fun writeLimited(zip: ZipInputStream, target: File, max: Long) {
        target.outputStream().use { out ->
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = zip.read(buf)
                if (n <= 0) break
                total += n
                if (total > max) throw Failure("This backup file is too large to restore")
                out.write(buf, 0, n)
            }
        }
    }

    private fun ZipInputStream.readBytesLimited(max: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        var total = 0L
        while (true) {
            val n = read(buf)
            if (n <= 0) break
            total += n
            if (total > max) throw Failure("This backup file is malformed")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun restoreSettings(ctx: Context, prefs: Prefs, db: MediaDb, snapshot: String) {
        try {
            ConfigIo.import(ctx, prefs, db, snapshot, replaceFolders = true)
        } catch (e: Exception) {
            DiagLog.error("could not restore settings snapshot", e)
        }
    }

    private fun reopen(db: MediaDb) {
        try {
            db.reopenAfterSwap()
        } catch (e: Exception) {
            DiagLog.error("index did not reopen after restore", e)
        }
    }
}

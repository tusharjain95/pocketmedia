package app.pocketmedia

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object ScanState {
    val running = AtomicBoolean(false)
    @Volatile var found = 0
    val scanning: Boolean get() = running.get()
}

/** Serialises scans on a single background thread; a request during a scan queues one more pass. */
object Library {
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "scanner").apply { priority = Thread.MIN_PRIORITY } }
    private val again = AtomicBoolean(false)

    fun rescan() {
        if (!ScanState.running.compareAndSet(false, true)) {
            again.set(true)
            return
        }
        exec.execute {
            try {
                do {
                    again.set(false)
                    ScanState.found = 0
                    val app = PocketApp.instance
                    Scanner(app, app.db, app.prefs).scanAll()
                } while (again.get())
            } catch (e: Exception) {
                Log.e(TAG, "scan failed", e)
                DiagLog.error("scan failed", e)
            } finally {
                ScanState.running.set(false)
            }
        }
    }

    private const val TAG = "Library"
}

object Storage {
    fun displayName(ctx: Context, tree: Uri): String {
        return try {
            val doc = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            ctx.contentResolver.query(doc, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
                ?: "Library"
        } catch (e: Exception) {
            "Library"
        }
    }
}

/**
 * Indexes media from two kinds of folders:
 *  - SAF trees (content://...): USB/OTG, SD cards, user-picked folders. Walked with raw DocumentsContract queries.
 *  - Plain paths (file://...): added through "All files access" for Download or all internal storage.
 */
class Scanner(private val ctx: Context, private val db: MediaDb, private val prefs: Prefs) {

    fun scanAll() {
        val folders = prefs.folders
        // Folders Android stopped handing back are skipped, not dropped: their index stays as it was,
        // so plugging the drive back in brings the library back without a full rescan.
        val unavailable = prefs.unavailableFolders
        val t0 = System.currentTimeMillis()
        DiagLog.add("SCAN START (${folders.size} folder(s), ${folders.count { it.uri in unavailable }} unavailable)")
        folders.forEach {
            if (it.uri in unavailable) return@forEach
            if (it.uri.startsWith("file:")) scanFiles(it) else scanSaf(it)
        }
        db.deleteLibsNotIn(folders.map { Ids.md5(it.uri) })
        db.reconcileUserData()
        DiagLog.add("SCAN DONE: ${ScanState.found} files seen in ${System.currentTimeMillis() - t0}ms")
    }

    /** Adds or refreshes one file in the index; unchanged files (same size + mtime) are not re-probed. */
    private fun index(
        lib: String, uri: Uri, name: String, type: MediaTypes.Info, size: Long, modified: Long,
        existing: Map<String, Pair<Long, Long>>, seen: MutableSet<String>,
    ) {
        val itemId = Ids.md5(uri.toString())
        seen.add(itemId)
        ScanState.found++

        val old = existing[itemId]
        if (old != null && old.first == size && old.second == modified) return

        val info = Prober.probe(ctx, uri)
        db.upsert(
            MediaDb.Item(
                id = itemId, lib = lib, uri = uri.toString(), name = name,
                title = MediaTypes.titleOf(name), container = MediaTypes.extension(name),
                mime = type.mime, kind = type.kind, size = size,
                durationMs = info?.durationMs ?: 0L, width = info?.width ?: 0,
                height = info?.height ?: 0, streams = (info?.streams ?: org.json.JSONArray()).toString(),
                modified = modified,
            )
        )
    }

    private fun scanFiles(folder: Prefs.Folder) {
        val root = File(Uri.parse(folder.uri).path ?: return)
        // Unreadable root (permission revoked, volume gone): keep the old index instead of wiping it.
        if (!root.isDirectory || root.listFiles() == null) return

        val lib = Ids.md5(folder.uri)
        val existing = db.existing(lib)
        val seen = HashSet<String>()
        val stack = java.util.ArrayDeque<File>()
        stack.push(root)
        while (stack.isNotEmpty()) {
            val dir = stack.pop()
            val children = dir.listFiles() ?: continue
            for (f in children) {
                val name = f.name
                if (name.startsWith(".")) continue
                if (f.isDirectory) {
                    stack.push(f)
                    continue
                }
                val type = MediaTypes.forFileName(name) ?: continue
                index(lib, Uri.fromFile(f), name, type, f.length(), f.lastModified(), existing, seen)
            }
        }
        db.deleteMissing(lib, seen)
    }

    private fun scanSaf(folder: Prefs.Folder) {
        val tree = Uri.parse(folder.uri)
        val lib = Ids.md5(folder.uri)
        val existing = db.existing(lib)
        val seen = HashSet<String>()
        var reachable = true
        var first = true

        val stack = java.util.ArrayDeque<String>()
        try {
            stack.push(DocumentsContract.getTreeDocumentId(tree))
        } catch (e: Exception) {
            return
        }

        while (stack.isNotEmpty()) {
            val docId = stack.pop()
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            val cursor = try {
                ctx.contentResolver.query(children, COLS, null, null, null)
            } catch (e: Exception) {
                null
            }
            if (cursor == null) {
                // Root unreachable (e.g. USB drive unplugged): keep the old index instead of wiping it.
                if (first) reachable = false
                first = false
                continue
            }
            first = false
            cursor.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    if (name.startsWith(".")) continue
                    val mime = c.getString(2) ?: ""
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        stack.push(id)
                        continue
                    }
                    val type = MediaTypes.forFileName(name) ?: continue
                    val size = if (c.isNull(3)) 0L else c.getLong(3)
                    val modified = if (c.isNull(4)) 0L else c.getLong(4)
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                    index(lib, uri, name, type, size, modified, existing, seen)
                }
            }
        }
        if (reachable) db.deleteMissing(lib, seen)
    }

    companion object {
        private val COLS = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
    }
}

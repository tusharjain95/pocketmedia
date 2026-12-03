package app.pocketmedia

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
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

/** Walks SAF trees with raw DocumentsContract queries (much faster than DocumentFile). */
class Scanner(private val ctx: Context, private val db: MediaDb, private val prefs: Prefs) {

    fun scanAll() {
        val folders = prefs.folders
        folders.forEach { scanTree(it) }
        db.deleteLibsNotIn(folders.map { Ids.md5(it.uri) })
    }

    private fun scanTree(folder: Prefs.Folder) {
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
                    val itemId = Ids.md5(uri.toString())
                    seen.add(itemId)
                    ScanState.found++

                    val old = existing[itemId]
                    if (old != null && old.first == size && old.second == modified) continue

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

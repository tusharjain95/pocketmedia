package app.pocketmedia

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** Tiny SQLite index of scanned media. No Room/kapt to keep the build and APK small. */
class MediaDb(ctx: Context) : SQLiteOpenHelper(ctx.applicationContext, "media.db", null, 1) {

    data class Item(
        val id: String,
        val lib: String,
        val uri: String,
        val name: String,
        val title: String,
        val container: String,
        val mime: String,
        val kind: String,
        val size: Long,
        val durationMs: Long,
        val width: Int,
        val height: Int,
        val streams: String,
        val modified: Long,
    )

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE items (" +
                "id TEXT PRIMARY KEY, lib TEXT NOT NULL, uri TEXT NOT NULL, name TEXT NOT NULL, " +
                "title TEXT NOT NULL, container TEXT NOT NULL, mime TEXT NOT NULL, kind TEXT NOT NULL, " +
                "size INTEGER NOT NULL, duration INTEGER NOT NULL, width INTEGER NOT NULL, " +
                "height INTEGER NOT NULL, streams TEXT NOT NULL, modified INTEGER NOT NULL)"
        )
        db.execSQL("CREATE INDEX idx_items_lib ON items(lib)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS items")
        onCreate(db)
    }

    private fun row(c: Cursor) = Item(
        id = c.getString(0), lib = c.getString(1), uri = c.getString(2), name = c.getString(3),
        title = c.getString(4), container = c.getString(5), mime = c.getString(6), kind = c.getString(7),
        size = c.getLong(8), durationMs = c.getLong(9), width = c.getInt(10), height = c.getInt(11),
        streams = c.getString(12), modified = c.getLong(13),
    )

    fun get(id: String): Item? =
        readableDatabase.rawQuery("SELECT $COLS FROM items WHERE id = ?", arrayOf(id)).use {
            if (it.moveToFirst()) row(it) else null
        }

    fun byIds(ids: List<String>): List<Item> = ids.mapNotNull { get(it) }

    fun count(lib: String? = null): Int {
        val (sql, args) = if (lib == null) "SELECT COUNT(*) FROM items" to emptyArray<String>()
        else "SELECT COUNT(*) FROM items WHERE lib = ?" to arrayOf(lib)
        return readableDatabase.rawQuery(sql, args).use { if (it.moveToFirst()) it.getInt(0) else 0 }
    }

    fun countKind(lib: String, kind: String): Int =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM items WHERE lib = ? AND kind = ?", arrayOf(lib, kind))
            .use { if (it.moveToFirst()) it.getInt(0) else 0 }

    fun query(
        lib: String?, kind: String?, search: String?,
        sortBy: String, desc: Boolean, start: Int, limit: Int,
    ): Pair<List<Item>, Int> {
        val where = ArrayList<String>()
        val args = ArrayList<String>()
        if (lib != null) { where.add("lib = ?"); args.add(lib) }
        if (kind != null) { where.add("kind = ?"); args.add(kind) }
        if (!search.isNullOrBlank()) { where.add("title LIKE ?"); args.add("%$search%") }
        val w = if (where.isEmpty()) "" else " WHERE " + where.joinToString(" AND ")
        val dir = if (desc) " DESC" else " ASC"
        val sort = sortBy.lowercase()
        val order = when {
            sort.contains("random") -> "RANDOM()"
            sort.contains("datecreated") || sort.contains("dateplayed") || sort.contains("premieredate") ->
                "modified$dir"
            else -> "title COLLATE NOCASE$dir"
        }
        val rdb = readableDatabase
        val total = rdb.rawQuery("SELECT COUNT(*) FROM items$w", args.toTypedArray())
            .use { if (it.moveToFirst()) it.getInt(0) else 0 }
        val paging = when {
            limit > 0 -> " LIMIT $limit OFFSET $start"
            start > 0 -> " LIMIT -1 OFFSET $start"
            else -> ""
        }
        val list = rdb.rawQuery("SELECT $COLS FROM items$w ORDER BY $order$paging", args.toTypedArray()).use {
            val out = ArrayList<Item>()
            while (it.moveToNext()) out.add(row(it))
            out
        }
        return list to total
    }

    /** id -> (size, modified) for incremental scans. */
    fun existing(lib: String): Map<String, Pair<Long, Long>> {
        val m = HashMap<String, Pair<Long, Long>>()
        readableDatabase.rawQuery("SELECT id, size, modified FROM items WHERE lib = ?", arrayOf(lib)).use {
            while (it.moveToNext()) m[it.getString(0)] = it.getLong(1) to it.getLong(2)
        }
        return m
    }

    fun upsert(i: Item) {
        val v = ContentValues().apply {
            put("id", i.id); put("lib", i.lib); put("uri", i.uri); put("name", i.name)
            put("title", i.title); put("container", i.container); put("mime", i.mime)
            put("kind", i.kind); put("size", i.size); put("duration", i.durationMs)
            put("width", i.width); put("height", i.height); put("streams", i.streams)
            put("modified", i.modified)
        }
        writableDatabase.insertWithOnConflict("items", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun deleteMissing(lib: String, keep: Set<String>) {
        val db = writableDatabase
        val stale = existing(lib).keys.filter { it !in keep }
        if (stale.isEmpty()) return
        db.beginTransaction()
        try {
            stale.forEach { db.delete("items", "id = ?", arrayOf(it)) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun deleteLibsNotIn(libs: Collection<String>) {
        val db = writableDatabase
        val all = db.rawQuery("SELECT DISTINCT lib FROM items", null).use {
            val l = ArrayList<String>(); while (it.moveToNext()) l.add(it.getString(0)); l
        }
        all.filter { it !in libs }.forEach { db.delete("items", "lib = ?", arrayOf(it)) }
    }

    companion object {
        private const val COLS =
            "id, lib, uri, name, title, container, mime, kind, size, duration, width, height, streams, modified"
    }
}

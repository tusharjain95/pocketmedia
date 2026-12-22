package app.pocketmedia

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.File

/** Tiny SQLite index of scanned media. No Room/kapt to keep the build and APK small. */
class MediaDb(ctx: Context) : SQLiteOpenHelper(ctx.applicationContext, DB_NAME, null, SCHEMA_VERSION) {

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

    /** Per-item watch state. Lives in its own table so rescans never touch it. */
    data class UserData(
        val id: String,
        val name: String,
        val size: Long,
        val ticks: Long,
        val playCount: Int,
        val played: Boolean,
        val favorite: Boolean,
        val lastPlayed: Long,
    )

    private fun createUserData(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS userdata ($USERDATA_DDL)")
    }

    override fun onCreate(db: SQLiteDatabase) {
        createUserData(db)
        db.execSQL("CREATE TABLE items ($ITEMS_DDL)")
        db.execSQL("CREATE INDEX idx_items_lib ON items(lib)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // v1 -> v2 only adds the userdata table; the media index is kept.
        createUserData(db)
    }

    // ---- watch state ---------------------------------------------------------------

    private fun udRow(c: Cursor) = UserData(
        id = c.getString(0), name = c.getString(1), size = c.getLong(2), ticks = c.getLong(3),
        playCount = c.getInt(4), played = c.getInt(5) != 0, favorite = c.getInt(6) != 0, lastPlayed = c.getLong(7),
    )

    fun userData(id: String): UserData? =
        readableDatabase.rawQuery("SELECT $UD_COLS FROM userdata WHERE id = ?", arrayOf(id)).use {
            if (it.moveToFirst()) udRow(it) else null
        }

    fun allUserData(): List<UserData> =
        readableDatabase.rawQuery("SELECT $UD_COLS FROM userdata", null).use {
            val l = ArrayList<UserData>(); while (it.moveToNext()) l.add(udRow(it)); l
        }

    private fun putUserData(u: UserData) {
        val v = ContentValues().apply {
            put("id", u.id); put("uname", u.name); put("usize", u.size); put("ticks", u.ticks)
            put("play_count", u.playCount); put("played", if (u.played) 1 else 0)
            put("favorite", if (u.favorite) 1 else 0); put("last_played", u.lastPlayed)
        }
        writableDatabase.insertWithOnConflict("userdata", null, v, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun base(id: String): UserData {
        userData(id)?.let { return it }
        val item = get(id)
        return UserData(id, item?.name ?: "", item?.size ?: 0, 0, 0, false, false, 0)
    }

    /**
     * Records a playback position (from Sessions/Playing/Progress and /Stopped).
     * Mirrors Jellyfin's defaults: under 5% watched is not resumable; past 90% counts as watched on stop.
     */
    @Synchronized
    fun savePlayback(id: String, ticks: Long, stopped: Boolean) {
        val item = get(id) ?: return
        val run = item.durationMs * 10_000L
        val cur = base(id)
        var t = ticks.coerceAtLeast(0)
        var played = cur.played
        var count = cur.playCount
        if (run > 0 && t * 100 >= run * 90) {
            if (stopped) { played = true; count += 1; t = 0 }
        } else if (run > 0 && t * 100 < run * 5) {
            t = 0
        } else if (t > 0) {
            played = false
        }
        putUserData(cur.copy(ticks = t, played = played, playCount = count, lastPlayed = System.currentTimeMillis()))
    }

    @Synchronized
    fun setPlayed(id: String, played: Boolean) {
        val cur = base(id)
        putUserData(
            cur.copy(
                played = played, ticks = 0,
                playCount = if (played) maxOf(cur.playCount, 1) else 0,
                lastPlayed = if (played) System.currentTimeMillis() else cur.lastPlayed,
            )
        )
    }

    @Synchronized
    fun setFavorite(id: String, fav: Boolean) {
        putUserData(base(id).copy(favorite = fav))
    }

    /** Continue-watching list: started but not finished, most recently played first. */
    fun resume(lib: String?, kind: String?, limit: Int): List<Item> {
        val where = StringBuilder("id IN (SELECT id FROM userdata WHERE ticks > 0 AND played = 0)")
        val args = ArrayList<String>()
        if (lib != null) { where.append(" AND lib = ?"); args.add(lib) }
        if (kind != null) { where.append(" AND kind = ?"); args.add(kind) }
        val lim = if (limit > 0) " LIMIT $limit" else ""
        return readableDatabase.rawQuery(
            "SELECT $COLS FROM items WHERE $where ORDER BY " +
                "(SELECT last_played FROM userdata u WHERE u.id = items.id) DESC$lim",
            args.toTypedArray()
        ).use { val l = ArrayList<Item>(); while (it.moveToNext()) l.add(row(it)); l }
    }

    /**
     * Re-attaches watch state to files whose id changed (moved folder, other device) by matching
     * file name + size. Safe to call any time; cheap when nothing is orphaned.
     */
    @Synchronized
    fun reconcileUserData() {
        val db = writableDatabase
        val orphans = db.rawQuery(
            "SELECT $UD_COLS FROM userdata WHERE uname != '' AND id NOT IN (SELECT id FROM items)", null
        ).use { val l = ArrayList<UserData>(); while (it.moveToNext()) l.add(udRow(it)); l }
        for (o in orphans) {
            val target = db.rawQuery(
                "SELECT id FROM items WHERE name = ? AND size = ? LIMIT 1", arrayOf(o.name, o.size.toString())
            ).use { if (it.moveToFirst()) it.getString(0) else null } ?: continue
            val existing = userData(target)
            db.delete("userdata", "id = ?", arrayOf(o.id))
            if (existing == null || o.lastPlayed > existing.lastPlayed) putUserData(o.copy(id = target))
        }
    }

    /** Merges exported watch state: newer last-played wins. Returns how many records were applied. */
    @Synchronized
    fun importUserData(list: List<UserData>): Int {
        var n = 0
        for (u in list) {
            val id = when {
                get(u.id) != null -> u.id
                else -> readableDatabase.rawQuery(
                    "SELECT id FROM items WHERE name = ? AND size = ? LIMIT 1", arrayOf(u.name, u.size.toString())
                ).use { if (it.moveToFirst()) it.getString(0) else u.id }
            }
            val cur = userData(id)
            if (cur == null || u.lastPlayed >= cur.lastPlayed) { putUserData(u.copy(id = id)); n++ }
        }
        return n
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

    /** Name-only view of video files for show grouping (skips the heavy stream JSON). */
    fun lightVideos(lib: String?): List<Shows.Light> {
        val where = if (lib == null) "kind = ?" else "kind = ? AND lib = ?"
        val args = if (lib == null) arrayOf(MediaTypes.VIDEO) else arrayOf(MediaTypes.VIDEO, lib)
        return readableDatabase.rawQuery("SELECT id, lib, name, title, modified FROM items WHERE $where", args).use {
            val l = ArrayList<Shows.Light>()
            while (it.moveToNext()) l.add(Shows.Light(it.getString(0), it.getString(1), it.getString(2), it.getString(3), it.getLong(4)))
            l
        }
    }

    fun userStates(): Map<String, UserData> = allUserData().associateBy { it.id }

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
        flags: Set<String> = emptySet(),
    ): Pair<List<Item>, Int> {
        val where = ArrayList<String>()
        val args = ArrayList<String>()
        if (lib != null) { where.add("lib = ?"); args.add(lib) }
        if (kind != null) { where.add("kind = ?"); args.add(kind) }
        if (!search.isNullOrBlank()) { where.add("title LIKE ?"); args.add("%$search%") }
        if ("isplayed" in flags) where.add("id IN (SELECT id FROM userdata WHERE played = 1)")
        if ("isunplayed" in flags) where.add("id NOT IN (SELECT id FROM userdata WHERE played = 1)")
        if ("isfavorite" in flags) where.add("id IN (SELECT id FROM userdata WHERE favorite = 1)")
        if ("isresumable" in flags) where.add("id IN (SELECT id FROM userdata WHERE ticks > 0 AND played = 0)")
        val w = if (where.isEmpty()) "" else " WHERE " + where.joinToString(" AND ")
        val dir = if (desc) " DESC" else " ASC"
        val sort = sortBy.lowercase()
        val order = when {
            sort.contains("random") -> "RANDOM()"
            sort.contains("dateplayed") ->
                "(SELECT last_played FROM userdata u WHERE u.id = items.id)$dir"
            sort.contains("datecreated") || sort.contains("premieredate") ->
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

    // ---- backup / restore ------------------------------------------------------------

    fun dbFile(ctx: Context): File = ctx.getDatabasePath(DB_NAME)

    /** Where the last restore put the index it replaced, so a bad restore can be undone by hand. */
    fun rollbackFile(ctx: Context): File = File(dbFile(ctx).parentFile, "$DB_NAME.rollback")

    /**
     * Writes a self-contained copy of the index to [target]: same tables, same columns, same
     * `user_version`, so the copy opens as this database rather than as a brand-new one.
     * Uses the live connection, so the copy is consistent even while a scan is writing.
     */
    @Synchronized
    fun exportTo(target: File) {
        target.parentFile?.mkdirs()
        target.delete()
        val db = writableDatabase
        try { db.rawQuery("PRAGMA wal_checkpoint(FULL)", null).use { it.moveToFirst() } } catch (e: Exception) { /* not in WAL mode */ }
        db.execSQL("ATTACH DATABASE ? AS bk", arrayOf(target.absolutePath))
        try {
            db.beginTransaction()
            try {
                db.execSQL("CREATE TABLE bk.items ($ITEMS_DDL)")
                db.execSQL("INSERT INTO bk.items SELECT $COLS FROM items")
                db.execSQL("CREATE TABLE bk.userdata ($USERDATA_DDL)")
                db.execSQL("INSERT INTO bk.userdata SELECT $UD_COLS FROM userdata")
                db.execSQL("CREATE INDEX bk.idx_items_lib ON items(lib)")
                db.execSQL("PRAGMA bk.user_version = $SCHEMA_VERSION")
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        } finally {
            try { db.execSQL("DETACH DATABASE bk") } catch (e: Exception) { /* ignore */ }
        }
    }

    /**
     * Null when [f] is a healthy PocketMedia index, otherwise a readable reason. Runs SQLite's own
     * `PRAGMA integrity_check`, then confirms the tables and columns this app queries are there.
     */
    fun integrityProblem(f: File): String? {
        if (!f.isFile || f.length() == 0L) return "the index file in the backup is empty"
        var db: SQLiteDatabase? = null
        try {
            db = SQLiteDatabase.openDatabase(f.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            val result = db.rawQuery("PRAGMA integrity_check", null).use {
                if (it.moveToFirst()) it.getString(0) else null
            }
            if (result != "ok") return "the index failed its integrity check" + if (result.isNullOrBlank()) "" else " ($result)"
            val version = db.rawQuery("PRAGMA user_version", null).use { if (it.moveToFirst()) it.getInt(0) else 0 }
            if (version > SCHEMA_VERSION) return "the backup was made by a newer version of PocketMedia"
            val tables = db.rawQuery(
                "SELECT count(*) FROM sqlite_master WHERE type='table' AND name IN ('items','userdata')", null
            ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
            if (tables < 2) return "the backup is missing the media index tables"
            db.rawQuery("SELECT $COLS FROM items LIMIT 1", null).use { it.moveToFirst() }
            db.rawQuery("SELECT $UD_COLS FROM userdata LIMIT 1", null).use { it.moveToFirst() }
            return null
        } catch (e: Exception) {
            return "the index can't be read: ${e.message ?: e.javaClass.simpleName}"
        } finally {
            try { db?.close() } catch (e: Exception) { /* ignore */ }
        }
    }

    /** Closes the live connection so the file can be replaced on disk. */
    @Synchronized
    fun closeForSwap() = close()

    /** Reopens after a swap and proves the new file answers a real query. Throws if it doesn't. */
    @Synchronized
    fun reopenAfterSwap() {
        readableDatabase.rawQuery("SELECT count(*) FROM items", null).use { it.moveToFirst() }
    }

    companion object {
        const val DB_NAME = "media.db"

        /** Kept in step with the SQLiteOpenHelper version; a backup carries it so a newer index is not restored into an older app. */
        const val SCHEMA_VERSION = 2

        private const val UD_COLS = "id, uname, usize, ticks, play_count, played, favorite, last_played"
        private const val COLS =
            "id, lib, uri, name, title, container, mime, kind, size, duration, width, height, streams, modified"

        private const val USERDATA_DDL =
            "id TEXT PRIMARY KEY, uname TEXT NOT NULL DEFAULT '', usize INTEGER NOT NULL DEFAULT 0, " +
                "ticks INTEGER NOT NULL DEFAULT 0, play_count INTEGER NOT NULL DEFAULT 0, " +
                "played INTEGER NOT NULL DEFAULT 0, favorite INTEGER NOT NULL DEFAULT 0, " +
                "last_played INTEGER NOT NULL DEFAULT 0"

        private const val ITEMS_DDL =
            "id TEXT PRIMARY KEY, lib TEXT NOT NULL, uri TEXT NOT NULL, name TEXT NOT NULL, " +
                "title TEXT NOT NULL, container TEXT NOT NULL, mime TEXT NOT NULL, kind TEXT NOT NULL, " +
                "size INTEGER NOT NULL, duration INTEGER NOT NULL, width INTEGER NOT NULL, " +
                "height INTEGER NOT NULL, streams TEXT NOT NULL, modified INTEGER NOT NULL"
    }
}

package app.pocketmedia

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Export/import of server settings (and optionally watch history) as one JSON file, so a second
 * device can be set up in seconds and clients keep working: the file carries the server id and the
 * login-token secret, so clients that already signed in don't need to reconnect.
 *
 * The password is deliberately not part of this file. It is stored encrypted with a key that never
 * leaves the device (see [Prefs]), and a settings file gets copied around and mailed, so writing it
 * there would undo that. An install that imports a file has no password until one is set in the app,
 * which is the same state as a fresh install; exports from older versions still import fine, their
 * password field is ignored.
 */
object ConfigIo {
    const val FORMAT = "pocketmedia-config"
    const val VERSION = 1
    private val HEX32 = Regex("[0-9a-f]{32}")

    fun export(prefs: Prefs, db: MediaDb, includeWatch: Boolean): String {
        val server = JSONObject()
            .put("serverId", prefs.serverId)
            .put("serverName", prefs.serverName)
            .put("port", prefs.port)
            .put("userName", prefs.userName)
            .put("tokenSecret", prefs.tokenSecret)
            .put("reportedVersion", prefs.reportedVersion)
            .put("autoStart", prefs.autoStart)
            .put("passwordIncluded", false)
        val folders = JSONArray()
        prefs.folders.forEach { folders.put(JSONObject().put("uri", it.uri).put("name", it.name)) }
        val root = JSONObject()
            .put("format", FORMAT)
            .put("version", VERSION)
            .put("exportedAt", System.currentTimeMillis())
            .put("server", server)
            .put("folders", folders)
        if (includeWatch) {
            val watch = JSONArray()
            db.allUserData().forEach {
                watch.put(
                    JSONObject()
                        .put("id", it.id).put("name", it.name).put("size", it.size)
                        .put("ticks", it.ticks).put("playCount", it.playCount)
                        .put("played", it.played).put("favorite", it.favorite)
                        .put("lastPlayed", it.lastPlayed)
                )
            }
            root.put("watched", watch)
        }
        return root.toString(2)
    }

    data class Result(
        val serverApplied: Boolean,
        val foldersAdded: Int,
        val foldersNeedingAccess: List<String>,
        val hasFileFolders: Boolean,
        val watchApplied: Int,
        /** The file was made by an older version and still carried a password; it was not applied. */
        val passwordInFileIgnored: Boolean = false,
    )

    /**
     * Throws IllegalArgumentException with a readable message if the file isn't a PocketMedia export.
     *
     * @param replaceFolders when true the folder list becomes exactly the file's (what a restore means);
     *   otherwise the file's folders are added to the ones already here (what importing settings means).
     */
    fun import(ctx: Context, prefs: Prefs, db: MediaDb, text: String, replaceFolders: Boolean = false): Result {
        val root = parse(text)

        var serverApplied = false
        var passwordIgnored = false
        root.optJSONObject("server")?.let { sv ->
            val sid = sv.optString("serverId", "")
            val secret = sv.optString("tokenSecret", "")
            if (HEX32.matches(sid) && secret.isNotEmpty()) prefs.restoreIdentity(sid, secret)
            if (sv.has("serverName")) prefs.serverName = sv.optString("serverName")
            if (sv.has("userName")) prefs.userName = sv.optString("userName")
            // Older exports carry the password in clear. Ignoring it (rather than importing it) keeps
            // the file from being a way to set a password, and keeps this device's own password intact.
            if (sv.has("password")) passwordIgnored = true
            if (sv.has("reportedVersion")) prefs.reportedVersion = sv.optString("reportedVersion")
            val port = sv.optInt("port", 0)
            if (port in 1024..65535) prefs.port = port
            if (sv.has("autoStart")) prefs.autoStart = sv.optBoolean("autoStart")
            serverApplied = true
        }

        // Folders: plain paths work anywhere (given All files access). SAF folders (USB, SD card, picker)
        // are permission grants tied to one device, so those must be re-added by hand.
        val granted = ctx.contentResolver.persistedUriPermissions.map { it.uri.toString() }.toSet()
        val current = if (replaceFolders) ArrayList<Prefs.Folder>() else prefs.folders.toMutableList()
        var added = 0
        var anyFile = false
        val needAccess = ArrayList<String>()
        val arr = root.optJSONArray("folders") ?: JSONArray()
        for (n in 0 until arr.length()) {
            val o = arr.optJSONObject(n) ?: continue
            val uri = o.optString("uri", "")
            val name = o.optString("name", "Library")
            if (uri.isEmpty()) continue
            if (uri.startsWith("file:")) {
                anyFile = true
            } else if (uri !in granted) {
                needAccess.add(name)
                continue
            }
            if (current.none { it.uri == uri }) { current.add(Prefs.Folder(uri, name)); added++ }
        }
        prefs.folders = current

        var watchApplied = 0
        root.optJSONArray("watched")?.let { w ->
            val list = ArrayList<MediaDb.UserData>()
            for (n in 0 until w.length()) {
                val o = w.optJSONObject(n) ?: continue
                val id = Ids.clean(o.optString("id", ""))
                if (!HEX32.matches(id)) continue
                list.add(
                    MediaDb.UserData(
                        id, o.optString("name", ""), o.optLong("size", 0), o.optLong("ticks", 0),
                        o.optInt("playCount", 0), o.optBoolean("played", false),
                        o.optBoolean("favorite", false), o.optLong("lastPlayed", 0),
                    )
                )
            }
            watchApplied = db.importUserData(list)
        }
        return Result(serverApplied, added, needAccess, anyFile, watchApplied, passwordIgnored)
    }

    /** Validates without applying anything: same errors [import] raises, no side effects. */
    fun parse(text: String): JSONObject {
        val root = try { JSONObject(text) } catch (e: Exception) {
            throw IllegalArgumentException("This isn't a valid settings file")
        }
        require(root.optString("format") == FORMAT) { "This isn't a PocketMedia settings file" }
        require(root.optInt("version", 0) in 1..VERSION) { "This file comes from a newer version of PocketMedia" }
        return root
    }
}

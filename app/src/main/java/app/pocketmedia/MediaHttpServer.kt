package app.pocketmedia

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.text.TextUtils
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import fi.iki.elonen.NanoHTTPD.Response.Status
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * HTTP server speaking a direct-play-only subset of the Jellyfin API,
 * plus a plain info page at "/".
 */
class MediaHttpServer(
    private val ctx: Context,
    private val prefs: Prefs,
    private val db: MediaDb,
) : NanoHTTPD(prefs.port) {

    private val dto = Dto(prefs, db)
    private val tokens: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
    private val thumbLock = Any()

    fun startServer() {
        setAsyncRunner(PoolRunner(24))
        start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
    }

    override fun serve(session: IHTTPSession): Response {
        return try {
            route(session)
        } catch (e: Exception) {
            Log.e(TAG, "request failed: ${session.uri}", e)
            json(Status.INTERNAL_ERROR, JSONObject().put("error", e.message ?: "error"))
        }
    }

    // ---------------------------------------------------------------- routing

    private fun route(s: IHTTPSession): Response {
        val lp = s.uri.lowercase().trimEnd('/').ifEmpty { "/" }
        val segs = lp.trim('/').split('/')
        val body = if (s.method == Method.POST || s.method == Method.PUT) readBody(s) else null
        val q = params(s)

        if (s.method == Method.OPTIONS) return noContent()

        // Public endpoints (no token needed)
        when (lp) {
            "/", "/web", "/index.html" -> return webHome()
            "/health" -> return text("Healthy")
            "/system/ping" -> return json(Status.OK, "\"Jellyfin Server\"")
            "/system/info/public" -> return json(Status.OK, dto.publicInfo(NetUtil.localIp(), prefs.port))
            "/branding/configuration" ->
                return json(Status.OK, JSONObject().put("LoginDisclaimer", "").put("CustomCss", "").put("SplashscreenEnabled", false))
            "/quickconnect/enabled" -> return json(Status.OK, "false")
            "/users/public" -> return json(Status.OK, JSONArray().put(dto.user()))
            "/users/authenticatebyname" ->
                return if (s.method == Method.POST) authenticate(body) else notFound()
        }

        if (!authorized(s, q)) {
            return json(Status.UNAUTHORIZED, JSONObject().put("error", "Unauthorized"))
        }

        return when {
            lp == "/system/info" -> json(Status.OK, dto.publicInfo(NetUtil.localIp(), prefs.port))
            lp == "/users" -> json(Status.OK, JSONArray().put(dto.user()))
            lp == "/users/me" -> json(Status.OK, dto.user())
            lp == "/userviews" -> json(Status.OK, views())
            lp == "/items" -> json(Status.OK, items(q))
            lp == "/items/latest" -> json(Status.OK, latest(q))
            lp == "/items/resume" || lp == "/useritems/resume" ||
                lp == "/shows/nextup" || lp == "/shows/upcoming" -> json(Status.OK, dto.result(emptyList(), 0, 0))
            lp == "/sessions" -> json(Status.OK, JSONArray())
            lp.startsWith("/sessions/") -> noContent()
            lp.startsWith("/displaypreferences") -> json(
                Status.OK,
                JSONObject().put("Id", segs.getOrElse(1) { "usersettings" })
                    .put("SortBy", "SortName").put("SortOrder", "Ascending")
                    .put("RememberIndexing", false).put("RememberSorting", false)
                    .put("CustomPrefs", JSONObject())
            )
            segs[0] == "users" -> users(segs, q, s)
            segs[0] == "items" -> itemRoutes(segs, q, s)
            (segs[0] == "videos" || segs[0] == "audio") && segs.size >= 3 -> {
                val sub = segs[2]
                if (sub.startsWith("stream") || sub.startsWith("original") || sub == "universal") {
                    stream(s, Ids.clean(segs[1]), false)
                } else notFound() // no HLS/transcoding on purpose
            }
            else -> notFound()
        }
    }

    private fun users(segs: List<String>, q: Map<String, String>, s: IHTTPSession): Response {
        if (segs.size == 2) return json(Status.OK, dto.user())
        val rest = segs.drop(2)
        return when {
            rest[0] == "views" -> json(Status.OK, views())
            rest[0] == "items" && rest.size == 1 -> json(Status.OK, items(q))
            rest[0] == "items" && rest.size == 2 && rest[1] == "latest" -> json(Status.OK, latest(q))
            rest[0] == "items" && rest.size == 2 && rest[1] == "resume" -> json(Status.OK, dto.result(emptyList(), 0, 0))
            rest[0] == "items" && rest.size >= 2 -> itemRoutes(listOf("items") + rest.drop(1), q, s)
            rest[0] == "favoriteitems" || rest[0] == "playeditems" || rest[0] == "playingitems" ->
                json(Status.OK, dto.userData(rest.getOrElse(1) { "" }))
            else -> notFound()
        }
    }

    private fun itemRoutes(segs: List<String>, q: Map<String, String>, s: IHTTPSession): Response {
        if (segs.size < 2) return notFound()
        val id = Ids.clean(segs[1])
        if (segs.size == 2) {
            val lib = prefs.folders.firstOrNull { dto.libId(it) == id }
            if (lib != null) return json(Status.OK, dto.library(lib))
            val item = db.get(id) ?: return notFound()
            return json(Status.OK, dto.item(item))
        }
        return when (segs[2]) {
            "playbackinfo" -> {
                val item = db.get(id) ?: return notFound()
                json(Status.OK, dto.playbackInfo(item))
            }
            "images" -> image(id)
            "download", "file" -> stream(s, id, true)
            "localtrailers", "specialfeatures", "intros", "themesongs", "thememedia" -> json(Status.OK, JSONArray())
            "similar", "instantmix" -> json(Status.OK, dto.result(emptyList(), 0, 0))
            else -> notFound()
        }
    }

    // ---------------------------------------------------------------- library queries

    private fun views(): JSONObject {
        val libs = prefs.folders.map { dto.library(it) }
        return dto.result(libs, libs.size, 0)
    }

    private fun items(q: Map<String, String>): JSONObject {
        val start = q["startindex"]?.toIntOrNull() ?: 0
        val limit = q["limit"]?.toIntOrNull() ?: 0

        q["ids"]?.let { raw ->
            val list = db.byIds(raw.split(',').filter { it.isNotBlank() }.map { Ids.clean(it) })
            return dto.result(list.map { dto.item(it) }, list.size, 0)
        }

        val parent = q["parentid"]?.let { Ids.clean(it) }
        val types = (q["includeitemtypes"] ?: "").lowercase()
        val media = (q["mediatypes"] ?: "").lowercase()
        val filters = (q["filters"] ?: "").lowercase()
        val empty = dto.result(emptyList(), 0, start)

        if (q["isfavorite"] == "true" || filters.contains("isfavorite") || filters.contains("isresumable")) return empty
        if (parent == dto.rootId()) return views()
        if (types.contains("collectionfolder") || types == "folder") return views()
        if (parent == null && q["recursive"] != "true" && types.isEmpty() && media.isEmpty()) return views()

        var kind: String? = null
        if (types.isNotEmpty() || media.isNotEmpty()) {
            val wantsAudio = types.contains("audio") || media == "audio"
            val wantsVideo = types.contains("movie") || types.contains("video") || media == "video"
            kind = when {
                wantsAudio && !wantsVideo -> MediaTypes.AUDIO
                wantsVideo && !wantsAudio -> MediaTypes.VIDEO
                wantsAudio && wantsVideo -> null
                else -> return empty // e.g. series/season/musicalbum: not supported
            }
        }

        if (parent != null && prefs.folders.none { dto.libId(it) == parent }) return empty

        val sortBy = q["sortby"] ?: ""
        val desc = (q["sortorder"] ?: "").lowercase().startsWith("desc")
        val (list, total) = db.query(parent, kind, q["searchterm"], sortBy, desc, start, limit)
        return dto.result(list.map { dto.item(it) }, total, start)
    }

    private fun latest(q: Map<String, String>): JSONArray {
        val parent = q["parentid"]?.let { Ids.clean(it) }
        val limit = q["limit"]?.toIntOrNull() ?: 16
        val lib = if (parent != null && prefs.folders.any { dto.libId(it) == parent }) parent else null
        val (list, _) = db.query(lib, null, null, "datecreated", true, 0, limit)
        val arr = JSONArray()
        list.forEach { arr.put(dto.item(it)) }
        return arr
    }

    // ---------------------------------------------------------------- auth

    private fun authenticate(body: String?): Response {
        val b = try { JSONObject(body ?: "{}") } catch (e: Exception) { JSONObject() }
        val name = b.optString("Username", "")
        val pw = b.optString("Pw", b.optString("Password", ""))
        val nameOk = name.equals(prefs.userName, ignoreCase = true)
        val pwOk = prefs.password.isEmpty() || pw == prefs.password
        if (!nameOk || !pwOk) {
            return json(Status.UNAUTHORIZED, JSONObject().put("error", "Invalid username or password"))
        }
        val token = UUID.randomUUID().toString().replace("-", "")
        tokens.add(token)
        return json(
            Status.OK,
            JSONObject()
                .put("User", dto.user())
                .put("AccessToken", token)
                .put("ServerId", prefs.serverId)
                .put("SessionInfo", JSONObject().put("UserId", dto.userId()).put("ServerId", prefs.serverId))
        )
    }

    private fun authorized(s: IHTTPSession, q: Map<String, String>): Boolean {
        if (prefs.password.isEmpty()) return true
        val h = s.headers
        var token = h["x-emby-token"] ?: h["x-mediabrowser-token"] ?: q["api_key"] ?: q["apikey"]
        if (token == null) {
            val auth = h["x-emby-authorization"] ?: h["authorization"]
            if (auth != null) {
                token = Regex("Token=\"([^\"]*)\"", RegexOption.IGNORE_CASE).find(auth)?.groupValues?.get(1)
            }
        }
        return token != null && tokens.contains(token)
    }

    // ---------------------------------------------------------------- streaming

    private fun stream(s: IHTTPSession, id: String, asDownload: Boolean): Response {
        val item = db.get(id) ?: return notFound()
        val pfd = try {
            ctx.contentResolver.openFileDescriptor(Uri.parse(item.uri), "r")
        } catch (e: Exception) {
            null
        } ?: return json(Status.NOT_FOUND, JSONObject().put("error", "Storage unavailable"))

        val size = if (pfd.statSize >= 0) pfd.statSize else item.size
        val range = RangeParser.parse(s.headers["range"], size)

        if (range is RangeParser.Result.Unsatisfiable) {
            try { pfd.close() } catch (e: IOException) { /* ignore */ }
            return NanoHTTPD.newFixedLengthResponse(Status.RANGE_NOT_SATISFIABLE, "text/plain", "").also {
                it.addHeader("Content-Range", "bytes */$size")
            }
        }

        val start = (range as? RangeParser.Result.Ok)?.start ?: 0L
        val length = (range as? RangeParser.Result.Ok)?.length ?: size
        val fis = FileInputStream(pfd.fileDescriptor)
        try {
            fis.channel.position(start)
        } catch (e: IOException) {
            var left = start
            while (left > 0) {
                val n = fis.skip(left)
                if (n <= 0) break
                left -= n
            }
        }
        val body = LimitedStream(fis, length) { try { pfd.close() } catch (e: IOException) { /* ignore */ } }
        val status = if (range is RangeParser.Result.Ok) Status.PARTIAL_CONTENT else Status.OK
        val resp = NanoHTTPD.newFixedLengthResponse(status, item.mime, body, length)
        resp.addHeader("Accept-Ranges", "bytes")
        if (range is RangeParser.Result.Ok) {
            resp.addHeader("Content-Range", "bytes ${range.start}-${range.end}/$size")
        }
        if (asDownload) {
            resp.addHeader("Content-Disposition", "attachment; filename=\"" + item.name.replace("\"", "") + "\"")
        }
        return resp
    }

    private fun image(id: String): Response {
        val f = thumbnail(id) ?: return notFound()
        val resp = NanoHTTPD.newFixedLengthResponse(Status.OK, "image/jpeg", FileInputStream(f), f.length())
        resp.addHeader("Cache-Control", "max-age=86400")
        return resp
    }

    /** One thumbnail at a time keeps memory use sane on 1 GB devices. Failures are cached. */
    private fun thumbnail(id: String): File? {
        val dir = File(ctx.cacheDir, "thumbs").apply { mkdirs() }
        val out = File(dir, "$id.jpg")
        val none = File(dir, "$id.none")
        if (out.exists()) return out
        if (none.exists()) return null
        synchronized(thumbLock) {
            if (out.exists()) return out
            val item = db.get(id) ?: return null
            val r = MediaMetadataRetriever()
            var bmp: Bitmap? = null
            try {
                r.setDataSource(ctx, Uri.parse(item.uri))
                bmp = if (item.kind == MediaTypes.VIDEO) {
                    r.getFrameAtTime(item.durationMs * 100, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                } else {
                    r.embeddedPicture?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                }
            } catch (e: Exception) {
                Log.w(TAG, "thumbnail failed for ${item.name}: ${e.message}")
            } finally {
                try { r.release() } catch (e: Exception) { /* ignore */ }
            }
            val src = bmp
            if (src == null) {
                try { none.createNewFile() } catch (e: IOException) { /* ignore */ }
                return null
            }
            val scaled = if (src.width > 480) {
                Bitmap.createScaledBitmap(src, 480, maxOf(1, src.height * 480 / src.width), true)
            } else src
            try {
                FileOutputStream(out).use { scaled.compress(Bitmap.CompressFormat.JPEG, 80, it) }
            } finally {
                if (scaled !== src) scaled.recycle()
                src.recycle()
            }
            return out
        }
    }

    // ---------------------------------------------------------------- web page

    private fun webHome(): Response {
        val ip = NetUtil.localIp()
        val sb = StringBuilder()
        sb.append("<!doctype html><html><head><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'>")
        sb.append("<title>").append(TextUtils.htmlEncode(prefs.serverName)).append("</title>")
        sb.append("<style>body{font-family:sans-serif;max-width:640px;margin:2em auto;padding:0 1em}code{background:#eee;padding:2px 5px}</style></head><body>")
        sb.append("<h1>").append(TextUtils.htmlEncode(prefs.serverName)).append("</h1>")
        sb.append("<p>PocketMedia is running. Open a Jellyfin client and add this server:</p>")
        sb.append("<p><code>http://").append(ip ?: "this-device").append(':').append(prefs.port).append("</code></p>")
        sb.append("<h2>Libraries</h2><ul>")
        for (f in prefs.folders) {
            sb.append("<li>").append(TextUtils.htmlEncode(f.name)).append(" &mdash; ")
                .append(db.count(dto.libId(f))).append(" items</li>")
        }
        sb.append("</ul></body></html>")
        return NanoHTTPD.newFixedLengthResponse(Status.OK, "text/html; charset=utf-8", sb.toString())
    }

    // ---------------------------------------------------------------- helpers

    private fun readBody(s: IHTTPSession): String? {
        val files = HashMap<String, String>()
        return try {
            s.parseBody(files)
            files["postData"]
        } catch (e: Exception) {
            null
        }
    }

    private fun params(s: IHTTPSession): Map<String, String> {
        val m = HashMap<String, String>()
        for ((k, v) in s.parameters) if (v.isNotEmpty()) m[k.lowercase()] = v[0]
        return m
    }

    private fun json(status: Status, o: Any): Response =
        NanoHTTPD.newFixedLengthResponse(status, JSON, o.toString())

    private fun text(t: String): Response = NanoHTTPD.newFixedLengthResponse(Status.OK, "text/plain; charset=utf-8", t)

    private fun noContent(): Response = NanoHTTPD.newFixedLengthResponse(Status.NO_CONTENT, "text/plain", "")

    private fun notFound(): Response = json(Status.NOT_FOUND, JSONObject().put("error", "Not found"))

    /** Caps the stream at [remaining] bytes and releases the file descriptor on close. */
    private class LimitedStream(
        private val inner: InputStream,
        private var remaining: Long,
        private val onClose: () -> Unit,
    ) : InputStream() {
        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = inner.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val n = inner.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n > 0) remaining -= n
            return n
        }

        override fun available(): Int = minOf(inner.available().toLong(), remaining).toInt()

        override fun close() {
            try { inner.close() } catch (e: IOException) { /* ignore */ }
            onClose()
        }
    }

    /** Bounded thread pool instead of NanoHTTPD's default unbounded thread-per-connection. */
    private class PoolRunner(threads: Int) : NanoHTTPD.AsyncRunner {
        private val pool = ThreadPoolExecutor(
            threads, threads, 30, TimeUnit.SECONDS, LinkedBlockingQueue()
        ).apply { allowCoreThreadTimeOut(true) }
        private val running: MutableSet<NanoHTTPD.ClientHandler> =
            Collections.synchronizedSet(HashSet())

        override fun closeAll() {
            val copy = synchronized(running) { ArrayList(running) }
            copy.forEach { it.close() }
            pool.shutdownNow()
        }

        override fun closed(clientHandler: NanoHTTPD.ClientHandler) {
            running.remove(clientHandler)
        }

        override fun exec(clientHandler: NanoHTTPD.ClientHandler) {
            running.add(clientHandler)
            pool.execute(clientHandler)
        }
    }

    companion object {
        private const val TAG = "MediaHttpServer"
        private const val JSON = "application/json; charset=utf-8"
    }
}

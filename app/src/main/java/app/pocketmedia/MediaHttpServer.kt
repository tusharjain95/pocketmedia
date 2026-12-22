package app.pocketmedia

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import fi.iki.elonen.NanoHTTPD
import fi.iki.elonen.NanoHTTPD.IHTTPSession
import fi.iki.elonen.NanoHTTPD.Method
import fi.iki.elonen.NanoHTTPD.Response
import fi.iki.elonen.NanoHTTPD.Response.Status
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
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
    private val thumbLock = Any()

    fun startServer() {
        setAsyncRunner(PoolRunner(24))
        setServerSocketFactory(NanoHTTPD.ServerSocketFactory { NoDnsServerSocket() })
        start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
    }

    private val reqLog = java.util.concurrent.ConcurrentLinkedDeque<String>()

    private fun note(line: String) {
        reqLog.addLast(line)
        while (reqLog.size > 300) reqLog.pollFirst()
        DiagLog.add(line.replace(Regex("^\\d\\d:\\d\\d:\\d\\d "), ""))
    }

    override fun serve(session: IHTTPSession): Response {
        val t0 = System.currentTimeMillis()
        val resp = try {
            route(session)
        } catch (e: Exception) {
            Log.e(TAG, "request failed: ${session.uri}", e)
            DiagLog.error("request ${session.method} ${session.uri}", e)
            note("EXCEPTION on ${session.uri}: $e")
            json(Status.INTERNAL_ERROR, JSONObject().put("error", e.message ?: "error"))
        }
        addCors(session, resp)
        if (!session.uri.startsWith("/debug")) {
            val qs = session.queryParameterString
                ?.replace(Regex("(?i)(api_key|apikey)=[^&]*"), "\$1=***")
                ?.let { "?$it" } ?: ""
            val ua = (session.headers["user-agent"] ?: "").take(40)
            val time = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
            note("$time ${session.method} ${session.uri}$qs -> ${resp.status.requestStatus} " +
                "${System.currentTimeMillis() - t0}ms ua=$ua" +
                (if (session.uri.startsWith("/Videos", true) || session.uri.startsWith("/Audio", true))
                    " range=${session.headers["range"]} type=${resp.mimeType} len=${resp.getHeader("Content-Length")} cr=${resp.getHeader("Content-Range")}"
                else ""))
        }
        return resp
    }

    /** CORS so web clients (jellyfin-web on TVs and browsers) on another origin can talk to us. */
    private fun addCors(session: IHTTPSession, resp: Response) {
        resp.addHeader("Access-Control-Allow-Origin", "*")
        resp.addHeader("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, HEAD, OPTIONS")
        val asked = session.headers["access-control-request-headers"]
        resp.addHeader(
            "Access-Control-Allow-Headers",
            asked ?: "Authorization, Content-Type, Range, Accept, X-Emby-Authorization, X-Emby-Token, X-MediaBrowser-Token, X-Application"
        )
        resp.addHeader("Access-Control-Expose-Headers", "Content-Range, Accept-Ranges, Content-Length, Content-Type")
        resp.addHeader("Access-Control-Allow-Private-Network", "true")
        resp.addHeader("Access-Control-Max-Age", "86400")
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
            "/", "/web", "/web/", "/index.html" ->
                return if (hasJellyfinWeb) redirect("/web/index.html") else webHome()
            "/simple" -> return webHome()
            "/debug/clientlog" -> {
                note("CLIENT " + (q["m"] ?: "").take(600))
                return noContent()
            }
            "/health" -> return text("Healthy")
            "/favicon.ico" -> return notFound()
            "/debug/log" -> return text(reqLog.joinToString("\n").ifEmpty { "(no requests yet)" })
            "/system/ping" -> return json(Status.OK, "\"Jellyfin Server\"")
            "/system/info/public" -> return json(Status.OK, dto.publicInfo(NetUtil.localIp(), prefs.port))
            "/branding/css", "/branding/css.css" -> return NanoHTTPD.newFixedLengthResponse(Status.OK, "text/css", "")
            "/branding/configuration" ->
                return json(Status.OK, JSONObject().put("LoginDisclaimer", "").put("CustomCss", "").put("SplashscreenEnabled", false))
            "/quickconnect/enabled" -> return json(Status.OK, "false")
            "/users/public" -> return json(Status.OK, JSONArray().put(dto.user()))
            "/users/authenticatebyname" ->
                return if (s.method == Method.POST) authenticate(body) else notFound()
        }

        if (hasJellyfinWeb && s.uri.startsWith("/web/") && (s.method == Method.GET || s.method == Method.HEAD)) {
            webAsset(s.uri.removePrefix("/web/").substringBefore('?'))?.let { return it }
        }

        // Like real Jellyfin, image and media-stream URLs are served without a token: players
        // (ExoPlayer, Coil) fetch them without auth headers. Item ids are unguessable hashes.
        val rest0 = lp.trim('/').split('/')
        val openMedia = s.method == Method.GET || s.method == Method.HEAD
        val isImage = rest0.size >= 3 && rest0[0] == "items" && rest0[2] == "images"
        val isStream = rest0.size >= 3 && (rest0[0] == "videos" || rest0[0] == "audio") &&
            rest0[2] in listOf("stream", "original", "universal", "master.m3u8")
        if (!(openMedia && (isImage || isStream)) && !authorized(s, q)) {
            val rawAuth = s.headers["authorization"] ?: s.headers["x-emby-authorization"] ?: ""
            val auth = Regex("(?i)Token=\"([^\"]*)\"").replace(rawAuth) { m -> "Token=<len ${m.groupValues[1].length}>" }
            note("401 ${s.uri}: authHeader=[${auth.take(160)}] embyToken=${s.headers.containsKey("x-emby-token")} " +
                "apiKey=${q.containsKey("api_key")} (a valid token is ${expectedToken().length} chars)")
            return json(Status.UNAUTHORIZED, JSONObject().put("error", "Unauthorized"))
        }

        return when {
            lp == "/system/endpoint" -> json(Status.OK, JSONObject().put("IsLocal", true).put("IsInNetwork", true))
            lp == "/playback/bitratetest" -> {
                val size = (q["size"]?.toLongOrNull() ?: 500_000L).coerceIn(1L, 10_000_000L).toInt()
                NanoHTTPD.newFixedLengthResponse(
                    Status.OK, "application/octet-stream", ByteArrayInputStream(ByteArray(size)), size.toLong()
                )
            }
            lp == "/system/info" -> json(Status.OK, dto.publicInfo(NetUtil.localIp(), prefs.port))
            lp == "/users" -> json(Status.OK, JSONArray().put(dto.user()))
            lp == "/users/me" -> json(Status.OK, dto.user())
            lp == "/userviews" -> json(Status.OK, views())
            lp == "/items" -> json(Status.OK, items(q))
            lp == "/items/latest" -> json(Status.OK, latest(q))
            lp == "/items/resume" || lp == "/useritems/resume" -> json(Status.OK, resume(q))
            lp == "/shows/nextup" -> json(Status.OK, nextUp(q))
            lp == "/shows/upcoming" -> json(Status.OK, dto.result(emptyList(), 0, 0))
            segs[0] == "shows" && segs.size >= 3 -> showsRoute(segs, q)
            lp == "/sessions" -> json(Status.OK, JSONArray())
            lp.startsWith("/sessions/") -> { sessionReport(lp, body); noContent() }
            segs[0] == "playingitems" -> { playingItems(segs, q, s.method); noContent() }
            segs[0] == "userplayeditems" || segs[0] == "userfavoriteitems" ->
                markItem(segs[0], Ids.clean(segs.getOrElse(1) { "" }), s.method)
            lp.startsWith("/displaypreferences") -> json(
                Status.OK,
                JSONObject().put("Id", segs.getOrElse(1) { "usersettings" })
                    .put("SortBy", "SortName").put("SortOrder", "Ascending")
                    .put("RememberIndexing", false).put("RememberSorting", false)
                    .put("CustomPrefs", JSONObject())
            )
            lp == "/library/virtualfolders" -> json(Status.OK, JSONArray())
            segs[0] == "mediasegments" || segs[0] in EMPTY_LISTS -> json(Status.OK, dto.result(emptyList(), 0, 0))
            segs[0] == "users" -> users(segs, q, s, body)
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

    private fun users(segs: List<String>, q: Map<String, String>, s: IHTTPSession, body: String?): Response {
        if (segs.size == 2) return json(Status.OK, dto.user())
        val rest = segs.drop(2)
        return when {
            rest[0] == "views" -> json(Status.OK, views())
            rest[0] == "items" && rest.size == 1 -> json(Status.OK, items(q))
            rest[0] == "items" && rest.size == 2 && rest[1] == "latest" -> json(Status.OK, latest(q))
            rest[0] == "items" && rest.size == 2 && rest[1] == "resume" -> json(Status.OK, resume(q))
            rest[0] == "items" && rest.size >= 2 -> itemRoutes(listOf("items") + rest.drop(1), q, s)
            rest[0] == "favoriteitems" || rest[0] == "playeditems" ->
                markItem(rest[0], Ids.clean(rest.getOrElse(1) { "" }), s.method)
            rest[0] == "playingitems" -> { playingItems(segs, q, s.method); noContent() }
            else -> notFound()
        }
    }

    private fun itemRoutes(segs: List<String>, q: Map<String, String>, s: IHTTPSession): Response {
        if (segs.size < 2) return notFound()
        when (segs[1]) {
            "suggestions" -> return json(Status.OK, dto.result(emptyList(), 0, 0))
            "filters", "filters2" -> return json(
                Status.OK,
                JSONObject().put("Genres", JSONArray()).put("Tags", JSONArray()).put("OfficialRatings", JSONArray()).put("Years", JSONArray())
            )
        }
        val id = Ids.clean(segs[1])
        if (segs.size == 2) {
            val lib = prefs.folders.firstOrNull { dto.libId(it) == id }
            if (lib != null) return json(Status.OK, dto.library(lib))
            val item = db.get(id) ?: return showJson(showsIndex(), id)?.let { json(Status.OK, it) } ?: notFound()
            return json(Status.OK, dto.item(item))
        }
        return when (segs[2]) {
            "playbackinfo" -> {
                val item = db.get(id) ?: return notFound()
                json(Status.OK, dto.playbackInfo(item))
            }
            "images" -> image(id)
            "download", "file" -> stream(s, id, true)
            "localtrailers", "specialfeatures" -> json(Status.OK, JSONArray())
            "intros", "additionalparts" -> json(Status.OK, dto.result(emptyList(), 0, 0))
            "themesongs", "themevideos" ->
                json(Status.OK, dto.result(emptyList(), 0, 0).put("OwnerId", id))
            "thememedia" -> {
                fun empty() = dto.result(emptyList(), 0, 0).put("OwnerId", id)
                json(Status.OK, JSONObject()
                    .put("ThemeVideosResult", empty())
                    .put("ThemeSongsResult", empty())
                    .put("SoundtrackSongsResult", empty()))
            }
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
            val wanted = raw.split(',').filter { it.isNotBlank() }.map { Ids.clean(it) }
            val ix by lazy { showsIndex() }
            val out = wanted.mapNotNull { id -> db.get(id)?.let { dto.item(it) } ?: showJson(ix, id) }
            return dto.result(out, out.size, 0)
        }

        val parent = q["parentid"]?.let { Ids.clean(it) }
        val types = (q["includeitemtypes"] ?: "").lowercase()
        val media = (q["mediatypes"] ?: "").lowercase()
        val filters = (q["filters"] ?: "").lowercase()
        val empty = dto.result(emptyList(), 0, start)

        val flags = HashSet<String>()
        filters.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { flags.add(it) }
        if (q["isfavorite"] == "true") flags.add("isfavorite")
        if (q["isplayed"] == "true") flags.add("isplayed") else if (q["isplayed"] == "false") flags.add("isunplayed")
        if (parent == dto.rootId()) return views()
        if (types.contains("collectionfolder") || types == "folder") return views()
        if (parent == null && q["recursive"] != "true" && types.isEmpty() && media.isEmpty()) return views()

        // We have no backdrops or parental ratings. Real Jellyfin returns nothing for such filters, and
        // the Android TV screensaver (Backdrop + hasParentalRating) otherwise re-queries in a tight loop.
        if (q["hasparentalrating"] == "true" || (q["imagetypes"] ?: "").lowercase().let { it.contains("backdrop") && !it.contains("primary") }) {
            return empty
        }

        val isLib = parent == null || prefs.folders.any { dto.libId(it) == parent }
        val ix by lazy { showsIndex() }

        // Browsing inside a show (-> seasons) or a season (-> episodes).
        if (!isLib) {
            ix.show(parent!!)?.let { sh ->
                return if (types.contains("episode")) pageOf(sh.entries.map { episodeJson(it) }, start, limit)
                else pageOf(sh.seasons.keys.map { dto.season(sh, it, ix) }, start, limit)
            }
            ix.season(parent)?.let { (sh, n) ->
                return pageOf((sh.seasons[n] ?: emptyList()).map { episodeJson(it) }, start, limit)
            }
            return empty
        }

        val tset = types.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
        val explicit = tset.isNotEmpty() || media.isNotEmpty()
        val recursive = q["recursive"] == "true"
        val wantVideoFiles = media == "video" || "video" in tset
        val wantSeries = if (explicit) "series" in tset else !recursive
        val wantEpisode = if (explicit) "episode" in tset || wantVideoFiles else recursive
        val wantMovie = if (explicit) "movie" in tset || wantVideoFiles else true
        val wantAudio = if (explicit) "audio" in tset || media == "audio" else true
        if (!wantSeries && !wantEpisode && !wantMovie && !wantAudio) return empty // season/album/...: not supported

        val sortBy = (q["sortby"] ?: "").lowercase()
        val desc = (q["sortorder"] ?: "").lowercase().startsWith("desc")

        // Pure movie/audio listings and recursive "everything" keep the fast SQL path.
        if (!wantSeries && wantEpisode == wantMovie) {
            val kind = if (wantAudio && !(wantEpisode || wantMovie)) MediaTypes.AUDIO
                else if (!wantAudio) MediaTypes.VIDEO else null
            val (list, total) = db.query(parent, kind, q["searchterm"], q["sortby"] ?: "", desc, start, limit, flags)
            return dto.result(list.map { dto.item(it) }, total, start)
        }

        class Cand(val id: String, val sort: String, val modified: Long, val played: Long, val series: Shows.Show?)
        val cands = ArrayList<Cand>()
        val term = q["searchterm"]?.lowercase()?.takeIf { it.isNotBlank() }
        fun ok(name: String) = term == null || name.lowercase().contains(term)
        fun lp(id: String) = ix.ud[id]?.lastPlayed ?: 0L
        fun passes(id: String): Boolean {
            val u = ix.ud[id]
            if ("isplayed" in flags && u?.played != true) return false
            if ("isunplayed" in flags && u?.played == true) return false
            if ("isfavorite" in flags && u?.favorite != true) return false
            if ("isresumable" in flags && !(u != null && u.ticks > 0 && !u.played)) return false
            return true
        }
        if (wantSeries) ix.shows.filter { parent == null || it.lib == parent }.forEach { sh ->
            val unplayed = ix.unplayed(sh.entries)
            val okFlags = ("isplayed" !in flags || unplayed == 0) && ("isunplayed" !in flags || unplayed > 0) &&
                "isfavorite" !in flags && "isresumable" !in flags
            if (okFlags && ok(sh.name)) {
                cands.add(Cand(sh.id, sh.name.lowercase(), sh.entries.maxOf { it.item.modified },
                    sh.entries.maxOf { lp(it.item.id) }, sh))
            }
        }
        if (wantEpisode) ix.shows.filter { parent == null || it.lib == parent }.forEach { sh ->
            sh.entries.forEach { e ->
                if (passes(e.item.id) && ok(e.item.title + " " + sh.name))
                    cands.add(Cand(e.item.id, "${sh.name.lowercase()} %02d %04d".format(e.ep.season, e.ep.episode),
                        e.item.modified, lp(e.item.id), null))
            }
        }
        if (wantMovie) ix.loose.filter { parent == null || it.lib == parent }.forEach { l ->
            if (passes(l.id) && ok(l.title)) cands.add(Cand(l.id, l.title.lowercase(), l.modified, lp(l.id), null))
        }
        if (wantAudio) {
            val (au, _) = db.query(parent, MediaTypes.AUDIO, q["searchterm"], "", false, 0, 0, flags)
            au.forEach { cands.add(Cand(it.id, it.title.lowercase(), it.modified, lp(it.id), null)) }
        }
        val cmp: Comparator<Cand> = when {
            sortBy.contains("random") -> Comparator { _, _ -> 0 }
            sortBy.contains("dateplayed") -> compareBy { it.played }
            sortBy.contains("datecreated") || sortBy.contains("premieredate") -> compareBy { it.modified }
            else -> compareBy { it.sort }
        }
        if (sortBy.contains("random")) cands.shuffle() else cands.sortWith(if (desc) cmp.reversed() else cmp)
        val page = cands.drop(start).let { if (limit > 0) it.take(limit) else it }
        val out = page.mapNotNull { c -> c.series?.let { dto.series(it, ix) } ?: db.get(c.id)?.let { dto.item(it) } }
        return dto.result(out, cands.size, start)
    }

    private fun pageOf(all: List<JSONObject>, start: Int, limit: Int): JSONObject {
        val page = all.drop(start).let { if (limit > 0) it.take(limit) else it }
        return dto.result(page, all.size, start)
    }

    private fun showsIndex(): Shows.Index = Shows.build(db.lightVideos(null), db.userStates())

    private fun episodeJson(e: Shows.Entry): JSONObject = dto.item(db.get(e.item.id)!!)

    /** Series or season by id, or null. */
    private fun showJson(ix: Shows.Index, id: String): JSONObject? =
        ix.show(id)?.let { dto.series(it, ix) } ?: ix.season(id)?.let { (s, n) -> dto.season(s, n, ix) }

    /** /Shows/{id}/Seasons and /Shows/{id}/Episodes */
    private fun showsRoute(segs: List<String>, q: Map<String, String>): Response {
        val ix = showsIndex()
        val sh = ix.show(Ids.clean(segs[1])) ?: return json(Status.OK, dto.result(emptyList(), 0, 0))
        val start = q["startindex"]?.toIntOrNull() ?: 0
        val limit = q["limit"]?.toIntOrNull() ?: 0
        return when (segs[2]) {
            "seasons" -> json(Status.OK, pageOf(sh.seasons.keys.map { dto.season(sh, it, ix) }, start, limit))
            "episodes" -> {
                val seasonId = q["seasonid"]?.let { Ids.clean(it) }
                val seasonNo = q["season"]?.toIntOrNull()
                var es = sh.entries.filter {
                    (seasonId == null || sh.seasonId(it.ep.season) == seasonId) &&
                        (seasonNo == null || it.ep.season == seasonNo)
                }
                q["startitemid"]?.let { Ids.clean(it) }?.let { sid ->
                    val i = es.indexOfFirst { it.item.id == sid }
                    if (i > 0) es = es.drop(i)
                }
                json(Status.OK, pageOf(es.map { episodeJson(it) }, start, limit))
            }
            else -> notFound()
        }
    }

    /** "Next up": the first unwatched episode after the most recently watched one, per show. */
    private fun nextUp(q: Map<String, String>): JSONObject {
        val ix = showsIndex()
        val sid = q["seriesid"]?.let { Ids.clean(it) }
        val parent = q["parentid"]?.let { Ids.clean(it) }
        val skipResumable = q["enableresumable"] == "false"
        val limit = q["limit"]?.toIntOrNull() ?: 24
        val found = ArrayList<Pair<Long, Shows.Entry>>()
        for (sh in ix.shows) {
            if (sid != null && sh.id != sid) continue
            if (parent != null && sid == null && sh.lib != parent && sh.id != parent) continue
            val es = sh.entries
            // Home screen: continue after the last episode finished. For one show (the player asking what
            // comes after the episode on screen) go by the most recently touched episode, because the
            // current one is not marked played until playback stops.
            val last = if (sid == null) es.indexOfLast { ix.played(it) }
            else es.indices.filter { (ix.ud[es[it].item.id]?.lastPlayed ?: 0L) > 0 }
                .maxByOrNull { ix.ud[es[it].item.id]!!.lastPlayed } ?: -1
            if (last < 0 && sid == null) continue // home-screen "next up" only covers shows already started
            val next = es.drop(last + 1).firstOrNull { !ix.played(it) } ?: continue
            if (skipResumable && (ix.ud[next.item.id]?.ticks ?: 0L) > 0) continue
            found.add((if (last >= 0) ix.ud[es[last].item.id]?.lastPlayed ?: 0L else 0L) to next)
        }
        val out = found.sortedByDescending { it.first }.take(limit).map { episodeJson(it.second) }
        return dto.result(out, out.size, 0)
    }

    /** "Continue watching": items with a saved position that aren't finished. */
    private fun resume(q: Map<String, String>): JSONObject {
        val parent = q["parentid"]?.let { Ids.clean(it) }
        val lib = if (parent != null && prefs.folders.any { dto.libId(it) == parent }) parent else null
        val media = (q["mediatypes"] ?: "").lowercase()
        val types = (q["includeitemtypes"] ?: "").lowercase()
        val wantsAudio = media.contains("audio") || types.contains("audio")
        val wantsVideo = media.contains("video") || types.contains("movie")
        if ((media.isNotEmpty() || types.isNotEmpty()) && !wantsAudio && !wantsVideo) {
            return dto.result(emptyList(), 0, 0)
        }
        val kind = when {
            wantsAudio && !wantsVideo -> MediaTypes.AUDIO
            wantsVideo && !wantsAudio -> MediaTypes.VIDEO
            else -> null
        }
        val list = db.resume(lib, kind, q["limit"]?.toIntOrNull() ?: 12)
        return dto.result(list.map { dto.item(it) }, list.size, 0)
    }

    /** Playback reports from Sessions/Playing, /Progress and /Stopped: this is where resume positions come from. */
    private fun sessionReport(lp: String, body: String?) {
        if (!lp.startsWith("/sessions/playing")) return
        val kind = lp.removePrefix("/sessions/playing").trim('/')
        if (kind != "" && kind != "progress" && kind != "stopped") return
        val b = try { JSONObject(body ?: return) } catch (e: Exception) { return }
        val id = Ids.clean(b.optString("ItemId", ""))
        if (id.isEmpty()) return
        db.savePlayback(id, b.optLong("PositionTicks", 0L), kind == "stopped")
    }

    /** Older reporting API: /PlayingItems/{id}[/Progress]; DELETE means stopped. */
    private fun playingItems(segs: List<String>, q: Map<String, String>, method: Method) {
        val i = segs.indexOf("playingitems")
        val id = Ids.clean(segs.getOrNull(i + 1) ?: return)
        db.savePlayback(id, q["positionticks"]?.toLongOrNull() ?: 0L, method == Method.DELETE)
    }

    /** Mark played/unplayed and favorite/unfavorite (POST sets, DELETE clears). */
    private fun markItem(kind: String, id: String, method: Method): Response {
        val item = db.get(id) ?: return notFound()
        val on = method != Method.DELETE
        if (kind.contains("favorite")) db.setFavorite(id, on) else db.setPlayed(id, on)
        return json(Status.OK, dto.userData(id, item.durationMs * 10_000L))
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
        // Defensive: the pre-flight check keeps the server from starting in this state, so this is only
        // reachable if something started it anyway. Never fall through to open access.
        if (prefs.passwordLocked) {
            note("login refused: the stored password cannot be unlocked on this device")
            return json(
                Status.UNAUTHORIZED,
                JSONObject().put("error", "The server password can't be unlocked on this device; set it again in the PocketMedia app")
            )
        }
        val b = try { JSONObject(body ?: "{}") } catch (e: Exception) { JSONObject() }
        val name = b.optString("Username", "")
        val pw = b.optString("Pw", b.optString("Password", ""))
        val nameOk = name.equals(prefs.userName, ignoreCase = true)
        val pwOk = prefs.password.isEmpty() || pw == prefs.password
        if (!nameOk || !pwOk) {
            note("login rejected: username='$name' (userOk=$nameOk, passwordOk=$pwOk)")
            return json(Status.UNAUTHORIZED, JSONObject().put("error", "Invalid username or password"))
        }
        val token = expectedToken()
        return json(
            Status.OK,
            JSONObject()
                .put("User", dto.user())
                .put("AccessToken", token)
                .put("ServerId", prefs.serverId)
        )
    }

    private fun authorized(s: IHTTPSession, q: Map<String, String>): Boolean {
        if (prefs.passwordLocked) return false
        if (prefs.password.isEmpty()) return true
        val h = s.headers
        var token = h["x-emby-token"] ?: h["x-mediabrowser-token"] ?: q["api_key"] ?: q["apikey"]
        if (token == null) {
            val auth = h["x-emby-authorization"] ?: h["authorization"]
            if (auth != null) {
                token = Regex("Token=\"([^\"]*)\"", RegexOption.IGNORE_CASE).find(auth)?.groupValues?.get(1)
            }
        }
        return token != null &&
            java.security.MessageDigest.isEqual(token.toByteArray(), expectedToken().toByteArray())
    }

    /**
     * Stateless login token: HMAC of the credentials with a per-install secret. It survives server
     * restarts and app updates, and changing the username or password invalidates it.
     */
    private fun expectedToken(): String {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(prefs.tokenSecret.toByteArray(), "HmacSHA256"))
        val d = mac.doFinal((prefs.userName.lowercase() + "\u0000" + prefs.password).toByteArray())
        return d.joinToString("") { "%02x".format(it.toInt() and 0xff) }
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
        val t0 = System.currentTimeMillis()
        val tag = "${item.name.take(40)} range=${start}-${start + length - 1}"
        DiagLog.add("STREAM START $tag (file size $size)")
        lateinit var body: LimitedStream
        body = LimitedStream(fis, length) {
            try { pfd.close() } catch (e: IOException) { /* ignore */ }
            val sent = body.sent
            val how = if (sent >= length) "completed" else "CLIENT STOPPED EARLY (${sent * 100 / maxOf(1, length)}%)"
            DiagLog.add("STREAM END $tag sent=${sent shr 10}KB of ${length shr 10}KB in ${System.currentTimeMillis() - t0}ms: $how" +
                (if (body.readError != null) " readError=${body.readError}" else ""))
        }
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
        val real = if (db.get(id) == null) showsIndex().imageItem(id) ?: id else id
        val f = thumbnail(real) ?: return notFound()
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

    private val webPage: ByteArray? by lazy {
        try { ctx.assets.open("web/index.html").use { it.readBytes() } } catch (e: IOException) { null }
    }

    /** True when the official Jellyfin web client was bundled into this build (assets/jellyfin-web). */
    private val hasJellyfinWeb: Boolean by lazy {
        try { ctx.assets.list("jellyfin-web")?.contains("index.html") == true } catch (e: IOException) { false }
    }

    private fun redirect(to: String): Response {
        val r = NanoHTTPD.newFixedLengthResponse(Status.REDIRECT, "text/plain", "")
        r.addHeader("Location", to)
        return r
    }

    private fun webAsset(rawPath: String): Response? {
        val path = java.net.URLDecoder.decode(rawPath.ifEmpty { "index.html" }, "UTF-8")
        if (path.contains("..") || path.startsWith("/")) return null
        val stream = try { ctx.assets.open("jellyfin-web/$path") } catch (e: IOException) { return null }
        if (path == "index.html") {
            val html = stream.use { it.readBytes() }.toString(Charsets.UTF_8)
            val patched = html.replaceFirst("<head>", "<head>" + CLIENT_LOG_SCRIPT)
            val bytes = patched.toByteArray(Charsets.UTF_8)
            val r = NanoHTTPD.newFixedLengthResponse(
                Status.OK, "text/html; charset=utf-8", ByteArrayInputStream(bytes), bytes.size.toLong()
            )
            r.addHeader("Cache-Control", "no-cache")
            return r
        }
        val ext = path.substringAfterLast('.', "").lowercase()
        val mime = when (ext) {
            "html" -> "text/html; charset=utf-8"
            "js", "mjs" -> "text/javascript; charset=utf-8"
            "css" -> "text/css; charset=utf-8"
            "json", "map" -> "application/json; charset=utf-8"
            "webmanifest" -> "application/manifest+json"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "gif" -> "image/gif"
            "svg" -> "image/svg+xml"
            "ico" -> "image/x-icon"
            "woff" -> "font/woff"
            "woff2" -> "font/woff2"
            "ttf" -> "font/ttf"
            "wasm" -> "application/wasm"
            "txt" -> "text/plain; charset=utf-8"
            "mp3" -> "audio/mpeg"
            else -> "application/octet-stream"
        }
        val r = NanoHTTPD.newChunkedResponse(Status.OK, mime, stream)
        r.addHeader("Cache-Control", if (path == "index.html" || path == "config.json") "no-cache" else "public, max-age=86400")
        return r
    }

    /** Built-in browser UI: sign in, browse libraries, play in an HTML5 player. */
    private fun webHome(): Response {
        val html = webPage ?: return text("Web UI missing from this build")
        val r = NanoHTTPD.newFixedLengthResponse(
            Status.OK, "text/html; charset=utf-8", ByteArrayInputStream(html), html.size.toLong()
        )
        r.addHeader("Cache-Control", "no-cache")
        return r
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
        for ((k, v) in s.parameters) if (v.isNotEmpty()) m[k.lowercase()] = v.joinToString(",")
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
        private val total = remaining
        val sent: Long get() = total - remaining
        @Volatile var readError: String? = null

        override fun read(): Int {
            if (remaining <= 0) return -1
            val b = inner.read()
            if (b >= 0) remaining--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val n = try {
                inner.read(b, off, minOf(len.toLong(), remaining).toInt())
            } catch (e: IOException) {
                readError = e.toString(); throw e
            }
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

        /** Sends browser-side errors/warnings to the server log (/debug/log) so web-client problems are visible. */
        private const val CLIENT_LOG_SCRIPT = "<script>(function(){function s(m){try{var x=new XMLHttpRequest();" +
            "x.open('GET','/debug/clientlog?m='+encodeURIComponent(String(m).slice(0,500)),true);x.send();}catch(e){}}" +
            "window.addEventListener('error',function(e){s('error: '+e.message+' @'+(e.filename||'')+':'+(e.lineno||''));});" +
            "window.addEventListener('unhandledrejection',function(e){var r=e.reason;s('rejection: '+(r&&(r.stack||r.message)||r));});" +
            "['error','warn'].forEach(function(k){var o=console[k];console[k]=function(){try{s(k+': '+Array.prototype.slice.call(arguments).map(function(a){return a&&a.stack?a.stack:(typeof a==='object'?JSON.stringify(a):a);}).join(' '));}catch(e){}o.apply(console,arguments);};});" +
            "var f=window.fetch;if(f){window.fetch=function(){var u=arguments[0];return f.apply(this,arguments).catch(function(e){s('fetch failed: '+(u&&u.url||u)+' '+e);throw e;});};}" +
            "})();</script>"
        private const val JSON = "application/json; charset=utf-8"
        /** Browse endpoints we do not implement: answer "nothing here" instead of 404 so clients carry on. */
        private val EMPTY_LISTS = setOf("genres", "studios", "persons", "artists", "musicgenres", "playlists", "collections")
    }
}

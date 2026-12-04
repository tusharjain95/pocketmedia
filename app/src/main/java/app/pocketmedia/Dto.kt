package app.pocketmedia

import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Builds the subset of Jellyfin JSON shapes that clients need to browse and direct-play. */
class Dto(private val prefs: Prefs, private val db: MediaDb) {

    fun userId(): String = Ids.md5("user:" + prefs.serverId)
    fun rootId(): String = Ids.md5("root:" + prefs.serverId)
    fun libId(f: Prefs.Folder): String = Ids.md5(f.uri)

    fun publicInfo(ip: String?, port: Int): JSONObject = JSONObject()
        .put("LocalAddress", if (ip != null) "http://$ip:$port" else JSONObject.NULL)
        .put("ServerName", prefs.serverName)
        .put("Version", prefs.reportedVersion)
        .put("ProductName", "Jellyfin Server")
        .put("OperatingSystem", "Android")
        .put("Id", prefs.serverId)
        .put("StartupWizardCompleted", true)

    /** Mirrors the complete shape a real Jellyfin server returns; strict clients reject missing fields. */
    fun user(): JSONObject {
        val hasPw = prefs.password.isNotEmpty()
        val now = iso(System.currentTimeMillis())
        val none = { JSONArray() }
        return JSONObject()
            .put("Name", prefs.userName)
            .put("ServerId", prefs.serverId)
            .put("Id", userId())
            .put("HasPassword", hasPw)
            .put("HasConfiguredPassword", hasPw)
            .put("HasConfiguredEasyPassword", false)
            .put("EnableAutoLogin", false)
            .put("LastLoginDate", now)
            .put("LastActivityDate", now)
            .put("Configuration", JSONObject()
                .put("PlayDefaultAudioTrack", true)
                .put("SubtitleLanguagePreference", "")
                .put("DisplayMissingEpisodes", false)
                .put("GroupedFolders", none())
                .put("SubtitleMode", "Default")
                .put("DisplayCollectionsView", false)
                .put("EnableLocalPassword", false)
                .put("OrderedViews", none())
                .put("LatestItemsExcludes", none())
                .put("MyMediaExcludes", none())
                .put("HidePlayedInLatest", true)
                .put("RememberAudioSelections", true)
                .put("RememberSubtitleSelections", true)
                .put("EnableNextEpisodeAutoPlay", true))
            .put("Policy", JSONObject()
                .put("IsAdministrator", false)
                .put("IsHidden", false)
                .put("EnableCollectionManagement", false)
                .put("EnableSubtitleManagement", false)
                .put("EnableLyricManagement", false)
                .put("IsDisabled", false)
                .put("BlockedTags", none())
                .put("AllowedTags", none())
                .put("EnableUserPreferenceAccess", true)
                .put("AccessSchedules", none())
                .put("BlockUnratedItems", none())
                .put("EnableRemoteControlOfOtherUsers", false)
                .put("EnableSharedDeviceControl", false)
                .put("EnableRemoteAccess", true)
                .put("EnableLiveTvManagement", false)
                .put("EnableLiveTvAccess", false)
                .put("EnableMediaPlayback", true)
                .put("EnableAudioPlaybackTranscoding", false)
                .put("EnableVideoPlaybackTranscoding", false)
                .put("EnablePlaybackRemuxing", false)
                .put("ForceRemoteSourceTranscoding", false)
                .put("EnableContentDeletion", false)
                .put("EnableContentDeletionFromFolders", none())
                .put("EnableContentDownloading", true)
                .put("EnableSyncTranscoding", false)
                .put("EnableMediaConversion", false)
                .put("EnabledDevices", none())
                .put("EnableAllDevices", true)
                .put("EnabledChannels", none())
                .put("EnableAllChannels", true)
                .put("EnabledFolders", none())
                .put("EnableAllFolders", true)
                .put("InvalidLoginAttemptCount", 0)
                .put("LoginAttemptsBeforeLockout", -1)
                .put("MaxActiveSessions", 0)
                .put("EnablePublicSharing", false)
                .put("BlockedMediaFolders", none())
                .put("BlockedChannels", none())
                .put("RemoteClientBitrateLimit", 0)
                .put("AuthenticationProviderId", "Jellyfin.Server.Implementations.Users.DefaultAuthenticationProvider")
                .put("PasswordResetProviderId", "Jellyfin.Server.Implementations.Users.DefaultPasswordResetProvider")
                .put("SyncPlayAccess", "None"))
    }

    fun userData(id: String, runTicks: Long = 0): JSONObject {
        val u = db.userData(id)
        val o = JSONObject()
            .put("PlaybackPositionTicks", u?.ticks ?: 0L)
            .put("PlayCount", u?.playCount ?: 0)
            .put("IsFavorite", u?.favorite ?: false)
            .put("Played", u?.played ?: false)
            .put("Key", id)
            .put("ItemId", id)
        if (u != null && u.lastPlayed > 0) o.put("LastPlayedDate", iso(u.lastPlayed))
        if (u != null && runTicks > 0 && u.ticks > 0) o.put("PlayedPercentage", u.ticks * 100.0 / runTicks)
        return o
    }

    fun library(f: Prefs.Folder): JSONObject {
        val id = libId(f)
        val videos = db.countKind(id, MediaTypes.VIDEO)
        val audios = db.countKind(id, MediaTypes.AUDIO)
        return JSONObject()
            .put("Name", f.name)
            .put("ServerId", prefs.serverId)
            .put("Id", id)
            .put("Etag", id)
            .put("DateCreated", iso(0))
            .put("CanDelete", false)
            .put("CanDownload", false)
            .put("SortName", f.name.lowercase())
            .put("IsFolder", true)
            .put("Type", "CollectionFolder")
            .put("CollectionType", if (audios > videos) "music" else "movies")
            .put("ParentId", rootId())
            .put("ChildCount", videos + audios)
            .put("LocationType", "FileSystem")
            .put("ImageTags", JSONObject())
            .put("BackdropImageTags", JSONArray())
            .put("UserData", userData(id))
    }

    fun item(i: MediaDb.Item): JSONObject {
        val isVideo = i.kind == MediaTypes.VIDEO
        val o = JSONObject()
            .put("Name", i.title)
            .put("ServerId", prefs.serverId)
            .put("Id", i.id)
            .put("Etag", i.id)
            .put("DateCreated", iso(i.modified))
            .put("CanDelete", false)
            .put("CanDownload", true)
            .put("SortName", i.title.lowercase())
            .put("Container", i.container)
            .put("RunTimeTicks", i.durationMs * 10_000L)
            .put("IsFolder", false)
            .put("Type", if (isVideo) "Movie" else "Audio")
            .put("ParentId", i.lib)
            .put("Path", "/" + i.name)
            .put("MediaType", if (isVideo) "Video" else "Audio")
            .put("LocationType", "FileSystem")
            .put("VideoType", "VideoFile")
            .put("UserData", userData(i.id, i.durationMs * 10_000L))
            .put("BackdropImageTags", JSONArray())
            .put("MediaSources", JSONArray().put(mediaSource(i)))
            .put("MediaStreams", streams(i))
        if (isVideo) {
            o.put("ImageTags", JSONObject().put("Primary", i.id))
            if (i.width > 0) o.put("Width", i.width)
            if (i.height > 0) o.put("Height", i.height)
            if (i.width > 0 && i.height > 0) o.put("PrimaryImageAspectRatio", i.width.toDouble() / i.height)
        } else {
            o.put("ImageTags", JSONObject())
        }
        return o
    }

    fun mediaSource(i: MediaDb.Item): JSONObject = JSONObject()
        .put("Protocol", "File")
        .put("Id", i.id)
        .put("Path", "/" + i.name)
        .put("Type", "Default")
        .put("Container", i.container)
        .put("Size", i.size)
        .put("Name", i.title)
        .put("IsRemote", false)
        .put("RunTimeTicks", i.durationMs * 10_000L)
        .put("SupportsTranscoding", false)
        .put("SupportsDirectStream", true)
        .put("SupportsDirectPlay", true)
        .put("IsInfiniteStream", false)
        .put("RequiresOpening", false)
        .put("RequiresClosing", false)
        .put("RequiresLooping", false)
        .put("SupportsProbing", false)
        .put("IgnoreDts", false)
        .put("HasSegments", false)
        .put("TranscodingSubProtocol", "http")
        .put("ReadAtNativeFramerate", false)
        .put("IgnoreDns", false)
        .put("IgnoreIndex", false)
        .put("GenPtsInput", false)
        .put("VideoType", "VideoFile")
        .put("MediaStreams", streams(i))
        .apply {
            // The player picks its initial audio track from this index.
            val st = streams(i)
            for (n in 0 until st.length()) {
                val o = st.optJSONObject(n) ?: continue
                if (o.optString("Type") == "Audio") { put("DefaultAudioStreamIndex", o.optInt("Index", n)); break }
            }
        }
        .put("MediaAttachments", JSONArray())
        .put("Formats", JSONArray())
        .put("RequiredHttpHeaders", JSONObject())

    fun playbackInfo(i: MediaDb.Item): JSONObject = JSONObject()
        .put("MediaSources", JSONArray().put(
            mediaSource(i).put("DirectStreamUrl", "/Videos/${i.id}/stream?static=true&mediaSourceId=${i.id}")
        ))
        .put("PlaySessionId", Ids.md5("play:" + i.id + System.nanoTime()))

    fun result(items: List<JSONObject>, total: Int, start: Int): JSONObject {
        val arr = JSONArray()
        items.forEach { arr.put(it) }
        return JSONObject().put("Items", arr).put("TotalRecordCount", total).put("StartIndex", start)
    }

    private fun streams(i: MediaDb.Item): JSONArray {
        val arr = try { JSONArray(i.streams) } catch (e: Exception) { JSONArray() }
        // Streams are stored at scan time; fill every field the Jellyfin SDK requires so rows
        // indexed by older versions still deserialize.
        for (n in 0 until arr.length()) {
            val s = arr.optJSONObject(n) ?: continue
            if (!s.has("Index")) s.put("Index", n)
            for (k in listOf("IsInterlaced", "IsDefault", "IsForced", "IsHearingImpaired", "IsOriginal",
                "IsExternal", "IsTextSubtitleStream", "SupportsExternalStream")) {
                if (!s.has(k)) s.put(k, false)
            }
            if (!s.has("Type")) s.put("Type", "Video")
        }
        return arr
    }

    private fun iso(ms: Long): String {
        val f = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        f.timeZone = TimeZone.getTimeZone("UTC")
        return f.format(Date(ms))
    }
}

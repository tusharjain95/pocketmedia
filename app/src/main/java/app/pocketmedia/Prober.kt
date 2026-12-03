package app.pocketmedia

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/**
 * Reads codec/size/duration with the platform MediaExtractor (no ffprobe, no extra native code).
 * Output stream objects already follow Jellyfin's MediaStream shape.
 */
object Prober {
    data class Info(val durationMs: Long, val width: Int, val height: Int, val streams: JSONArray)

    fun probe(ctx: Context, uri: Uri): Info? {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(ctx, uri, null)
            val arr = JSONArray()
            var dur = 0L
            var w = 0
            var h = 0
            var haveVideo = false
            var haveAudio = false
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                dur = maxOf(dur, longOf(f, MediaFormat.KEY_DURATION) / 1000)
                val s = JSONObject()
                s.put("Index", i)
                s.put("Codec", codec(mime))
                s.put("IsInterlaced", false)
                s.put("IsForced", false)
                s.put("IsHearingImpaired", false)
                s.put("IsOriginal", false)
                s.put("IsTextSubtitleStream", false)
                s.put("IsExternal", false)
                s.put("SupportsExternalStream", false)
                when {
                    mime.startsWith("video/") -> {
                        s.put("Type", "Video")
                        s.put("IsDefault", !haveVideo)
                        val vw = intOf(f, MediaFormat.KEY_WIDTH)
                        val vh = intOf(f, MediaFormat.KEY_HEIGHT)
                        s.put("Width", vw)
                        s.put("Height", vh)
                        s.put("DisplayTitle", "${codec(mime).uppercase()} ${vh}p")
                        if (!haveVideo) { w = vw; h = vh }
                        haveVideo = true
                    }
                    mime.startsWith("audio/") -> {
                        s.put("Type", "Audio")
                        s.put("IsDefault", !haveAudio)
                        val ch = intOf(f, MediaFormat.KEY_CHANNEL_COUNT)
                        s.put("Channels", ch)
                        s.put("SampleRate", intOf(f, MediaFormat.KEY_SAMPLE_RATE))
                        s.put("DisplayTitle", "${codec(mime).uppercase()} ${if (ch == 1) "mono" else if (ch == 2) "stereo" else "${ch}ch"}")
                        haveAudio = true
                    }
                    else -> {
                        s.put("Type", "Subtitle")
                        s.put("IsDefault", false)
                        s.put("IsTextSubtitleStream", true)
                        s.put("DisplayTitle", codec(mime))
                    }
                }
                arr.put(s)
            }
            return Info(dur, w, h, arr)
        } catch (e: Exception) {
            return null
        } finally {
            try { ex.release() } catch (e: Exception) { /* ignore */ }
        }
    }

    private fun intOf(f: MediaFormat, key: String): Int =
        try { if (f.containsKey(key)) f.getInteger(key) else 0 } catch (e: Exception) { 0 }

    private fun longOf(f: MediaFormat, key: String): Long =
        try { if (f.containsKey(key)) f.getLong(key) else 0L } catch (e: Exception) { 0L }

    /** Android MIME -> ffmpeg-style codec names that Jellyfin clients understand. */
    fun codec(mime: String): String = when (mime.lowercase()) {
        "video/avc" -> "h264"
        "video/hevc" -> "hevc"
        "video/x-vnd.on2.vp9" -> "vp9"
        "video/x-vnd.on2.vp8" -> "vp8"
        "video/av01" -> "av1"
        "video/mp4v-es" -> "mpeg4"
        "video/mpeg2" -> "mpeg2video"
        "video/3gpp" -> "h263"
        "audio/mp4a-latm" -> "aac"
        "audio/ac3" -> "ac3"
        "audio/eac3" -> "eac3"
        "audio/mpeg" -> "mp3"
        "audio/flac" -> "flac"
        "audio/vorbis" -> "vorbis"
        "audio/opus" -> "opus"
        "audio/raw" -> "pcm_s16le"
        "audio/true-hd" -> "truehd"
        "audio/vnd.dts", "audio/vnd.dts.hd" -> "dts"
        "application/x-subrip" -> "subrip"
        else -> mime.substringAfter('/')
    }
}

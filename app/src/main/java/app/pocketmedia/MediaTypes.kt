package app.pocketmedia

object MediaTypes {
    data class Info(val kind: String, val mime: String)

    const val VIDEO = "video"
    const val AUDIO = "audio"

    private val table: Map<String, Info> = mapOf(
        "mp4" to Info(VIDEO, "video/mp4"),
        "m4v" to Info(VIDEO, "video/mp4"),
        "mkv" to Info(VIDEO, "video/x-matroska"),
        "webm" to Info(VIDEO, "video/webm"),
        "avi" to Info(VIDEO, "video/x-msvideo"),
        "mov" to Info(VIDEO, "video/quicktime"),
        "ts" to Info(VIDEO, "video/mp2t"),
        "m2ts" to Info(VIDEO, "video/mp2t"),
        "wmv" to Info(VIDEO, "video/x-ms-wmv"),
        "flv" to Info(VIDEO, "video/x-flv"),
        "mpg" to Info(VIDEO, "video/mpeg"),
        "mpeg" to Info(VIDEO, "video/mpeg"),
        "3gp" to Info(VIDEO, "video/3gpp"),
        "mp3" to Info(AUDIO, "audio/mpeg"),
        "flac" to Info(AUDIO, "audio/flac"),
        "m4a" to Info(AUDIO, "audio/mp4"),
        "aac" to Info(AUDIO, "audio/aac"),
        "ogg" to Info(AUDIO, "audio/ogg"),
        "opus" to Info(AUDIO, "audio/ogg"),
        "wav" to Info(AUDIO, "audio/wav"),
        "wma" to Info(AUDIO, "audio/x-ms-wma"),
    )

    fun forFileName(name: String): Info? {
        val dot = name.lastIndexOf('.')
        if (dot < 0 || dot == name.length - 1) return null
        return table[name.substring(dot + 1).lowercase()]
    }

    fun extension(name: String): String {
        val dot = name.lastIndexOf('.')
        return if (dot < 0) "" else name.substring(dot + 1).lowercase()
    }

    /** "My.Movie_2020.mkv" -> "My Movie 2020" */
    fun titleOf(name: String): String {
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        return base.replace('.', ' ').replace('_', ' ').trim().ifEmpty { name }
    }
}

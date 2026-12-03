package app.pocketmedia

/** Minimal RFC 7233 single-range parser, enough for video seeking. */
object RangeParser {
    sealed class Result {
        object None : Result()
        object Unsatisfiable : Result()
        data class Ok(val start: Long, val end: Long) : Result() {
            val length: Long get() = end - start + 1
        }
    }

    fun parse(header: String?, size: Long): Result {
        if (header == null) return Result.None
        val h = header.trim()
        if (!h.startsWith("bytes=", ignoreCase = true)) return Result.None
        val spec = h.substring(6).split(",")[0].trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return Result.None
        val a = spec.substring(0, dash).trim()
        val b = spec.substring(dash + 1).trim()
        try {
            if (a.isEmpty()) {
                // suffix range: last N bytes
                val n = b.toLong()
                if (n <= 0 || size <= 0) return Result.Unsatisfiable
                return Result.Ok(maxOf(0L, size - n), size - 1)
            }
            val start = a.toLong()
            if (start >= size) return Result.Unsatisfiable
            val end = if (b.isEmpty()) size - 1 else minOf(b.toLong(), size - 1)
            if (end < start) return Result.None // malformed: ignore the header
            return Result.Ok(start, end)
        } catch (e: NumberFormatException) {
            return Result.None
        }
    }
}

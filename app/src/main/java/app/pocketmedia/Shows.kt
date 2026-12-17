package app.pocketmedia

/**
 * TV-show grouping, derived purely from file names (S05E03, 5x03). Nothing extra is stored in the
 * database: series and season ids are hashes of (library, show name[, season]), so they are stable
 * across rescans and restarts.
 */
object Shows {
    data class Ep(val show: String, val key: String, val year: Int?, val season: Int, val episode: Int)

    /** A video file reduced to what grouping needs (no stream JSON, so thousands of rows stay cheap). */
    data class Light(val id: String, val lib: String, val name: String, val title: String, val modified: Long)

    data class Entry(val item: Light, val ep: Ep)

    class Show(val id: String, val lib: String, val name: String, val year: Int?, val entries: List<Entry>) {
        val seasons: Map<Int, List<Entry>> = entries.groupBy { it.ep.season }.toSortedMap()
        val first: Entry get() = entries.first()
        fun seasonId(n: Int) = Shows.seasonId(id, n)
    }

    class Index(val shows: List<Show>, val loose: List<Light>, val ud: Map<String, MediaDb.UserData>) {
        private val byShow = shows.associateBy { it.id }
        private val bySeason: Map<String, Pair<Show, Int>> =
            shows.flatMap { s -> s.seasons.keys.map { n -> s.seasonId(n) to (s to n) } }.toMap()

        fun show(id: String): Show? = byShow[id]
        fun season(id: String): Pair<Show, Int>? = bySeason[id]

        /** The episode whose frame stands in for a series/season picture. */
        fun imageItem(id: String): String? =
            byShow[id]?.first?.item?.id ?: bySeason[id]?.let { (s, n) -> s.seasons[n]?.firstOrNull()?.item?.id }

        fun played(e: Entry) = ud[e.item.id]?.played == true
        fun unplayed(es: List<Entry>) = es.count { !played(it) }
    }

    private val SXE = Regex("""(?i)^(.*?)[\s._\-\[(]*(?<![A-Za-z0-9])S(\d{1,2})[\s._-]?E(\d{1,3})""")
    private val NXM = Regex("""(?i)^(.*?)[\s._\-\[(]*(?<![A-Za-z0-9])(\d{1,2})x(\d{2,3})(?![0-9])""")
    private val YEAR = Regex("""[\s._\-]*[\[(]?\b((?:19|20)\d{2})\b[\])]?$""")

    /** "Panchayat.2026.S05E03.1080p.x265-Group.mkv" -> show "Panchayat", year 2026, S5 E3. Null if not an episode. */
    fun parse(fileName: String): Ep? {
        val dot = fileName.lastIndexOf('.')
        val base = if (dot > 0) fileName.substring(0, dot) else fileName
        val m = SXE.find(base) ?: NXM.find(base) ?: return null
        var raw = m.groupValues[1].replace('.', ' ').replace('_', ' ').trim(' ', '-', '[', '(')
        var year: Int? = null
        YEAR.find(raw)?.let { y ->
            if (y.range.first > 0) { year = y.groupValues[1].toInt(); raw = raw.substring(0, y.range.first).trim(' ', '-') }
        }
        val name = raw.ifEmpty { "Unknown Show" }
        val key = name.lowercase().filter { it.isLetterOrDigit() }.ifEmpty { "unknown" }
        return Ep(name, key, year, m.groupValues[2].toInt(), m.groupValues[3].toInt())
    }

    fun seriesId(lib: String, key: String) = Ids.md5("series:$lib:$key")
    fun seasonId(seriesId: String, n: Int) = Ids.md5("season:$seriesId:$n")
    fun seasonName(n: Int) = if (n == 0) "Specials" else "Season $n"

    fun build(videos: List<Light>, ud: Map<String, MediaDb.UserData>): Index {
        val groups = LinkedHashMap<String, MutableList<Entry>>()
        val loose = ArrayList<Light>()
        for (v in videos) {
            val ep = parse(v.name)
            if (ep == null) { loose.add(v); continue }
            groups.getOrPut(seriesId(v.lib, ep.key)) { ArrayList() }.add(Entry(v, ep))
        }
        val shows = groups.map { (id, list) ->
            val sorted = list.sortedWith(compareBy({ it.ep.season }, { it.ep.episode }, { it.item.name }))
            val e0 = sorted.first().ep
            Show(id, sorted.first().item.lib, e0.show, sorted.firstNotNullOfOrNull { it.ep.year }, sorted)
        }
        return Index(shows, loose, ud)
    }
}

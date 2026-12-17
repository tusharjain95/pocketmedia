package app.pocketmedia

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ShowsTest {
    @Test fun scenePattern() {
        val e = Shows.parse("Panchayat.2026.S05E03.1080p.WEB-DL.x265-NeoNoir.mkv")!!
        assertEquals("Panchayat", e.show)
        assertEquals(2026, e.year)
        assertEquals(5, e.season)
        assertEquals(3, e.episode)
    }

    @Test fun sameShowDifferentYearsGroupTogether() {
        val a = Shows.parse("Panchayat.2022.S02E01.mkv")!!
        val b = Shows.parse("Panchayat 2026 - S05E01.mkv")!!
        assertEquals(a.key, b.key)
    }

    @Test fun otherPatterns() {
        assertEquals(4, Shows.parse("The Show - 3x04 - Title.mp4")!!.episode)
        assertEquals("The Show", Shows.parse("The_Show_s01e02.avi")!!.show)
        assertEquals("Unknown Show", Shows.parse("S01E02.mkv")!!.show)
    }

    @Test fun notEpisodes() {
        assertNull(Shows.parse("VID_20261012_1920x1080.mp4"))
        assertNull(Shows.parse("Some Movie 2020 1080p.mkv"))
        assertNull(Shows.parse("WhatsApp Video 2026-10-26.mp4"))
    }

    @Test fun idsAreStableAndDistinct() {
        val s = Shows.seriesId("lib", "panchayat")
        assertEquals(s, Shows.seriesId("lib", "panchayat"))
        assertNotEquals(s, Shows.seriesId("other", "panchayat"))
        assertNotEquals(Shows.seasonId(s, 1), Shows.seasonId(s, 2))
    }
}

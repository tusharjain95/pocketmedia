package app.pocketmedia

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RangeParserTest {
    private val size = 1000L

    @Test fun noHeader() = assertTrue(RangeParser.parse(null, size) is RangeParser.Result.None)

    @Test fun openEnded() {
        val r = RangeParser.parse("bytes=500-", size) as RangeParser.Result.Ok
        assertEquals(500L, r.start); assertEquals(999L, r.end); assertEquals(500L, r.length)
    }

    @Test fun closedRange() {
        val r = RangeParser.parse("bytes=0-99", size) as RangeParser.Result.Ok
        assertEquals(0L, r.start); assertEquals(99L, r.end); assertEquals(100L, r.length)
    }

    @Test fun endClampedToSize() {
        val r = RangeParser.parse("bytes=900-5000", size) as RangeParser.Result.Ok
        assertEquals(999L, r.end)
    }

    @Test fun suffixRange() {
        val r = RangeParser.parse("bytes=-200", size) as RangeParser.Result.Ok
        assertEquals(800L, r.start); assertEquals(999L, r.end)
    }

    @Test fun startPastEndIsUnsatisfiable() =
        assertTrue(RangeParser.parse("bytes=1000-", size) is RangeParser.Result.Unsatisfiable)

    @Test fun garbageIsIgnored() {
        assertTrue(RangeParser.parse("items=1-2", size) is RangeParser.Result.None)
        assertTrue(RangeParser.parse("bytes=abc-", size) is RangeParser.Result.None)
        assertTrue(RangeParser.parse("bytes=50-10", size) is RangeParser.Result.None)
    }

    @Test fun onlyFirstRangeIsHonoured() {
        val r = RangeParser.parse("bytes=0-9, 20-29", size) as RangeParser.Result.Ok
        assertEquals(9L, r.end)
    }
}

package app.pocketmedia

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The restore safety net: a check that fails, a check that throws, and a swap that goes wrong must all
 * leave the previous file exactly where it was.
 */
class SafeRestoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun file(name: String, text: String): File = tmp.newFolder().let { dir ->
        File(dir, name).apply { writeText(text) }
    }

    private val accept: (File) -> String? = { null }
    private val reject: (File) -> String? = { "the index failed its integrity check" }

    @Test
    fun installsWhenTheCheckPassesAndKeepsARollbackCopy() {
        val target = file("media.db", "OLD")
        val staged = file("staged.db", "NEW")
        val rollback = File(tmp.root, "media.db.rollback")

        val result = SafeRestore.install(staged, target, rollback, accept)

        assertTrue(result.ok)
        assertEquals(SafeRestore.Outcome.INSTALLED, result.outcome)
        assertEquals("NEW", target.readText())
        assertEquals("OLD", rollback.readText())
        assertFalse("staged copy is consumed", staged.exists())
    }

    @Test
    fun rejectedCheckLeavesEverythingUntouched() {
        val target = file("media.db", "OLD")
        val staged = file("staged.db", "NEW")
        val rollback = File(tmp.root, "media.db.rollback")

        val result = SafeRestore.install(staged, target, rollback, reject)

        assertEquals(SafeRestore.Outcome.REJECTED, result.outcome)
        assertFalse(result.ok)
        assertEquals("the index failed its integrity check", result.reason)
        assertEquals("OLD", target.readText())
        assertFalse("no rollback copy needed", rollback.exists())
        assertFalse("the staged copy is cleaned up", staged.exists())
    }

    @Test
    fun aCheckThatThrowsCountsAsRejected() {
        val target = file("media.db", "OLD")
        val staged = file("staged.db", "NEW")
        val rollback = File(tmp.root, "media.db.rollback")

        val result = SafeRestore.install(staged, target, rollback) { throw IllegalStateException("sqlite unavailable") }

        assertEquals(SafeRestore.Outcome.REJECTED, result.outcome)
        assertTrue(result.reason.contains("sqlite unavailable"))
        assertEquals("OLD", target.readText())
    }

    @Test
    fun aFailureAfterTheSwapRollsBack() {
        val target = file("media.db", "OLD")
        val staged = file("staged.db", "NEW")
        val rollback = File(tmp.root, "media.db.rollback")

        // First call checks the staged file and passes; second call checks the installed file and fails,
        // which is what a half-written swap looks like.
        var calls = 0
        val result = SafeRestore.install(staged, target, rollback) { _ ->
            calls++
            if (calls == 1) null else "damaged after install"
        }

        assertEquals(SafeRestore.Outcome.ROLLED_BACK, result.outcome)
        assertTrue(result.previousRestored)
        assertEquals("damaged after install", result.reason)
        assertEquals("OLD", target.readText())
        assertEquals(2, calls)
    }

    @Test
    fun aFailureAfterTheSwapWithNoPreviousFileRemovesTheNewOne() {
        val target = File(tmp.root, "fresh/media.db")
        val staged = file("staged.db", "NEW")
        val rollback = File(tmp.root, "fresh/media.db.rollback")

        var calls = 0
        val result = SafeRestore.install(staged, target, rollback) { _ ->
            calls++
            if (calls == 1) null else "damaged after install"
        }

        assertEquals(SafeRestore.Outcome.ROLLED_BACK, result.outcome)
        assertFalse("nothing to put back, so the bad file is removed", target.exists())
    }

    @Test
    fun missingStagedFileIsRejectedWithoutTouchingTheTarget() {
        val target = file("media.db", "OLD")
        val result = SafeRestore.install(File(tmp.root, "nope.db"), target, File(tmp.root, "r.db"), accept)
        assertEquals(SafeRestore.Outcome.REJECTED, result.outcome)
        assertEquals("OLD", target.readText())
    }

    @Test
    fun emptyStagedFileIsRejected() {
        val target = file("media.db", "OLD")
        val staged = file("staged.db", "")
        val result = SafeRestore.install(staged, target, File(tmp.root, "r.db"), accept)
        assertEquals(SafeRestore.Outcome.REJECTED, result.outcome)
        assertEquals("OLD", target.readText())
    }

    @Test
    fun installsIntoAFreshLocationWithoutARollbackCopy() {
        val target = File(tmp.root, "databases/media.db")
        val staged = file("staged.db", "NEW")
        val rollback = File(tmp.root, "databases/media.db.rollback")

        val result = SafeRestore.install(staged, target, rollback, accept)

        assertTrue(result.ok)
        assertEquals("NEW", target.readText())
        assertFalse(rollback.exists())
    }

    @Test
    fun rollbackToPutsTheCopyBack() {
        val target = file("media.db", "NEW")
        val rollback = file("media.db.rollback", "OLD")
        assertTrue(SafeRestore.rollbackTo(rollback, target))
        assertEquals("OLD", target.readText())
        assertFalse("a missing rollback file is reported", SafeRestore.rollbackTo(File(tmp.root, "none"), target))
    }
}

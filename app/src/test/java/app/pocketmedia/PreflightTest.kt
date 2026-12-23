package app.pocketmedia

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Each pre-flight problem must be found, and must say what to do about it. */
class PreflightTest {

    private class FakeEnv(
        val free: Long = 2L * 1024 * 1024 * 1024,
        val portBusy: Boolean = false,
        val storageMissing: Boolean = false,
        val granted: Set<String> = emptySet(),
        val locked: Boolean = false,
    ) : Preflight.Env {
        override fun freeBytes() = free
        override fun portInUse(port: Int) = portBusy
        override fun storagePermissionMissing() = storageMissing
        override fun grantedSafUris() = granted
        override fun passwordLocked() = locked
    }

    private fun codes(env: Preflight.Env, port: Int = 8096, folders: List<Preflight.Folder> = emptyList()) =
        Preflight.check(env, port, folders).map { it.code }

    private val safFolder = Preflight.Folder("content://com.android.externalstorage.documents/tree/primary%3AMovies", "USB drive")
    private val pathFolder = Preflight.Folder("file:///storage/emulated/0/Movies", "Internal storage")

    @Test
    fun aHealthySetupHasNoIssues() {
        val issues = Preflight.check(
            FakeEnv(granted = setOf(safFolder.uri)), 8096, listOf(safFolder, pathFolder)
        )
        assertTrue("no issues expected, got $issues", issues.isEmpty())
    }

    @Test
    fun lowStorageIsNamedWithTheNumbers() {
        val issues = Preflight.check(FakeEnv(free = 12L * 1024 * 1024), 8096, emptyList())
        assertEquals(1, issues.size)
        assertEquals(Preflight.Code.LOW_STORAGE, issues[0].code)
        assertTrue(issues[0].message.contains("12 MB"))
        assertTrue(issues[0].message.contains("50 MB"))
        assertTrue("says what to do", issues[0].message.contains("Free up space"))
    }

    @Test
    fun exactlyFiftyMegabytesIsEnough() {
        assertTrue(codes(FakeEnv(free = 50L * 1024 * 1024)).isEmpty())
        assertEquals(listOf(Preflight.Code.LOW_STORAGE), codes(FakeEnv(free = 50L * 1024 * 1024 - 1)))
    }

    @Test
    fun aBusyPortIsNamedWithThePort() {
        val issues = Preflight.check(FakeEnv(portBusy = true), 8096, emptyList())
        assertEquals(listOf(Preflight.Code.PORT_IN_USE), issues.map { it.code })
        assertTrue(issues[0].message.contains("8096"))
        assertTrue(issues[0].title.contains("8096"))
        assertTrue(issues[0].message.contains("Server settings"))
    }

    @Test
    fun revokedStoragePermissionOnlyMattersForPlainPaths() {
        assertEquals(listOf(Preflight.Code.STORAGE_PERMISSION), codes(FakeEnv(storageMissing = true), folders = listOf(pathFolder)))
        assertTrue("SAF folders don't need it", codes(FakeEnv(storageMissing = true, granted = setOf(safFolder.uri)), folders = listOf(safFolder)).isEmpty())
        assertTrue("no folders at all is fine", codes(FakeEnv(storageMissing = true)).isEmpty())
    }

    @Test
    fun aLostSafGrantNamesTheFolder() {
        val issues = Preflight.check(FakeEnv(), 8096, listOf(safFolder))
        assertEquals(listOf(Preflight.Code.SAF_GRANT_LOST), issues.map { it.code })
        assertTrue(issues[0].message.contains("USB drive"))
        assertTrue(issues[0].message.contains("Add folder"))
    }

    @Test
    fun aLostFolderIsAWarningNotABlocker() {
        val issues = Preflight.check(FakeEnv(), 8096, listOf(safFolder))
        assertTrue("one unavailable folder must not keep the server off", !issues[0].blocking)
        assertEquals(listOf(safFolder.uri), issues[0].folderUris)
    }

    @Test
    fun aLockedPasswordBlocksTheStart() {
        val issues = Preflight.check(FakeEnv(locked = true), 8096, emptyList())
        assertEquals(listOf(Preflight.Code.PASSWORD_LOCKED), issues.map { it.code })
        assertTrue(issues[0].message.contains("Server settings"))
        assertTrue(issues[0].message.contains("set the password again"))
    }

    @Test
    fun theMostImportantProblemComesFirst() {
        val issues = Preflight.check(
            FakeEnv(free = 1024, portBusy = true, storageMissing = true, locked = true),
            8096,
            listOf(safFolder, pathFolder),
        )
        assertEquals(
            listOf(
                Preflight.Code.PASSWORD_LOCKED,
                Preflight.Code.STORAGE_PERMISSION,
                Preflight.Code.SAF_GRANT_LOST,
                Preflight.Code.LOW_STORAGE,
                Preflight.Code.PORT_IN_USE,
            ),
            issues.map { it.code },
        )
    }
}

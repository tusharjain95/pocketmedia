package app.pocketmedia

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** The backup header: what it records, and what it refuses. */
class BackupManifestTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val sha = "a".repeat(64)

    private fun sample() = BackupManifest.Data(
        version = BackupManifest.VERSION,
        createdAt = 1_700_000_000_000,
        appVersion = "0.1.32",
        dbSha256 = sha,
        dbBytes = 4096,
        configSha256 = "b".repeat(64),
    )

    @Test
    fun roundTrips() {
        val decoded = BackupManifest.decode(BackupManifest.encode(sample()))
        assertEquals(BackupManifest.VERSION, decoded.version)
        assertEquals(1_700_000_000_000, decoded.createdAt)
        assertEquals("0.1.32", decoded.appVersion)
        assertEquals(sha, decoded.dbSha256)
        assertEquals(4096L, decoded.dbBytes)
    }

    @Test
    fun rejectsFilesThatAreNotOurs() {
        for (bad in listOf("", "hello", "format=other\nversion=1", "{\"format\":\"pocketmedia-config\"}")) {
            try {
                BackupManifest.decode(bad)
                fail("should have rejected: $bad")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message!!.isNotBlank())
            }
        }
    }

    @Test
    fun rejectsANewerFormat() {
        val text = BackupManifest.encode(sample()).replace("version=${BackupManifest.VERSION}", "version=${BackupManifest.VERSION + 1}")
        try {
            BackupManifest.decode(text)
            fail("should have rejected a newer version")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("newer version"))
        }
    }

    @Test
    fun rejectsMissingOrBadChecksums() {
        for (text in listOf(
            BackupManifest.encode(sample()).replace("db.sha256=$sha\n", ""),
            BackupManifest.encode(sample()).replace(sha, "not-a-checksum"),
            BackupManifest.encode(sample()).replace("db.bytes=4096", "db.bytes=0"),
        )) {
            try {
                BackupManifest.decode(text)
                fail("should have rejected a manifest without usable checksums")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message!!.isNotBlank())
            }
        }
    }

    @Test
    fun sha256MatchesTheKnownDigest() {
        assertEquals(
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            BackupManifest.sha256Hex("abc".toByteArray()),
        )
    }

    @Test
    fun fileDigestMatchesByteDigest() {
        val f = tmp.newFile("blob.bin").apply { writeBytes(ByteArray(200_000) { (it % 251).toByte() }) }
        assertEquals(BackupManifest.sha256Hex(f.readBytes()), BackupManifest.sha256Hex(f))
    }
}

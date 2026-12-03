package app.pocketmedia

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class IdsAndTypesTest {
    @Test fun md5IsStable32Hex() {
        assertEquals("d41d8cd98f00b204e9800998ecf8427e", Ids.md5(""))
        assertEquals(32, Ids.md5("content://tree/abc").length)
    }

    @Test fun cleanStripsDashesAndCase() =
        assertEquals("0123abcd", Ids.clean("01-23-AB-CD"))

    @Test fun titleFromFileName() {
        assertEquals("My Movie 2020", MediaTypes.titleOf("My.Movie_2020.mkv"))
        assertEquals("noext", MediaTypes.titleOf("noext"))
    }

    @Test fun kindDetection() {
        assertEquals(MediaTypes.VIDEO, MediaTypes.forFileName("a.MKV")?.kind)
        assertEquals(MediaTypes.AUDIO, MediaTypes.forFileName("song.flac")?.kind)
        assertNull(MediaTypes.forFileName("notes.txt"))
        assertNotNull(MediaTypes.forFileName("clip.mp4"))
    }
}

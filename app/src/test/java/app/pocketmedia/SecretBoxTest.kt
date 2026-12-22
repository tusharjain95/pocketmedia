package app.pocketmedia

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The framing and failure handling around the Keystore, exercised with a plain JVM AES key. */
class SecretBoxTest {

    private val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val otherKey: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    /** Same payload layout as the Keystore cipher: mode byte, IV, ciphertext. */
    private class FakeCipher(private val key: SecretKey, private val available: Boolean = true) : SecretCipher {
        override fun encrypt(plain: ByteArray): ByteArray? {
            if (!available) return null
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            return byteArrayOf(1) + iv + c.doFinal(plain)
        }

        override fun decrypt(payload: ByteArray): ByteArray? {
            if (!available || payload.size <= 13 || payload[0].toInt() != 1) return null
            return try {
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, payload, 1, 12))
                c.doFinal(payload, 13, payload.size - 13)
            } catch (e: Exception) {
                null
            }
        }
    }

    private val cipher = FakeCipher(key)

    @Test
    fun roundTripsTheSameValue() {
        for (plain in listOf("hunter2", "", "pässwörd-with-ümlaut", "a".repeat(4096), "with spaces and \"quotes\"")) {
            val sealed = SecretBox.seal(plain, cipher)
            assertTrue("sealed $plain", sealed != null)
            assertEquals(plain, SecretBox.open(sealed!!, cipher))
        }
    }

    @Test
    fun sealsDifferentlyEachTime() {
        val a = SecretBox.seal("same", cipher)
        val b = SecretBox.seal("same", cipher)
        assertNotEquals(a, b)
        assertEquals("same", SecretBox.open(a!!, cipher))
    }

    @Test
    fun sealReturnsNullWhenTheKeyIsUnavailable() {
        assertNull(SecretBox.seal("hunter2", FakeCipher(key, available = false)))
    }

    @Test
    fun openReturnsNullForAnotherKey() {
        val sealed = SecretBox.seal("hunter2", cipher)!!
        assertNull(SecretBox.open(sealed, FakeCipher(otherKey)))
    }

    @Test
    fun openReturnsNullForATamperedPayload() {
        val sealed = SecretBox.seal("hunter2", cipher)!!
        val bytes = SecretBox.unhex(sealed.substring(SecretBox.PREFIX.length))!!
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0xff).toByte()
        assertNull(SecretBox.open(SecretBox.PREFIX + SecretBox.hex(bytes), cipher))
    }

    @Test
    fun openRejectsMalformedValues() {
        for (bad in listOf("", "hunter2", "v1:", "v1:zz", "v1:abc", "v2:00ff", "v1:00", "v1:00 11")) {
            assertNull("should reject '$bad'", SecretBox.open(bad, cipher))
        }
    }

    @Test
    fun isSealedRecognisesOnlyOurPrefix() {
        assertTrue(SecretBox.isSealed(SecretBox.seal("x", cipher)))
        assertFalse(SecretBox.isSealed(null))
        assertFalse(SecretBox.isSealed(""))
        assertFalse(SecretBox.isSealed("v1:"))
        assertFalse(SecretBox.isSealed("hunter2"))
        assertFalse(SecretBox.isSealed("v2:aabb"))
    }

    @Test
    fun hexRoundTrips() {
        val bytes = ByteArray(256) { it.toByte() }
        assertEquals(bytes.toList(), SecretBox.unhex(SecretBox.hex(bytes))!!.toList())
        assertNull(SecretBox.unhex("abc"))
        assertNull(SecretBox.unhex("zz"))
    }

    @Test
    fun openDoesNotPropagateCipherFailures() {
        val throwing = object : SecretCipher {
            override fun encrypt(plain: ByteArray): ByteArray? = throw IllegalStateException("keystore gone")
            override fun decrypt(payload: ByteArray): ByteArray? = throw IllegalStateException("keystore gone")
        }
        assertNull(SecretBox.seal("x", throwing))
        assertNull(SecretBox.open("v1:00", throwing))
    }
}

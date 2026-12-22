package app.pocketmedia

import android.content.Context
import android.os.Build
import android.security.KeyPairGeneratorSpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.spec.AlgorithmParameterSpec
import java.util.Date
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.security.auth.x500.X500Principal

/**
 * Keeps the stored secrets encrypted under a key that lives in the Android Keystore and cannot be
 * exported from the device.
 *
 * Two payload layouts, both self-describing so decrypt can dispatch on the first byte:
 *  - [MODE_AES] Android 6.0+ (API 23+): AES-256-GCM, IV prepended.
 *  - [MODE_RSA] Android 5.0/5.1 (API 21-22), where the Keystore has no AES key API: RSA-2048 with
 *    PKCS#1 v1.5 padding, which is fine for a password but caps the plaintext at ~200 bytes.
 *
 * If neither can be created (keystore wiped, hardware unavailable, plaintext too long for RSA) the
 * methods return null. The caller then keeps working with the password in plain preferences rather
 * than locking the user out of his own server; [Prefs] logs that.
 *
 * The key is deliberately not bound to user authentication: the server has to read the password
 * while the phone is locked and the screen is off, so requiring a fingerprint or PIN here would stop
 * the server from authenticating clients.
 */
class KeystoreSecretCipher(private val ctx: Context) : SecretCipher {

    override fun encrypt(plain: ByteArray): ByteArray? = try {
        if (Build.VERSION.SDK_INT >= 23) aesEncrypt(plain) ?: rsaEncrypt(plain)
        else rsaEncrypt(plain)
    } catch (e: Exception) {
        DiagLog.add("SECRETS: encryption unavailable: $e")
        null
    }

    override fun decrypt(payload: ByteArray): ByteArray? {
        if (payload.size < 2) return null
        return try {
            when (payload[0].toInt()) {
                MODE_AES -> aesDecrypt(payload)
                MODE_RSA -> rsaDecrypt(payload)
                else -> null
            }
        } catch (e: Exception) {
            // KeyPermanentlyInvalidatedException, UnrecoverableKeyException, AEADBadTagException:
            // the key is gone (device restored, screen lock changed) or the blob is not ours.
            DiagLog.add("SECRETS: stored secret could not be decrypted: ${e.javaClass.simpleName}")
            null
        }
    }

    // ---- AES-256-GCM, Android 6.0+ ------------------------------------------------

    private fun aesEncrypt(plain: ByteArray): ByteArray? {
        val key = aesKey() ?: return null
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        // No IV is passed in: the Keystore requires randomized encryption and picks the IV itself.
        c.init(Cipher.ENCRYPT_MODE, key)
        val ct = c.doFinal(plain)
        val iv = c.iv
        val out = ByteArray(1 + iv.size + ct.size)
        out[0] = MODE_AES.toByte()
        System.arraycopy(iv, 0, out, 1, iv.size)
        System.arraycopy(ct, 0, out, 1 + iv.size, ct.size)
        return out
    }

    private fun aesDecrypt(payload: ByteArray): ByteArray? {
        val key = aesKey() ?: return null
        if (payload.size <= 1 + GCM_IV_BYTES) return null
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(
            Cipher.DECRYPT_MODE, key,
            GCMParameterSpec(GCM_TAG_BITS, payload, 1, GCM_IV_BYTES)
        )
        return c.doFinal(payload, 1 + GCM_IV_BYTES, payload.size - 1 - GCM_IV_BYTES)
    }

    private fun aesKey(): SecretKey? {
        (load().getEntry(AES_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        return try {
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
            gen.init(
                KeyGenParameterSpec.Builder(AES_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build()
            )
            gen.generateKey()
        } catch (e: Exception) {
            DiagLog.add("SECRETS: could not create an AES keystore key: $e")
            null
        }
    }

    // ---- RSA-2048, Android 5.0/5.1 ------------------------------------------------

    private fun rsaEncrypt(plain: ByteArray): ByteArray? {
        val key = rsaKey() ?: return null
        val c = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        c.init(Cipher.ENCRYPT_MODE, key.public)
        val ct = try { c.doFinal(plain) } catch (e: Exception) { return null } // plaintext too long
        val out = ByteArray(1 + ct.size)
        out[0] = MODE_RSA.toByte()
        System.arraycopy(ct, 0, out, 1, ct.size)
        return out
    }

    private fun rsaDecrypt(payload: ByteArray): ByteArray? {
        val key = rsaKey() ?: return null
        val c = Cipher.getInstance("RSA/ECB/PKCS1Padding")
        c.init(Cipher.DECRYPT_MODE, key.private)
        return c.doFinal(payload, 1, payload.size - 1)
    }

    @Suppress("DEPRECATION")
    private fun rsaKey(): java.security.KeyPair? {
        (load().getEntry(RSA_ALIAS, null) as? KeyStore.PrivateKeyEntry)?.let { return java.security.KeyPair(it.certificate.publicKey, it.privateKey) }
        return try {
            val gen = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, ANDROID_KEYSTORE)
            val spec: AlgorithmParameterSpec = if (Build.VERSION.SDK_INT >= 23) {
                KeyGenParameterSpec.Builder(RSA_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_ECB)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1)
                    .setKeySize(2048)
                    .build()
            } else {
                val start = Date()
                KeyPairGeneratorSpec.Builder(ctx)
                    .setAlias(RSA_ALIAS)
                    .setSubject(X500Principal("CN=PocketMedia"))
                    .setSerialNumber(BigInteger.ONE)
                    .setStartDate(start)
                    .setEndDate(Date(start.time + THIRTY_YEARS_MS))
                    .setKeySize(2048)
                    .build()
            }
            gen.initialize(spec)
            gen.generateKeyPair()
        } catch (e: Exception) {
            DiagLog.add("SECRETS: could not create an RSA keystore key: $e")
            null
        }
    }

    private fun load(): KeyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val AES_ALIAS = "pocketmedia-secrets-aes-v1"
        private const val RSA_ALIAS = "pocketmedia-secrets-rsa-v1"
        private const val MODE_AES = 1
        private const val MODE_RSA = 2
        private const val GCM_IV_BYTES = 12
        private const val GCM_TAG_BITS = 128
        private const val THIRTY_YEARS_MS = 30L * 365 * 24 * 60 * 60 * 1000
    }
}

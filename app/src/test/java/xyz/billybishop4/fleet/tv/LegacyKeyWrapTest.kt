package xyz.billybishop4.fleet.tv

import java.security.KeyPairGenerator
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Pre-API 23 keystore pattern (Fire OS 5): an RSA keypair wraps the
 * random AES-256 key that encrypts the provider/addon blobs. The
 * wrap/unwrap helpers are pure JCA, so the round-trip — and that the
 * unwrapped key drives the exact AES/GCM blob format Store uses —
 * is provable on the JVM. On-device, the RSA private key lives in
 * AndroidKeyStore and never leaves it.
 */
class LegacyKeyWrapTest {
    @Test
    fun wrappedAesKeyRoundTrips() {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val raw = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val wrapped = wrapAesKey(pair.public, raw)
        assertArrayEquals(raw, unwrapAesKey(pair.private, wrapped))
    }

    @Test
    fun unwrappedKeyDrivesStoreBlobFormat() {
        val pair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val raw = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val key = SecretKeySpec(unwrapAesKey(pair.private, wrapAesKey(pair.public, raw)), "AES")
        val plaintext = "[{\"id\":\"synthetic\"}]".toByteArray(Charsets.UTF_8)
        val encrypt = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key) }
        val iv = encrypt.iv
        val ciphertext = encrypt.doFinal(plaintext)
        val decrypt = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        }
        assertEquals(String(plaintext, Charsets.UTF_8), String(decrypt.doFinal(ciphertext), Charsets.UTF_8))
    }
}

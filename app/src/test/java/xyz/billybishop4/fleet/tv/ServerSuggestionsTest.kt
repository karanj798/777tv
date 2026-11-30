package xyz.billybishop4.fleet.tv

import java.security.MessageDigest
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The known-server suggestions are encrypted at rest in the source (see
 * ServerSuggestions.kt): the labels and portal addresses must never
 * appear in plaintext in this repository, so these tests pin the
 * decrypted values by SHA-256 digest, never by literal — the same
 * treatment the private stream endpoint gets in AddonClientTest. The
 * decryption exercised here is the production path.
 */
class ServerSuggestionsTest {
    private fun sha256(value: String): String =
        MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 255) }

    // (label digest, URL digest) per suggestion, in display order.
    private val pins = listOf(
        "94242fa0458503252484dce2e42de41cce3835737860c7f881e031dc29613c7a" to
            "de3e30416270842d9ffc87eb6a41699228c42608b10d6032e49f4fd974f23d9c",
        "7ec78c6e2f6a35df655da539288f6301e784ef798928d1abfa3cd276480e154f" to
            "8d3ea741e726a90b9b1d1a653b68f74d91520b6b9574ac6f0dfdf963dd528aad",
        "09af8d40183fb994e91c93b33304968a686ebf8840743de01e2b8b5d5d78342c" to
            "99dfd18e276b222a3e20bef1852d023d84ce3fd94310fce1c5b686fcfd2c746f",
        "ca5be9202003d3f06ed1900a8495d7cd860af8607736c0f625a0f19085680ecc" to
            "5effc290875e5f6f362de61f31c4aa6a03cc45af7002feb52b1eaec3a4464570",
    )

    @Test fun `there are exactly four suggestions and every decrypted value matches its digest`() {
        val suggestions = serverSuggestions()
        assertEquals(pins.size, suggestions.size)
        suggestions.forEachIndexed { index, suggestion ->
            assertEquals("label $index", pins[index].first, sha256(suggestion.label))
            assertEquals("url $index", pins[index].second, sha256(suggestion.url))
        }
    }

    @Test fun `decrypted suggestions are well-formed`() {
        val suggestions = serverSuggestions()
        assertTrue(suggestions.all { it.label.isNotBlank() })
        assertEquals(suggestions.size, suggestions.map { it.label }.toSet().size)
        assertEquals(suggestions.size, suggestions.map { it.url }.toSet().size)
        for (suggestion in suggestions) {
            // A bare HTTPS origin: discovery resolves the portal path from it.
            val uri = java.net.URI(suggestion.url)
            assertEquals("https", uri.scheme)
            assertTrue(!uri.host.isNullOrBlank())
            assertTrue(uri.rawPath.isNullOrEmpty() || uri.rawPath == "/")
            // The decrypted address must satisfy the form's own validation.
            portalAddress(suggestion.url)
        }
    }

    @Test fun `manual PBKDF2 matches the JCE factory implementation`() {
        val password = "fleet-test".toCharArray()
        val salt = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16)
        val manual = pbkdf2HmacSha256(password, salt, 4096, 256)
        val jce = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(PBEKeySpec(password, salt, 4096, 256)).encoded
        assertTrue(manual.contentEquals(jce))
    }
}

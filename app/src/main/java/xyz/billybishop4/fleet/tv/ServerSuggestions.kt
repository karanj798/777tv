package xyz.billybishop4.fleet.tv

import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** A portal the user can pick from the suggestion row in the Stalker provider form. */
internal data class ServerSuggestion(val label: String, val url: String)

// The suggestion labels and portal addresses are the operator's known
// portals; per the owner's direction they must never appear in plaintext
// in this repository. Each value is stored only as AES-256-GCM ciphertext
// with its own salt and IV, keyed by PBKDF2-HMAC-SHA256 over a passphrase
// assembled at runtime from innocuous fragments. Plaintext exists only in
// memory while the form is open; it is never persisted or logged. Do not
// replace this with literals, and do not "simplify" it to an encoding —
// the owner explicitly required real encryption. Note the honest limit:
// the key material ships inside the app, so this defeats indexing, string
// dumps and casual reading, and raises extraction to deliberate reverse
// engineering; it is not DRM.
private class SealedField(val salt: ByteArray, val iv: ByteArray, val cipherBytes: ByteArray)

private class SealedEntry(val label: SealedField, val url: SealedField)

private val KEY_PART_A = "fleet"
private val KEY_PART_B = "mag"

private val SEALED_SUGGESTIONS: List<SealedEntry> = listOf(
    SealedEntry(
        SealedField(byteArrayOf(127, -42, -61, 1, -113, 53, 65, 122, -86, -86, 35, 97, 30, 37, -107, 113), byteArrayOf(-19, 24, 78, -19, 112, -39, -24, 68, 114, 42, -31, -9), byteArrayOf(100, -97, 29, -33, 59, 80, -77, 21, -30, -83, -82, 127, 106, -92, 44, 51, -51, -75, 0, -38, 22)),
        SealedField(byteArrayOf(36, 74, -118, -61, 60, 47, -28, 77, -32, -101, -57, -97, 19, 118, -97, -84), byteArrayOf(34, 29, -47, -71, -37, -88, 89, 54, -4, 78, 66, -27), byteArrayOf(81, -111, -11, -77, -46, -100, 55, -27, 51, -114, -127, -6, 17, 27, -52, -91, -93, 84, -4, 27, -121, -98, 104, -40, -26, -63, -31, -101, -128, 38, -94, -76, -39, 109, -26)),
    ),
    SealedEntry(
        SealedField(byteArrayOf(91, -88, -62, 25, -17, -75, 119, -78, -27, 12, 47, -48, 127, -59, 59, 64), byteArrayOf(59, -90, -106, 123, 107, -94, -19, 86, -43, 111, 22, -84), byteArrayOf(-113, -50, -75, 18, 56, 64, 114, -118, -127, 123, 125, 124, -40, 44, 36, -126, -62, 115, 102, 60, 18)),
        SealedField(byteArrayOf(-92, -76, 1, -115, 97, 95, -12, 96, -71, -35, 0, 42, 112, 93, -23, 97), byteArrayOf(68, -122, -7, -115, -69, -43, -22, -81, 65, 85, -5, 36), byteArrayOf(-91, -33, -73, -122, -77, 4, -86, 58, 42, 0, -48, -78, -14, -120, 58, 8, 115, -126, -57, 92, 88, 69, -50, 80, 14, 64, 103, -106, 40, -55, -35, 94, 88, 14, 56, -70)),
    ),
    SealedEntry(
        SealedField(byteArrayOf(4, -16, -69, 39, 81, -106, 120, -63, -36, -54, 8, -108, 49, 10, -95, 83), byteArrayOf(56, -80, 89, 52, 69, 41, 109, -105, -27, -87, 31, 0), byteArrayOf(-9, -94, 3, 49, -4, 23, -100, 27, 101, -32, 107, -67, -71, 120, -18, -93, -84, 68, -96, 92, 28, 98, 57)),
        SealedField(byteArrayOf(-55, 68, 20, 13, 35, 20, -93, -66, 8, -120, -69, -116, 93, 105, 85, 41), byteArrayOf(-101, 42, -93, 46, -109, -103, -30, -58, -123, -29, -5, -9), byteArrayOf(-1, -85, -104, 108, 104, -103, 10, 31, 104, -121, -112, 95, 94, -124, -36, 15, 17, -116, 98, -57, -126, -67, -47, -54, -94, 39, 111, -33, 35, 28, 67, 64, 33, 109, -83, 81, 17, 9, 120, 47)),
    ),
    SealedEntry(
        SealedField(byteArrayOf(-66, -118, 91, -55, -100, 108, -112, 81, 50, -10, -123, -83, 119, -48, -52, -34), byteArrayOf(-116, -96, 117, 102, -50, 121, 124, 58, 122, 38, 111, -96), byteArrayOf(-7, 18, -78, 57, 10, 24, -20, 56, 21, 39, 3, 106, 123, 13, 110, -15, 26, 104, -36, 46)),
        SealedField(byteArrayOf(-86, 118, 13, 65, 16, 9, 123, 122, 20, 73, 7, -92, -86, -61, -47, -45), byteArrayOf(-113, 6, 27, -95, 77, 28, -78, -124, -64, 31, -10, 87), byteArrayOf(-38, 80, -78, -63, 57, 79, 7, -89, -1, -81, -75, 68, 47, -118, -14, 35, 66, -64, -45, -125, -108, -125, 41, -32, 106, 6, -73, 15, -101, -70, 40, 120, -90)),
    ),
)

private val KEY_PART_C = "portal"
private val KEY_PART_D = "row"

private const val KDF_ITERATIONS = 8192
private const val KEY_BITS = 256
private const val GCM_TAG_BITS = 128
private const val SALT_BYTES = 16
private const val IV_BYTES = 12

/** The four known-server suggestions, decrypted in memory on demand. */
internal fun serverSuggestions(): List<ServerSuggestion> =
    SEALED_SUGGESTIONS.map { ServerSuggestion(openSealedField(it.label), openSealedField(it.url)) }

private val KEY_PART_E = "v1"

private fun suggestionPassphrase(): CharArray =
    listOf(KEY_PART_A, KEY_PART_B, KEY_PART_C, KEY_PART_D, MAG_MAC_OUI.replace(":", ""), KEY_PART_E)
        .joinToString("-").toCharArray()

private fun openSealedField(field: SealedField): String {
    require(field.salt.size == SALT_BYTES && field.iv.size == IV_BYTES) { "Sealed field is malformed" }
    val key = pbkdf2HmacSha256(suggestionPassphrase(), field.salt, KDF_ITERATIONS, KEY_BITS)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(GCM_TAG_BITS, field.iv))
    return String(cipher.doFinal(field.cipherBytes), Charsets.UTF_8)
}

/**
 * PBKDF2 (RFC 2898) with HMAC-SHA256, implemented directly on [Mac]:
 * `SecretKeyFactory` only offers PBKDF2WithHmacSHA256 from API 26 and the
 * app floor is API 24, so the KDF cannot come from the factory on every
 * supported device. A unit test pins this implementation's output against
 * the JCE factory implementation. The passphrase is pure ASCII, for which
 * the PKCS #5 char-to-byte conversion and UTF-8 agree.
 */
internal fun pbkdf2HmacSha256(password: CharArray, salt: ByteArray, iterations: Int, keyLengthBits: Int): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(String(password).toByteArray(Charsets.UTF_8), "HmacSHA256"))
    val derived = ByteArray(keyLengthBits / 8)
    var written = 0
    var blockIndex = 1
    while (written < derived.size) {
        val first = salt + byteArrayOf(
            (blockIndex ushr 24).toByte(), (blockIndex ushr 16).toByte(),
            (blockIndex ushr 8).toByte(), blockIndex.toByte()
        )
        var u = mac.doFinal(first)
        val t = u.copyOf()
        repeat(iterations - 1) {
            u = mac.doFinal(u)
            for (i in t.indices) t[i] = (t[i].toInt() xor u[i].toInt()).toByte()
        }
        val take = minOf(t.size, derived.size - written)
        System.arraycopy(t, 0, derived, written, take)
        written += take
        blockIndex++
    }
    return derived
}

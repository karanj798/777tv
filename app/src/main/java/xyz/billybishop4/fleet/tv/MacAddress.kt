package xyz.billybishop4.fleet.tv

import java.security.SecureRandom

/** The MAG/Infomir OUI every generated MAC address starts with. */
internal const val MAG_MAC_OUI = "00:1A:79"

internal object MacAddresses {
    /** Randomness source for generation: fills the given array with random bytes. */
    fun interface ByteSource {
        fun fill(bytes: ByteArray)
    }

    private val secureRandom = SecureRandom()

    /** Production byte source, backed by [SecureRandom]. */
    val secureSource = ByteSource { bytes -> secureRandom.nextBytes(bytes) }

    /**
     * A random MAC address under the MAG OUI, formatted uppercase and
     * colon-separated (`00:1A:79:XX:XX:XX`). Candidates colliding with
     * [taken] (compared via [normalizedMac], so spelling variants count)
     * are re-rolled, bounded at [MAX_ATTEMPTS]; the provider form's
     * duplicate guard at save time remains the backstop for the
     * pathological last case.
     */
    fun randomMacAddress(source: ByteSource, taken: Set<String> = emptySet()): String {
        val avoid = taken.mapTo(HashSet()) { normalizedMac(it) }
        var candidate = draw(source)
        var attempts = 1
        while (normalizedMac(candidate) in avoid && attempts < MAX_ATTEMPTS) {
            candidate = draw(source)
            attempts++
        }
        return candidate
    }

    private fun draw(source: ByteSource): String {
        val tail = ByteArray(3).also { source.fill(it) }
        return (MAG_MAC_OUI.split(":") + tail.map { "%02X".format(it.toInt() and 0xFF) }).joinToString(":")
    }

    private const val MAX_ATTEMPTS = 100
}

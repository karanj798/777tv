package xyz.billybishop4.fleet.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure-logic tests for the MAC address generator behind the provider
 * form's Generate button. Byte sources are scripted or seeded; no
 * randomness is left unexamined and no portal is contacted.
 */
class MacAddressTest {
    private val format = Regex("^00:1A:79(:[0-9A-F]{2}){3}$")

    private fun seeded(seed: Long): MacAddresses.ByteSource {
        val random = java.util.Random(seed)
        return MacAddresses.ByteSource { bytes -> random.nextBytes(bytes) }
    }

    @Test fun `generated addresses carry the MAG OUI prefix in canonical format`() {
        val source = seeded(42)
        repeat(200) {
            val mac = MacAddresses.randomMacAddress(source)
            assertTrue("bad format: $mac", format.matches(mac))
            assertTrue(mac.startsWith("$MAG_MAC_OUI:"))
        }
    }

    @Test fun `seeded generations are distinct`() {
        val source = seeded(7)
        val drawn = (1..200).map { MacAddresses.randomMacAddress(source) }
        assertEquals(drawn.size, drawn.toSet().size)
    }

    @Test fun `a colliding draw is re-rolled to the next candidate`() {
        // First draw spells the taken MAC, second draw is fresh. The taken
        // set is spelled with dashes and lowercase on purpose: collision
        // matching is normalization-insensitive.
        val script = listOf(
            byteArrayOf(0x11, 0x22, 0x33),
            byteArrayOf(0x44, 0x55, 0x66),
        )
        var calls = 0
        val source = MacAddresses.ByteSource { bytes ->
            val next = script[minOf(calls++, script.lastIndex)]
            System.arraycopy(next, 0, bytes, 0, bytes.size)
        }
        val mac = MacAddresses.randomMacAddress(source, taken = setOf("00-1a-79-11-22-33"))
        assertEquals("00:1A:79:44:55:66", mac)
        assertEquals(2, calls)
    }

    @Test fun `re-rolling is bounded when every draw collides`() {
        var calls = 0
        val source = MacAddresses.ByteSource { bytes ->
            calls++
            bytes.fill(0x2A)
        }
        val mac = MacAddresses.randomMacAddress(source, taken = setOf("00:1A:79:2A:2A:2A"))
        // Bounded loop gives up and returns the colliding candidate; the
        // form's save-time duplicate guard is the documented backstop.
        assertEquals("00:1A:79:2A:2A:2A", mac)
        assertTrue("draws were unbounded: $calls", calls <= 100)
    }

    @Test fun `production byte source produces valid addresses`() {
        repeat(20) {
            assertTrue(format.matches(MacAddresses.randomMacAddress(MacAddresses.secureSource)))
        }
    }
}

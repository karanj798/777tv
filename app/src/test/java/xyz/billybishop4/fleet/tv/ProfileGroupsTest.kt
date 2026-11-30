package xyz.billybishop4.fleet.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure tests for the grouped Manage Profiles assembly: headers in
 * first-appearance group order, accounts in creation order, the
 * per-group active marker, and MAC last-octet hints for same-named
 * accounts. Fixtures are synthetic; no portal is contacted.
 */
class ProfileGroupsTest {
    private fun provider(
        id: String,
        name: String,
        url: String,
        mac: String = "00:1A:79:00:00:0${id.first()}",
        kind: String = "stalker",
    ) = Provider(id, name, url, kind = kind, mac = mac)

    // Two accounts on portal.example (scheme/port differ — one
    // hostname group), one on a subdomain (a different group), one
    // elsewhere.
    private val a1 = provider("a", "Main", "http://portal.example:8080/c/", mac = "00:1A:79:11:22:34")
    private val a2 = provider("b", "Backup", "https://portal.example/stalker_portal/", mac = "00:1A:79:11:22:56")
    private val sub = provider("c", "Sub", "https://tv.portal.example/c/")
    private val other = provider("d", "Other", "https://other.example/c/")

    private fun headers(rows: List<ProfileListRow>) = rows.filterIsInstance<ProfileGroupHeader>()
    private fun accounts(rows: List<ProfileListRow>) = rows.filterIsInstance<ProfileAccountRow>()
    private fun account(rows: List<ProfileListRow>, id: String) = accounts(rows).first { it.provider.id == id }

    @Test fun `groups render under hostname headers in first appearance order`() {
        val rows = assembleProfileList(listOf(a1, a2, sub, other), emptyMap())
        assertEquals(listOf("portal.example", "tv.portal.example", "other.example"), headers(rows).map { it.label })
        assertEquals(listOf("a", "b", "c", "d"), accounts(rows).map { it.provider.id })
        // Structure: header, its accounts, next header, its account…
        assertTrue(rows[0] is ProfileGroupHeader)
        assertEquals("a", (rows[1] as ProfileAccountRow).provider.id)
        assertEquals("b", (rows[2] as ProfileAccountRow).provider.id)
        assertTrue(rows[3] is ProfileGroupHeader)
        assertEquals("c", (rows[4] as ProfileAccountRow).provider.id)
    }

    @Test fun `interleaved input still groups and keeps creation order within a group`() {
        val rows = assembleProfileList(listOf(a1, sub, a2), emptyMap())
        assertEquals(listOf("portal.example", "tv.portal.example"), headers(rows).map { it.label })
        assertEquals(listOf("a", "b", "c"), accounts(rows).map { it.provider.id })
    }

    @Test fun `every profile appears exactly once`() {
        val rows = assembleProfileList(listOf(a1, a2, sub, other), emptyMap())
        assertEquals(4, accounts(rows).size)
        assertEquals(3, headers(rows).size)
        assertEquals(7, rows.size)
    }

    @Test fun `recorded active account is the only one marked in its group`() {
        val rows = assembleProfileList(listOf(a1, a2, sub), mapOf("portal.example" to "b"))
        assertFalse(account(rows, "a").active)
        assertTrue(account(rows, "b").active)
    }

    @Test fun `group with no recorded active marks none`() {
        val rows = assembleProfileList(listOf(a1, a2), emptyMap())
        assertFalse(account(rows, "a").active)
        assertFalse(account(rows, "b").active)
    }

    @Test fun `recorded id outside the group marks none`() {
        val rows = assembleProfileList(listOf(a1, a2), mapOf("portal.example" to "zzz"))
        assertFalse(account(rows, "a").active)
        assertFalse(account(rows, "b").active)
    }

    @Test fun `singleton group sole account is always active`() {
        val rows = assembleProfileList(listOf(sub), emptyMap())
        assertTrue(account(rows, "c").active)
    }

    @Test fun `same named accounts in one group get mac last octet hints`() {
        val first = provider("a", "Portal", "http://portal.example/c/", mac = "00:1A:79:AA:BB:34")
        val second = provider("b", " portal ", "https://portal.example/c/", mac = "00-1a-79-aa-bb-56")
        val rows = assembleProfileList(listOf(first, second), emptyMap())
        assertEquals("MAC ends in 34", account(rows, "a").macHint)
        assertEquals("MAC ends in 56", account(rows, "b").macHint)
    }

    @Test fun `unique names get no hint and same name across groups gets no hint`() {
        val rows = assembleProfileList(listOf(a1, a2, sub), emptyMap())
        assertNull(account(rows, "a").macHint)
        assertNull(account(rows, "b").macHint)
        val twin1 = provider("a", "Same", "http://portal.example/c/")
        val twin2 = provider("c", "Same", "https://tv.portal.example/c/")
        val cross = assembleProfileList(listOf(twin1, twin2), emptyMap())
        assertNull(account(cross, "a").macHint)
        assertNull(account(cross, "c").macHint)
    }

    @Test fun `unparseable mac yields no hint even for duplicate names`() {
        val first = provider("a", "Portal", "http://portal.example/c/", mac = "")
        val second = provider("b", "Portal", "https://portal.example/c/", mac = "00:1A:79:00:00:09")
        val rows = assembleProfileList(listOf(first, second), emptyMap())
        assertNull(account(rows, "a").macHint)
        assertEquals("MAC ends in 09", account(rows, "b").macHint)
    }

    @Test fun `unparseable url is a singleton group headed by the profile name`() {
        val hostless = provider("x", "Local box", "portal")
        val rows = assembleProfileList(listOf(hostless, a1), emptyMap())
        assertEquals(listOf("Local box", "portal.example"), headers(rows).map { it.label })
        assertEquals("provider:x", headers(rows).first().groupKey)
        assertTrue(account(rows, "x").active)
    }

    @Test fun `non stalker profile is grouped and flagged setup required`() {
        val legacy = provider("x", "Legacy", "https://portal.example/c/", kind = "xtream")
        val rows = assembleProfileList(listOf(a1, legacy), emptyMap())
        assertEquals(listOf("portal.example"), headers(rows).map { it.label })
        assertFalse(account(rows, "a").setupRequired)
        assertTrue(account(rows, "x").setupRequired)
    }

    @Test fun `empty input yields an empty list`() {
        assertEquals(emptyList<ProfileListRow>(), assembleProfileList(emptyList(), emptyMap()))
    }
}

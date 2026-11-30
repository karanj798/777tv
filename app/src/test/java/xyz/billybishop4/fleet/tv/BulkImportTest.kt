package xyz.billybishop4.fleet.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure tests for the bulk account import: line parsing, naming, and
 * the FleetModel-level rules that can be exercised without the form —
 * per-line validation through the same [validatedPortal] the
 * single-add form uses, and the duplicate guard applied against
 * existing profiles and earlier lines of the same paste. Fixtures are
 * synthetic; no portal is contacted.
 */
class BulkImportTest {

    @Test fun `parses comma and whitespace separated lines in either order`() {
        val parsed = parseAccountImport(
            """
            http://portal.example/stalker_portal/, 00:1A:79:00:00:01
            00-1A-79-00-00-02 https://other.example/c/
            portal.example:8080 001A79000003
            """.trimIndent())
        assertEquals(emptyList<String>(), parsed.problems)
        assertEquals(
            listOf(
                ImportedAccountDraft(1, "http://portal.example/stalker_portal/", "00:1A:79:00:00:01"),
                ImportedAccountDraft(2, "https://other.example/c/", "00-1A-79-00-00-02"),
                ImportedAccountDraft(3, "http://portal.example:8080", "001A79000003"),
            ),
            parsed.drafts)
    }

    @Test fun `blank and comment lines are skipped silently`() {
        val parsed = parseAccountImport("\n# my accounts\n   \nhttp://h.example, 00:1A:79:00:00:01\n")
        assertEquals(emptyList<String>(), parsed.problems)
        assertEquals(listOf(ImportedAccountDraft(4, "http://h.example", "00:1A:79:00:00:01")), parsed.drafts)
    }

    @Test fun `lines without both halves are reported by line number and import nothing`() {
        val parsed = parseAccountImport(
            """
            http://portal.example/c/
            00:1A:79:00:00:01
            just some words here
            http://ok.example, 00:1A:79:00:00:09
            """.trimIndent())
        assertEquals(listOf(4), parsed.drafts.map { it.line })
        assertEquals(3, parsed.problems.size)
        assertTrue(parsed.problems[0].startsWith("Line 1:"))
        assertTrue(parsed.problems[1].startsWith("Line 2:"))
        assertTrue(parsed.problems[2].startsWith("Line 3:"))
    }

    @Test fun `validated drafts pass through the single-add validation unchanged`() {
        val provider = validatedPortal(Provider("x", "", "http://portal.example/c/", mac = "00-1a-79-00-00-01"))
        assertEquals("00:1A:79:00:00:01", provider.mac)
        assertEquals("portal.example", provider.name) // blank name defaults to the host, as in single-add
    }

    @Test fun `a bad mac and a bad address are rejected per line by validation`() {
        val badMac = runCatching { validatedPortal(Provider("x", "", "http://portal.example/c/", mac = "00:1A:79:00:00")) }.exceptionOrNull()
        assertTrue(badMac is UserMessage)
        val badUrl = runCatching { validatedPortal(Provider("x", "", "not a url", mac = "00:1A:79:00:00:01")) }.exceptionOrNull()
        assertTrue(badUrl is UserMessage)
    }

    @Test fun `duplicates are caught against existing profiles and within the paste`() {
        val existing = Provider("a", "Existing", "http://portal.example:8080/c/", mac = "00:1A:79:00:00:01")
        // Same account via another scheme/port spelling of the same hostname.
        val againstExisting = Provider("n1", "", "https://portal.example/", mac = "00:1A:79:00:00:01")
        assertEquals("a", duplicateAccount(listOf(existing), againstExisting)?.id)
        // Second occurrence inside one paste, against the first accepted line.
        val first = Provider("n2", "", "http://other.example/", mac = "00:1A:79:00:00:02")
        val second = Provider("n3", "", "http://other.example/", mac = "001A79000002")
        assertEquals("n2", duplicateAccount(listOf(existing, first), second)?.id)
        // A different MAC on the same hostname is the multi-account case: allowed.
        val sibling = Provider("n4", "", "http://portal.example/", mac = "00:1A:79:00:00:09")
        assertNull(duplicateAccount(listOf(existing), sibling))
    }

    @Test fun `import names are deterministic and disambiguated`() {
        val taken = mutableSetOf("Existing")
        assertEquals("portal.example · 01", importAccountName("http://portal.example:8080/c/", "00:1A:79:00:00:01", taken))
        assertEquals("portal.example · 01 (2)", importAccountName("https://portal.example/", "00-1a-79-00-00-01", taken))
        assertEquals("other.example · FF", importAccountName("http://other.example/", "00:1A:79:00:00:FF", taken))
    }

    @Test fun `importLine accepts a valid line and names it deterministically`() {
        val taken = mutableSetOf<String>()
        val outcome = importLine(ImportedAccountDraft(1, "http://portal.example:8080/c/", "00:1A:79:00:00:01"), emptyList(), taken, "n1")
        val accepted = outcome as ImportLineOutcome.Accepted
        assertEquals("portal.example · 01", accepted.provider.name)
        assertEquals("00:1A:79:00:00:01", accepted.provider.mac)
    }

    @Test fun `importLine rejects a duplicate naming the existing profile`() {
        val existing = Provider("a", "Living room", "http://portal.example:8080/c/", mac = "00:1A:79:00:00:01")
        val outcome = importLine(ImportedAccountDraft(7, "https://portal.example/", "001A79000001"), listOf(existing), mutableSetOf(), "n1")
        val rejected = outcome as ImportLineOutcome.Rejected
        assertTrue(rejected.problem.startsWith("Line 7:"))
        assertTrue(rejected.problem.contains("Living room"))
    }

    @Test fun `importLine never throws on a hostile line`() {
        // A malformed-escape URL and other validation failures must come
        // back as rejections, so one bad line can never abort the import.
        val hostile = importLine(ImportedAccountDraft(3, "http://portal.example/%zz", "00:1A:79:00:00:01"), emptyList(), mutableSetOf(), "n1")
        assertTrue(hostile is ImportLineOutcome.Rejected)
        assertTrue((hostile as ImportLineOutcome.Rejected).problem.startsWith("Line 3:"))
        val badMac = importLine(ImportedAccountDraft(4, "http://portal.example/", "00:1A:79:00:00"), emptyList(), mutableSetOf(), "n2")
        assertTrue(badMac is ImportLineOutcome.Rejected)
    }

    @Test fun `a rejected line does not burn an import name suffix`() {
        val existing = Provider("a", "Existing", "http://portal.example/", mac = "00:1A:79:00:00:01")
        val taken = mutableSetOf("Existing")
        // Line 1 duplicates the existing profile and is rejected…
        val first = importLine(ImportedAccountDraft(1, "http://portal.example/", "00:1A:79:00:00:01"), listOf(existing), taken, "n1")
        assertTrue(first is ImportLineOutcome.Rejected)
        // …so line 2 — a different account on the same host whose MAC
        // shares the last octet — takes the plain base name rather than
        // a spurious " (2)" for a name nobody holds.
        val second = importLine(ImportedAccountDraft(2, "http://portal.example/", "00:1A:79:11:11:01"), listOf(existing), taken, "n2")
        assertEquals("portal.example · 01", (second as ImportLineOutcome.Accepted).provider.name)
    }

    @Test fun `a mixed paste yields every valid draft and every problem`() {
        val parsed = parseAccountImport(
            """
            http://a.example, 00:1A:79:00:00:01
            garbage line
            http://b.example, 00:1A:79:00:00:02
            """.trimIndent())
        assertEquals(listOf(1, 3), parsed.drafts.map { it.line })
        assertEquals(1, parsed.problems.size)
        assertTrue(parsed.problems.single().startsWith("Line 2:"))
    }
}

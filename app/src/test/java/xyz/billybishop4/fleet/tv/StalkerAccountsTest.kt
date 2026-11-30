package xyz.billybishop4.fleet.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure-logic tests for host grouping, LFU selection and the active
 * account, over an in-memory [ActiveAccountStore]. Fixtures are
 * synthetic; no portal is contacted.
 */
class StalkerAccountsTest {
    private class AccountsMemoryStore : ActiveAccountStore {
        var active: Map<String, String> = emptyMap()
        var usageMap: Map<String, AccountUsage> = emptyMap()
        override fun activeByHost(): Map<String, String> = active
        override fun setActiveByHost(value: Map<String, String>) { active = value }
        override fun usage(): Map<String, AccountUsage> = usageMap
        override fun setUsage(value: Map<String, AccountUsage>) { usageMap = value }
    }

    // Each fixture account carries its own MAC (as real same-host
    // accounts do); grouping tests that need a shared MAC pass one
    // explicitly.
    private fun provider(id: String, url: String, mac: String = "00:1A:79:00:00:0${id.first()}") = Provider(id, id, url, mac = mac)

    private fun accounts(store: AccountsMemoryStore, now: () -> Long = { 1_000L }) = StalkerAccounts(store, nowMs = now)

    @Test fun `group key is the lowercase hostname only`() {
        assertEquals("portal.example", portalGroupKey("http://portal.example/stalker_portal/c/"))
        assertEquals("portal.example", portalGroupKey("HTTP://Portal.Example"))
        assertEquals("portal.example", portalGroupKey("https://portal.example/c/"))
        assertEquals("portal.example", portalGroupKey("http://portal.example:8080/c/"))
        assertEquals("portal.example", portalGroupKey("https://portal.example:8080/c/"))
        assertEquals("192.0.2.10", portalGroupKey("http://192.0.2.10:8080/c/"))
        assertEquals("z.example", portalGroupKey("https://z.example/"))
        assertNull(portalGroupKey("portal"))
        assertNull(portalGroupKey("not a url"))
    }

    @Test fun `scheme port and path are ignored by grouping`() {
        val store = AccountsMemoryStore()
        val http = provider("a", "http://portal.example:8080/c/")
        val https = provider("b", "https://portal.example:8080/c/")
        val bare = provider("c", "https://portal.example")
        val accounts = accounts(store)
        val all = listOf(http, https, bare)
        assertEquals(listOf("a", "b", "c"), accounts.groupFor(all, http).map { it.id })
        assertEquals(listOf("a", "b", "c"), accounts.groupFor(all, https).map { it.id })
        assertEquals(1, accounts.groups(all).size)
    }

    @Test fun `bare domain and fuller path group together`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "http://portal.example")
        val b = provider("b", "http://portal.example/stalker_portal/c/")
        val accounts = accounts(store)
        assertEquals(listOf("a", "b"), accounts.groupFor(listOf(a, b), a).map { it.id })
        assertEquals(listOf("a", "b"), accounts.groupFor(listOf(a, b), b).map { it.id })
        assertEquals(1, accounts.groups(listOf(a, b)).size)
    }

    @Test fun `subdomains are never aggregated`() {
        val store = AccountsMemoryStore()
        val z = provider("a", "https://z.example.me/")
        val tv = provider("b", "https://tv.example.me/")
        val apex = provider("c", "https://example.me/")
        val accounts = accounts(store)
        val all = listOf(z, tv, apex)
        assertEquals(listOf("a"), accounts.groupFor(all, z).map { it.id })
        assertEquals(listOf("b"), accounts.groupFor(all, tv).map { it.id })
        assertEquals(listOf("c"), accounts.groupFor(all, apex).map { it.id })
        assertEquals(3, accounts.groups(all).size)
    }

    @Test fun `unparseable url is a singleton even beside another unparseable one`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "portal")
        val b = provider("b", "portal")
        val accounts = accounts(store)
        assertEquals(listOf("a"), accounts.groupFor(listOf(a, b), a).map { it.id })
        assertEquals(listOf("b"), accounts.groupFor(listOf(a, b), b).map { it.id })
        assertEquals(2, accounts.groups(listOf(a, b)).size)
    }

    @Test fun `startup bootstraps a group with no recorded active to its earliest created profile regardless of usage`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://portal.example/c/")
        val c = provider("c", "http://portal.example/c/")
        // Usage would LFU-pick b; the bootstrap ignores usage entirely.
        store.usageMap = mapOf("a" to AccountUsage(10, 100), "b" to AccountUsage(2, 900), "c" to AccountUsage(5, 500))
        val accounts = accounts(store)
        accounts.ensureStartupActive(listOf(a, b, c))
        assertEquals("a", store.active["portal.example"])
        assertEquals("a", accounts.activeFor(listOf(a, b, c), a).id)
    }

    @Test fun `startup with no stats bootstraps to the first sibling`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://portal.example/c/")
        accounts(store).ensureStartupActive(listOf(a, b))
        assertEquals("a", store.active["portal.example"])
    }

    @Test fun `startup keeps a failover pick from a previous session (sticky across restarts)`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://portal.example/c/")
        // Last session failed over to b and recorded it active; the new
        // launch starts on b — state is sticky, there is no home
        // account to bounce back to.
        store.active = mapOf("portal.example" to "b")
        val accounts = accounts(store)
        accounts.ensureStartupActive(listOf(a, b))
        assertEquals("b", store.active["portal.example"])
        assertEquals("b", accounts.activeFor(listOf(a, b), a).id)
    }

    @Test fun `upgrade seeding records the legacy default for a group with no recorded active`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://portal.example/c/")
        // a is earlier; the previous build's stored default (b) seeds
        // the group so the first launch of the new build matches it.
        accounts(store).seedActiveFromLegacyDefault(listOf(a, b), legacyDefaultId = "b")
        assertEquals("b", store.active["portal.example"])
    }

    @Test fun `upgrade seeding never overwrites a recorded active`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://portal.example/c/")
        val c = provider("c", "http://portal.example/c/")
        // b is already the recorded active (a failover winner); the
        // legacy default (c) must not displace it.
        store.active = mapOf("portal.example" to "b")
        accounts(store).seedActiveFromLegacyDefault(listOf(a, b, c), legacyDefaultId = "c")
        assertEquals("b", store.active["portal.example"])
    }

    @Test fun `upgrade seeding replaces a stale recorded id with the legacy default`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://portal.example/c/")
        // The active map holds an id whose profile was deleted before
        // the upgrade: stale, not an active account — the group seeds
        // from the legacy default exactly like an unrecorded group.
        store.active = mapOf("portal.example" to "gone")
        accounts(store).seedActiveFromLegacyDefault(listOf(a, b), legacyDefaultId = "b")
        assertEquals("b", store.active["portal.example"])
    }

    @Test fun `upgrade seeding falls back to the earliest created when the legacy default is not in the group`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://portal.example/c/")
        // The legacy default names a profile of another host (or one
        // since deleted); the group seeds to its earliest member.
        accounts(store).seedActiveFromLegacyDefault(listOf(a, b), legacyDefaultId = "gone")
        assertEquals("a", store.active["portal.example"])
        // No legacy default at all seeds the same way.
        val fresh = AccountsMemoryStore()
        accounts(fresh).seedActiveFromLegacyDefault(listOf(a, b), legacyDefaultId = null)
        assertEquals("a", fresh.active["portal.example"])
    }

    @Test fun `failover order is ascending usage with the most used last`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://portal.example/c/")
        val c = provider("c", "http://portal.example/c/")
        store.usageMap = mapOf("a" to AccountUsage(5, 100), "b" to AccountUsage(9, 100), "c" to AccountUsage(1, 100))
        val accounts = accounts(store)
        // No recorded active: the bootstrap pick (a, earliest created) is the
        // incumbent and leads; the remaining siblings follow in ascending
        // usage, most-used (b) last.
        assertEquals(listOf("a", "c", "b"), accounts.failoverOrder(listOf(a, b, c), a).map { it.id })
        // A recorded active leads regardless of its count; the rest stay in LFU order.
        store.active = mapOf("portal.example" to "a")
        assertEquals(listOf("a", "c", "b"), accounts.failoverOrder(listOf(a, b, c), b).map { it.id })
    }

    @Test fun `explicit selection makes that profile active regardless of counts`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://portal.example/c/")
        store.usageMap = mapOf("a" to AccountUsage(0, 0), "b" to AccountUsage(99, 100))
        val accounts = accounts(store)
        accounts.markActive(b)
        assertEquals("b", accounts.activeFor(listOf(a, b), a).id)
        assertEquals("b", accounts.failoverOrder(listOf(a, b), a).first().id)
    }

    @Test fun `a recorded active that left the group falls back to the earliest created profile`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://portal.example/c/")
        store.active = mapOf("portal.example" to "gone")
        // b is the least used; resolution still falls back to the
        // bootstrap pick (a, earliest created), never to usage.
        store.usageMap = mapOf("a" to AccountUsage(7, 100), "b" to AccountUsage(1, 100))
        assertEquals("a", accounts(store).activeFor(listOf(a, b), a).id)
    }

    @Test fun `deleting the recorded active bootstraps the group to the earliest remaining profile`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://portal.example/c/")
        val c = provider("c", "http://portal.example/c/")
        // b was the recorded active and has been deleted (the model
        // also scrubs the entry on deletion; a stale entry resolves
        // the same way). The group bootstraps to a — nothing dangles.
        store.active = mapOf("portal.example" to "b")
        val accounts = accounts(store)
        accounts.ensureStartupActive(listOf(a, c))
        assertEquals("a", store.active["portal.example"])
        assertEquals("a", accounts.activeFor(listOf(a, c), c).id)
    }

    // ---- Shell section entry (current profile, no default) ----

    @Test fun `entry profile is the current profile when it still exists`() {
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://other.example/c/")
        assertEquals("b", resolveEntryProfile(listOf(a, b), currentId = "b")?.id)
        assertEquals("a", resolveEntryProfile(listOf(a, b), currentId = "a")?.id)
    }

    @Test fun `entry profile bootstraps to the first stalker profile when current is missing or deleted`() {
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://other.example/c/")
        assertEquals("a", resolveEntryProfile(listOf(a, b), currentId = null)?.id)
        assertEquals("a", resolveEntryProfile(listOf(a, b), currentId = "")?.id)
        assertEquals("a", resolveEntryProfile(listOf(a, b), currentId = "deleted")?.id)
    }

    @Test fun `entry profile skips non-stalker profiles and is null without any stalker profile`() {
        val xtream = provider("x", "http://portal.example/c/").copy(kind = "xtream")
        val a = provider("a", "http://portal.example/c/")
        // A non-stalker id recorded as current never resolves to it.
        assertEquals("a", resolveEntryProfile(listOf(xtream, a), currentId = "x")?.id)
        assertNull(resolveEntryProfile(listOf(xtream), currentId = "x"))
        assertNull(resolveEntryProfile(emptyList(), currentId = null))
    }

    // ---- Cooldown (round 2) ----

    private val hourMs = 60L * 60 * 1000

    @Test fun `startup bootstrap ignores cooldown when no active is recorded`() {
        val store = AccountsMemoryStore()
        val now = 100 * hourMs
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://portal.example/c/")
        // a is the earliest created and the least used, but failed 1h ago
        // (cooling); b is the most used and healthy.
        store.usageMap = mapOf("a" to AccountUsage(0, 0, now - hourMs), "b" to AccountUsage(10, 500))
        val accounts = accounts(store, now = { now })
        // Failover candidate order still deprioritizes the cooling account…
        assertEquals(listOf("b", "a"), accounts.selectionOrder(listOf(a, b)).map { it.id })
        // …but the startup bootstrap never consults cooldown either:
        // with nothing recorded, the earliest-created profile starts.
        accounts.ensureStartupActive(listOf(a, b))
        assertEquals("a", store.active["portal.example"])
    }

    @Test fun `a recorded active inside its cooldown still starts active`() {
        val store = AccountsMemoryStore()
        val now = 100 * hourMs
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://portal.example/c/")
        // b is the recorded active and failed 1h ago (cooling); a is
        // healthy. Stickiness wins: startup keeps b, and only b's
        // first operation error would begin selection.
        store.active = mapOf("portal.example" to "b")
        store.usageMap = mapOf("a" to AccountUsage(10, 500), "b" to AccountUsage(0, 0, now - hourMs))
        val accounts = accounts(store, now = { now })
        accounts.ensureStartupActive(listOf(a, b))
        assertEquals("b", store.active["portal.example"])
    }

    @Test fun `a failure exactly at the cooldown boundary is no longer cooling`() {
        val store = AccountsMemoryStore()
        val now = 100 * hourMs
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://portal.example/c/")
        // a failed exactly COOLDOWN_MS ago: the boundary itself is eligible.
        store.usageMap = mapOf("a" to AccountUsage(0, 0, now - StalkerAccounts.COOLDOWN_MS), "b" to AccountUsage(10, 500))
        val accounts = accounts(store, now = { now })
        assertEquals(listOf("a", "b"), accounts.selectionOrder(listOf(a, b)).map { it.id })
        accounts.ensureStartupActive(listOf(a, b))
        assertEquals("a", store.active["portal.example"])
    }

    @Test fun `a failure thirteen hours old is eligible again`() {
        val store = AccountsMemoryStore()
        val now = 100 * hourMs
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://portal.example/c/")
        store.usageMap = mapOf("a" to AccountUsage(0, 0, now - 13 * hourMs), "b" to AccountUsage(10, 500))
        val accounts = accounts(store, now = { now })
        assertEquals(listOf("a", "b"), accounts.selectionOrder(listOf(a, b)).map { it.id })
        accounts.ensureStartupActive(listOf(a, b))
        assertEquals("a", store.active["portal.example"])
    }

    @Test fun `when every sibling is cooling the failover order still leads with the lfu head and startup still bootstraps by stored order`() {
        val store = AccountsMemoryStore()
        val now = 100 * hourMs
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://portal.example/c/")
        store.usageMap = mapOf("a" to AccountUsage(5, 100, now - hourMs), "b" to AccountUsage(2, 100, now - 2 * hourMs))
        val accounts = accounts(store, now = { now })
        assertEquals(listOf("b", "a"), accounts.selectionOrder(listOf(a, b)).map { it.id })
        accounts.ensureStartupActive(listOf(a, b))
        assertEquals("a", store.active["portal.example"])
        // The no-recorded-active fallback is the bootstrap pick
        // (earliest created), not the LFU head.
        store.active = emptyMap()
        assertEquals("a", accounts.activeFor(listOf(a, b), a).id)
    }

    @Test fun `failover order places a cooling sibling after the healthy ones`() {
        val store = AccountsMemoryStore()
        val now = 100 * hourMs
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://portal.example/c/")
        val c = provider("c", "http://portal.example/c/")
        store.active = mapOf("portal.example" to "a")
        // b is the least used but cooling; c is healthy and most used.
        store.usageMap = mapOf("a" to AccountUsage(1, 100), "b" to AccountUsage(0, 0, now - hourMs), "c" to AccountUsage(9, 100))
        assertEquals(listOf("a", "c", "b"), accounts(store, now = { now }).failoverOrder(listOf(a, b, c), a).map { it.id })
    }

    @Test fun `noteAuthFailure stamps the failure and noteServed clears it`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "http://portal.example/c/")
        val accounts = accounts(store, now = { 7_000L })
        // No prior entry: a zero-count record is created with only the timestamp set.
        accounts.noteAuthFailure(a)
        assertEquals(AccountUsage(0, 0, 7_000L), store.usageMap["a"])
        accounts.noteServed(a)
        assertEquals(AccountUsage(1, 7_000L, 0L), store.usageMap["a"])
    }

    // ---- Duplicate validation (round 2) ----

    @Test fun `duplicate account conflicts on same host and mac with a different id`() {
        val existing = provider("a", "http://portal.example/c/", mac = "00:1A:79:00:00:01")
        val candidate = provider("b", "http://portal.example/stalker_portal/c/", mac = "00:1A:79:00:00:01")
        assertEquals("a", duplicateAccount(listOf(existing), candidate)?.id)
    }

    @Test fun `mac spellings colon dash and bare all conflict with each other`() {
        val spellings = listOf("00:1A:79:00:00:01", "00-1a-79-00-00-01", "001A79000001")
        for (existingMac in spellings) for (candidateMac in spellings) {
            val existing = provider("a", "http://portal.example/c/", mac = existingMac)
            val candidate = provider("b", "http://portal.example/c/", mac = candidateMac)
            assertEquals("a", duplicateAccount(listOf(existing), candidate)?.id)
        }
        assertEquals("001A79000001", normalizedMac("00-1a-79-00-00-01"))
    }

    @Test fun `editing a profile keeping its own host and mac passes`() {
        val existing = provider("a", "http://portal.example/c/", mac = "00:1A:79:00:00:01")
        val edited = existing.copy(name = "Renamed")
        assertNull(duplicateAccount(listOf(existing), edited))
    }

    @Test fun `editing into another profiles host and mac conflicts with it`() {
        val a = provider("a", "http://portal.example/c/", mac = "00:1A:79:00:00:01")
        val b = provider("b", "http://other.example/c/", mac = "00:1A:79:00:00:02")
        val editedB = b.copy(url = a.url, mac = a.mac)
        assertEquals("a", duplicateAccount(listOf(a, b), editedB)?.id)
    }

    @Test fun `a non-stalker candidate never duplicates a stalker profile`() {
        val existing = provider("a", "http://portal.example/c/", mac = "00:1A:79:00:00:01")
        val candidate = provider("b", "http://portal.example/c/", mac = "00:1A:79:00:00:01").copy(kind = "xtream")
        assertNull(duplicateAccount(listOf(existing), candidate))
    }

    @Test fun `a candidate whose url has no host never duplicates`() {
        val existing = provider("a", "http://portal.example/c/", mac = "00:1A:79:00:00:01")
        val candidate = provider("b", "portal", mac = "00:1A:79:00:00:01")
        assertNull(duplicateAccount(listOf(existing), candidate))
    }

    @Test fun `a candidate with an empty mac never duplicates`() {
        val existing = provider("a", "http://portal.example/c/", mac = "00:1A:79:00:00:01")
        val candidate = provider("b", "http://portal.example/c/", mac = "")
        assertNull(duplicateAccount(listOf(existing), candidate))
    }

    @Test fun `same host different mac and same mac different host both pass`() {
        val a = provider("a", "http://portal.example/c/", mac = "00:1A:79:00:00:01")
        val sameHost = provider("b", "http://portal.example/c/", mac = "00:1A:79:00:00:02")
        assertNull(duplicateAccount(listOf(a), sameHost))
        val sameMac = provider("c", "http://other.example/c/", mac = "00:1A:79:00:00:01")
        assertNull(duplicateAccount(listOf(a), sameMac))
        // A sibling subdomain is a different hostname, hence a different provider.
        val subdomain = provider("d", "https://tv.portal.example/c/", mac = "00:1A:79:00:00:01")
        assertNull(duplicateAccount(listOf(a), subdomain))
    }

    @Test fun `same mac on the same hostname conflicts across scheme port and path`() {
        val a = provider("a", "http://portal.example:8080/c/", mac = "00:1A:79:00:00:01")
        val https = provider("b", "https://portal.example/stalker_portal/", mac = "00:1A:79:00:00:01")
        assertEquals("a", duplicateAccount(listOf(a), https)?.id)
        val otherPort = provider("c", "http://portal.example:9090/", mac = "00-1A-79-00-00-01")
        assertEquals("a", duplicateAccount(listOf(a), otherPort)?.id)
    }

    @Test fun `grouping drops a legacy twin mac keeping the first in stored order`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "http://portal.example/c/", mac = "00:1A:79:00:00:01")
        val twin = provider("t", "http://portal.example/c/", mac = "001a79000001")
        val b = provider("b", "http://portal.example/c/", mac = "00:1A:79:00:00:02")
        val accounts = accounts(store)
        val all = listOf(a, twin, b)
        assertEquals(listOf(listOf("a", "b")), accounts.groups(all).map { group -> group.map { it.id } })
        assertEquals(listOf("a", "b"), accounts.groupFor(all, a).map { it.id })
        assertEquals(listOf("a", "b"), accounts.failoverOrder(all, a).map { it.id })
    }

    @Test fun `editing a profile with a different mac resets its usage count and failure stamp`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "http://portal.example/c/", mac = "00:1A:79:00:00:01")
        val accounts = accounts(store)
        repeat(3) { accounts.noteServed(a) }
        accounts.noteAuthFailure(a)
        assertEquals(3L, store.usageMap["a"]?.count)
        assertEquals(1_000L, store.usageMap["a"]?.lastFailureMs)
        accounts.resetIfMacChanged(a, a.copy(mac = "00:1A:79:00:00:99"))
        // The record is gone entirely: no count to inherit, no live cooldown.
        assertNull(store.usageMap["a"])
    }

    @Test fun `editing a profile keeping its mac preserves its usage count and failure stamp`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "http://portal.example/c/", mac = "00:1A:79:00:00:01")
        val accounts = accounts(store)
        repeat(2) { accounts.noteServed(a) }
        accounts.noteAuthFailure(a)
        val before = store.usageMap["a"]
        // A rename with the MAC untouched keeps the record…
        accounts.resetIfMacChanged(a, a.copy(name = "Renamed"))
        assertEquals(before, store.usageMap["a"])
        // …and so does a mere respelling of the same MAC.
        accounts.resetIfMacChanged(a, a.copy(mac = "001a79000001"))
        assertEquals(before, store.usageMap["a"])
    }

    @Test fun `a profile whose mac was reset orders as a fresh account in selection`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "http://portal.example/c/", mac = "00:1A:79:00:00:01")
        val b = provider("b", "http://portal.example/c/", mac = "00:1A:79:00:00:02")
        val accounts = accounts(store)
        repeat(5) { accounts.noteServed(a) }
        repeat(2) { accounts.noteServed(b) }
        // Before the edit, b is the LFU head and a the last resort.
        assertEquals(listOf("b", "a"), accounts.selectionOrder(listOf(a, b)).map { it.id })
        accounts.resetIfMacChanged(a, a.copy(mac = "00:1A:79:00:00:77"))
        // The reset touches only a's record; b keeps its count.
        assertEquals(2L, store.usageMap["b"]?.count)
        // After the reset a counts as never-used: it leads the order.
        assertEquals(listOf("a", "b"), accounts.selectionOrder(listOf(a, b)).map { it.id })
    }

    @Test fun `noteServed increments only the serving profile and refreshes its lastUsed`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://portal.example/c/")
        store.usageMap = mapOf("a" to AccountUsage(2, 100), "b" to AccountUsage(4, 200))
        accounts(store, now = { 999L }).noteServed(a)
        assertEquals(AccountUsage(3, 999), store.usageMap["a"])
        assertEquals(AccountUsage(4, 200), store.usageMap["b"])
        // A profile with no stats starts at one.
        accounts(store, now = { 1_000L }).noteServed(b.copy(id = "fresh"))
        assertEquals(AccountUsage(1, 1_000), store.usageMap["fresh"])
    }
}

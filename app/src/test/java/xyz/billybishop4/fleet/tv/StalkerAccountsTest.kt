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

    private fun provider(id: String, url: String) = Provider(id, id, url, mac = "00:1A:79:00:00:01")

    private fun accounts(store: AccountsMemoryStore, now: () -> Long = { 1_000L }) = StalkerAccounts(store, nowMs = now)

    @Test fun `host key is lowercase scheme plus lowercase host plus effective port`() {
        assertEquals("http://portal.example:80", portalHostKey("http://portal.example/stalker_portal/c/"))
        assertEquals("http://portal.example:80", portalHostKey("HTTP://Portal.Example"))
        assertEquals("https://portal.example:443", portalHostKey("https://portal.example/c/"))
        assertEquals("http://portal.example:8080", portalHostKey("http://portal.example:8080/c/"))
        assertEquals("https://portal.example:8080", portalHostKey("https://portal.example:8080/c/"))
        assertNull(portalHostKey("portal"))
        assertNull(portalHostKey("not a url"))
    }

    @Test fun `http and https on the same explicit port do not group`() {
        val store = AccountsMemoryStore()
        val http = provider("a", "http://portal.example:8080/c/")
        val https = provider("b", "https://portal.example:8080/c/")
        val accounts = accounts(store)
        assertEquals(listOf("a"), accounts.groupFor(listOf(http, https), http).map { it.id })
        assertEquals(listOf("b"), accounts.groupFor(listOf(http, https), https).map { it.id })
        assertEquals(2, accounts.groups(listOf(http, https)).size)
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

    @Test fun `different port or different host do not group`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "http://portal.example/c/")
        val otherPort = provider("b", "http://portal.example:8080/c/")
        val otherHost = provider("c", "http://other.example/c/")
        val https = provider("d", "https://portal.example/c/")
        val accounts = accounts(store)
        val all = listOf(a, otherPort, otherHost, https)
        assertEquals(listOf("a"), accounts.groupFor(all, a).map { it.id })
        assertEquals(listOf("b"), accounts.groupFor(all, otherPort).map { it.id })
        assertEquals(4, accounts.groups(all).size)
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

    @Test fun `cold start pick chooses the least used and skips the most used`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://portal.example/c/")
        val c = provider("c", "http://portal.example/c/")
        store.usageMap = mapOf("a" to AccountUsage(10, 100), "b" to AccountUsage(2, 900), "c" to AccountUsage(5, 500))
        val accounts = accounts(store)
        accounts.rotateForColdStart(listOf(a, b, c))
        assertEquals("b", store.active["http://portal.example:80"])
        assertEquals("b", accounts.activeFor(listOf(a, b, c), a).id)
    }

    @Test fun `cold start with equal counts picks the least recently used`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://portal.example/c/")
        store.usageMap = mapOf("a" to AccountUsage(3, 500), "b" to AccountUsage(3, 100))
        accounts(store).rotateForColdStart(listOf(a, b))
        assertEquals("b", store.active["http://portal.example:80"])
    }

    @Test fun `cold start with no stats picks the first sibling`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://portal.example/c/")
        accounts(store).rotateForColdStart(listOf(a, b))
        assertEquals("a", store.active["http://portal.example:80"])
    }

    @Test fun `failover order is ascending usage with the most used last`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://portal.example/c/")
        val c = provider("c", "http://portal.example/c/")
        store.usageMap = mapOf("a" to AccountUsage(5, 100), "b" to AccountUsage(9, 100), "c" to AccountUsage(1, 100))
        val accounts = accounts(store)
        // No recorded active: the LFU pick (c) leads, then ascending usage, most-used (b) last.
        assertEquals(listOf("c", "a", "b"), accounts.failoverOrder(listOf(a, b, c), a).map { it.id })
        // A recorded active leads regardless of its count; the rest stay in LFU order.
        store.active = mapOf("http://portal.example:80" to "a")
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

    @Test fun `a recorded active that left the group falls back to the lfu pick`() {
        val store = AccountsMemoryStore()
        val a = provider("a", "http://portal.example/c/")
        val b = provider("b", "http://portal.example/c/")
        store.active = mapOf("http://portal.example:80" to "gone")
        store.usageMap = mapOf("a" to AccountUsage(7, 100), "b" to AccountUsage(1, 100))
        assertEquals("b", accounts(store).activeFor(listOf(a, b), a).id)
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

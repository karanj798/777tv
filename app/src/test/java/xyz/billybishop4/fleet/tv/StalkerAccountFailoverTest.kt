package xyz.billybishop4.fleet.tv

import java.io.IOException
import java.net.URLDecoder
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Repository-level failover tests over a per-MAC in-memory portal:
 * behavior is keyed by the MAC in the Cookie header and handshakes are
 * counted per MAC. Repository runs StalkerClient on its real clock, so
 * handshake throttling and the re-auth pause cost a few real ~2 s waits
 * across this suite — the number of handshake-ful accounts per test is
 * kept small. Fixtures are synthetic; no portal is contacted.
 */
class StalkerAccountFailoverTest {
    private enum class Mode { HEALTHY, DENIED, AUTH_FAILED, RATE_LIMITED, NETWORK_DOWN, PROFILE_REJECTED, PROFILE_BLOCKED }

    private class FakePortal : Http() {
        val modes = ConcurrentHashMap<String, Mode>()
        val handshakes = ConcurrentHashMap<String, Int>()
        val handshakeAttempts = ConcurrentHashMap<String, Int>()
        val createLinkCounts = ConcurrentHashMap<String, Int>()
        /** The token the portal currently accepts per MAC: a handshake replaces it, and so does another client's login ([steal]). */
        val validTokens = ConcurrentHashMap<String, String>()

        fun handshakes(mac: String) = handshakes[mac] ?: 0
        fun attempts(mac: String) = handshakeAttempts[mac] ?: 0
        fun createLinks(mac: String) = createLinkCounts[mac] ?: 0

        /** Another client (e.g. StbEmu) logs in on [mac]'s account: the portal now honors its token, not ours. */
        fun steal(mac: String) { validTokens[mac] = "held-by-another-client" }

        override suspend fun text(url: String, method: String, timeout: Int, headers: Map<String, String>): String {
            val params = url.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.associate {
                val parts = it.split('=', limit = 2)
                URLDecoder.decode(parts[0], "UTF-8") to URLDecoder.decode(parts.getOrElse(1) { "" }, "UTF-8")
            }
            val mac = Regex("mac=([^;]+)").find(headers["Cookie"].orEmpty())?.groupValues?.get(1)
                ?.let { URLDecoder.decode(it, "UTF-8") } ?: error("No MAC cookie")
            val mode = modes[mac] ?: Mode.HEALTHY
            if (mode == Mode.NETWORK_DOWN) throw IOException("network down")
            val action = params["action"]
            if (action == "create_link") createLinkCounts.merge(mac, 1, Int::plus)
            if (action == "handshake") {
                handshakeAttempts.merge(mac, 1, Int::plus)
                if (mode == Mode.RATE_LIMITED) throw HttpFailure(429)
                handshakes.merge(mac, 1, Int::plus)
                val token = "token-${handshakes[mac]}"
                validTokens[mac] = token
                return """{"js":{"token":"$token"}}"""
            }
            // Like the real portal's bare-text answers (HTTP 200, not JSON):
            // a denial is final, an authorization failure only heals via
            // the session's single re-authentication.
            if (mode == Mode.DENIED) return "Access denied."
            if (mode == Mode.AUTH_FAILED) return "Authorization failed."
            // One token per account: a data call carrying a superseded
            // token (ours, after another client logged in) is rejected
            // with the same bare-text answer.
            val validToken = validTokens[mac]
            val presented = headers["Authorization"]?.removePrefix("Bearer ")
            if (validToken != null && presented != null && presented != validToken) return "Authorization failed."
            val body = when (action) {
                "get_profile" -> when (mode) {
                    // get_profile answers but rejects the account/device:
                    // a nonzero status, or the blocked flag.
                    Mode.PROFILE_REJECTED -> """{"id":42,"status":1}"""
                    Mode.PROFILE_BLOCKED -> """{"id":42,"status":0,"blocked":1}"""
                    else -> """{"id":42,"status":0}"""
                }
                "get_genres" -> """[{"id":"1","title":"News"}]"""
                "get_all_channels" -> """{"total_items":1,"max_page_items":14,"data":[{"id":"10","name":"Chan","cmd":"http://cdn.example/10.mpg","tv_genre_id":"1","number":"1"}]}"""
                "create_link" -> """{"cmd":"ffmpeg http://cdn.example/10.mpg"}"""
                "get_categories" -> """[{"id":"7","title":"Movies","alias":"movie"}]"""
                else -> throw HttpFailure(404)
            }
            return "{\"js\":$body}"
        }

        override suspend fun finalUrl(url: String, timeout: Int, headers: Map<String, String>): String = url
    }

    private class FailoverMemoryStore : ActiveAccountStore {
        var active: Map<String, String> = emptyMap()
        var usageMap: Map<String, AccountUsage> = emptyMap()
        override fun activeByHost(): Map<String, String> = active
        override fun setActiveByHost(value: Map<String, String>) { active = value }
        override fun usage(): Map<String, AccountUsage> = usageMap
        override fun setUsage(value: Map<String, AccountUsage>) { usageMap = value }
    }

    private fun account(id: String, mac: String, url: String = "http://portal.example/stalker_portal/c/") =
        Provider(id, id, url, mac = mac)

    private fun repository(portal: FakePortal, store: FailoverMemoryStore, providers: List<Provider>): Repository =
        Repository(emptyList(), http = portal, stalkerProviders = { providers }, accounts = StalkerAccounts(store))

    private fun repository(portal: FakePortal, store: FailoverMemoryStore, providers: List<Provider>, cache: StalkerCatalogFileCache): Repository =
        Repository(emptyList(), http = portal, stalkerCatalogCache = cache, stalkerProviders = { providers }, accounts = StalkerAccounts(store))

    private val macA = "00:1A:79:00:00:01"
    private val macB = "00:1A:79:00:00:02"
    private val macC = "00:1A:79:00:00:03"
    private val macD = "00:1A:79:00:00:04"

    @Test fun `denied primary fails over to sibling which becomes active and sticks`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))

        val channels = repo.channels(a)
        assertEquals(listOf("10"), channels.map { it.id })
        assertEquals(1, portal.handshakes(macA))
        assertEquals(1, portal.handshakes(macB))
        assertEquals("b", store.active["portal.example"])
        assertEquals(1L, store.usageMap["b"]?.count)
        // Round 2: the failed account carries a zero-count entry with its failure stamped (cooldown), never a serve credit.
        assertEquals(0L, store.usageMap["a"]?.count)
        assertTrue((store.usageMap["a"]?.lastFailureMs ?: 0) > 0)

        // A later call stays on the sibling: no new handshake anywhere
        // (the sibling's session is reused, the dead account untouched).
        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        assertEquals(1, portal.handshakes(macA))
        assertEquals(1, portal.handshakes(macB))
        assertEquals(2L, store.usageMap["b"]?.count)
    }

    @Test fun `profile rejection fails over to sibling immediately with a failure stamp`() = runBlocking {
        // get_profile status != 0 is denial-class: re-authentication
        // cannot fix a rejected account/device, so selection moves to
        // the sibling after one handshake (no re-auth spent) and the
        // rejected account is stamped into cooldown.
        val portal = FakePortal()
        portal.modes[macA] = Mode.PROFILE_REJECTED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))

        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        assertEquals(1, portal.handshakes(macA))
        assertEquals(1, portal.handshakes(macB))
        assertEquals("b", store.active["portal.example"])
        assertEquals(0L, store.usageMap["a"]?.count)
        assertTrue((store.usageMap["a"]?.lastFailureMs ?: 0) > 0)
    }

    @Test fun `blocked profile fails over to sibling immediately`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.PROFILE_BLOCKED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))

        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        assertEquals(1, portal.handshakes(macA))
        assertEquals("b", store.active["portal.example"])
        assertTrue((store.usageMap["a"]?.lastFailureMs ?: 0) > 0)
    }

    @Test fun `profile rejection on every account surfaces the unchanged rejection message`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.PROFILE_REJECTED
        portal.modes[macB] = Mode.PROFILE_BLOCKED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))

        try { repo.channels(a); fail("Rejected portal accepted") }
        catch (e: UserMessage) {
            // Byte-identical to the plain UserMessage this replaced.
            assertEquals("The portal rejected this account or device. Check your provider's registered MAC and device settings.", e.message)
        }
        assertEquals(1, portal.handshakes(macA))
        assertEquals(1, portal.handshakes(macB))
    }

    @Test fun `auth failure with a sibling switches first without spending the reauth`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.AUTH_FAILED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))

        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        // Switch-first: the primary's token death surfaces after its
        // single establishment handshake — its re-authentication is NOT
        // spent before the sibling takes over (the pre-amendment ladder
        // spent it first and only then failed over: 2 handshakes).
        assertEquals(1, portal.handshakes(macA))
        assertEquals(1, portal.handshakes(macB))
        assertEquals("b", store.active["portal.example"])
        assertEquals(1L, store.usageMap["b"]?.count)
        assertEquals(0L, store.usageMap["a"]?.count)
        assertTrue((store.usageMap["a"]?.lastFailureMs ?: 0) > 0)
    }

    @Test fun `failover tries the less used sibling before the most used`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB); val c = account("c", macC)
        store.active = mapOf("portal.example" to "a")
        store.usageMap = mapOf("a" to AccountUsage(1, 100), "b" to AccountUsage(9, 100), "c" to AccountUsage(2, 100))
        val repo = repository(portal, store, listOf(a, b, c))

        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        assertEquals(1, portal.handshakes(macA))
        assertEquals(1, portal.handshakes(macC))
        // The most-used sibling was never attempted.
        assertEquals(0, portal.attempts(macB))
        assertEquals("c", store.active["portal.example"])
    }

    @Test fun `most used sibling serves as last resort when the less used also denies`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.DENIED
        portal.modes[macC] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB); val c = account("c", macC)
        store.active = mapOf("portal.example" to "a")
        store.usageMap = mapOf("a" to AccountUsage(1, 100), "b" to AccountUsage(9, 100), "c" to AccountUsage(2, 100))
        val repo = repository(portal, store, listOf(a, b, c))

        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        assertEquals(1, portal.handshakes(macA))
        assertEquals(1, portal.handshakes(macC))
        assertEquals(1, portal.handshakes(macB))
        assertEquals("b", store.active["portal.example"])
    }

    @Test fun `all accounts denied surfaces the denial with one handshake per account`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.DENIED
        portal.modes[macB] = Mode.DENIED
        portal.modes[macC] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB); val c = account("c", macC)
        val repo = repository(portal, store, listOf(a, b, c))

        try { repo.channels(a); fail("Denied portal accepted") }
        catch (e: UserMessage) { assertTrue(e.message.orEmpty().contains("denied access")) }
        assertEquals(1, portal.handshakes(macA))
        assertEquals(1, portal.handshakes(macB))
        assertEquals(1, portal.handshakes(macC))
    }

    @Test fun `a denial outranks an authorization failure when every account fails`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.AUTH_FAILED
        portal.modes[macB] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))

        try { repo.channels(a); fail("Failing portal accepted") }
        catch (e: PortalDeniedException) { assertTrue(e.message.orEmpty().contains("denied access")) }
        // The primary's two handshakes are its deferred establishment
        // plus its last-resort fallback establishment (the deferred
        // re-auth), spent only after the sibling denied.
        assertEquals(2, portal.handshakes(macA))
        assertEquals(1, portal.handshakes(macB))
    }

    @Test fun `a different host profile is never attempted`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val other = account("d", macD, url = "http://other.example/stalker_portal/c/")
        val repo = repository(portal, store, listOf(a, b, other))

        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        assertEquals(0, portal.attempts(macD))
        assertEquals("b", store.active["portal.example"])
    }

    @Test fun `a 429 surfaces with no failover`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.RATE_LIMITED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))

        try { repo.channels(a); fail("Rate-limited portal accepted") }
        catch (e: HttpFailure) { assertEquals(429, e.status) }
        assertEquals(1, portal.attempts(macA))
        assertEquals(0, portal.attempts(macB))
    }

    @Test fun `a network failure surfaces with no failover`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.NETWORK_DOWN
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))

        try { repo.channels(a); fail("Down portal accepted") }
        catch (e: IOException) {
            assertTrue(e !is HttpFailure)
            assertEquals("network down", e.message)
        }
        assertEquals(0, portal.attempts(macB))
    }

    @Test fun `an operation that fails on every account changes no usage counts`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.DENIED
        portal.modes[macB] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))

        try { repo.channels(a); fail("Denied portal accepted") } catch (_: UserMessage) { }
        // Round 2: failed accounts carry zero-count failure entries; no count rose for anyone.
        assertTrue(store.usageMap.values.all { it.count == 0L })
    }

    @Test fun `the startup bootstrap pick sticks for the whole session even as its count passes a sibling`() = runBlocking {
        val portal = FakePortal()
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        store.usageMap = mapOf("a" to AccountUsage(0, 0), "b" to AccountUsage(5, 100))
        val repo = repository(portal, store, listOf(a, b))
        // Nothing recorded: startup bootstraps to a (earliest created)
        // — not the LFU pick.
        repo.ensureStartupAccounts(listOf(a, b))
        assertEquals("a", store.active["portal.example"])
        // Startup resolution is not a switch: no event is recorded.
        assertNull(repo.consumeAccountSwitch())

        // Seven serves take a's count (7) past b's (5); no mid-session re-pick happens.
        repeat(7) { assertEquals(listOf("10"), repo.channels(a).map { it.id }) }
        assertEquals(0, portal.attempts(macB))
        assertEquals(1, portal.handshakes(macA))
        assertEquals(7L, store.usageMap["a"]?.count)
        assertEquals(5L, store.usageMap["b"]?.count)
        assertEquals("a", store.active["portal.example"])
    }

    @Test fun `a failover winner from a previous session serves first in the next session`() = runBlocking {
        val portal = FakePortal()
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        // The previous session failed over to b and recorded it active;
        // a is healthy and less used, but there is no bounce-back.
        store.active = mapOf("portal.example" to "b")
        store.usageMap = mapOf("a" to AccountUsage(0, 0), "b" to AccountUsage(4, 100))
        val repo = repository(portal, store, listOf(a, b))

        repo.ensureStartupAccounts(listOf(a, b))
        assertEquals("b", store.active["portal.example"])
        // Keeping the recorded active is not a switch: no event.
        assertNull(repo.consumeAccountSwitch())

        // The first operation of the new session is served by b.
        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        assertEquals(1, portal.handshakes(macB))
        assertEquals(0, portal.attempts(macA))
        assertEquals("b", store.active["portal.example"])
    }

    @Test fun `a cooling bootstrap pick still starts active and the first operations error begins selection`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB); val c = account("c", macC)
        // The bootstrap pick (a, earliest created) carries a fresh
        // cooldown stamp from a failure moments ago; b is the most-used
        // healthy sibling, c the less-used.
        store.usageMap = mapOf(
            "a" to AccountUsage(0, 0, System.currentTimeMillis()),
            "b" to AccountUsage(9, 100),
            "c" to AccountUsage(2, 100),
        )
        val repo = repository(portal, store, listOf(a, b, c))

        // Startup never consults cooldown: the bootstrap pick starts,
        // no sibling is pre-picked, and no switch event is recorded.
        repo.ensureStartupAccounts(listOf(a, b, c))
        assertEquals("a", store.active["portal.example"])
        assertNull(repo.consumeAccountSwitch())

        // The first operation hits the denial on the incumbent;
        // only now does selection begin — LFU-first healthy sibling (c)
        // serves, the most-used (b) is never attempted.
        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        assertEquals(1, portal.handshakes(macA))
        assertEquals(1, portal.handshakes(macC))
        assertEquals(0, portal.attempts(macB))
        assertEquals("c", store.active["portal.example"])
        assertEquals("c", repo.consumeAccountSwitch()?.id)
    }

    @Test fun `a single account host surfaces a denial directly with bare client handshake counts`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA)
        val repo = repository(portal, store, listOf(a))

        try { repo.channels(a); fail("Denied portal accepted") }
        catch (e: PortalDeniedException) { assertTrue(e.message.orEmpty().contains("denied access")) }
        // Same as the bare client: a denial is not an expiry, so exactly one handshake and no re-authentication.
        assertEquals(1, portal.handshakes(macA))
    }

    @Test fun `liveWatch fails over to the sibling and the dead account never sees create_link`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))
        val channel = Channel("10", "Chan", "", command = "http://cdn.example/10.mpg")

        val watch = repo.liveWatch(a, channel)
        assertEquals("b", watch.provider?.id)
        assertEquals("http://cdn.example/10.mpg", watch.stream.url)
        // The denied account failed at get_profile, before any create_link.
        assertEquals(0, portal.createLinks(macA))
        assertEquals(1, portal.createLinks(macB))
        assertEquals(1, portal.handshakes(macA))
        assertEquals(1, portal.handshakes(macB))
        assertEquals("b", store.active["portal.example"])
        assertEquals(1L, store.usageMap["b"]?.count)
        assertEquals(0L, store.usageMap["a"]?.count)
        assertTrue((store.usageMap["a"]?.lastFailureMs ?: 0) > 0)
    }

    @Test fun `vodCategories fails over to the sibling when the primary is denied`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))

        val categories = repo.vodCategories(a)
        assertEquals(listOf("7"), categories.map { it.id })
        assertEquals(listOf("Movies"), categories.map { it.title })
        assertEquals(1, portal.handshakes(macA))
        assertEquals(1, portal.handshakes(macB))
        assertEquals("b", store.active["portal.example"])
        assertEquals(1L, store.usageMap["b"]?.count)
        assertEquals(0L, store.usageMap["a"]?.count)
        assertTrue((store.usageMap["a"]?.lastFailureMs ?: 0) > 0)
    }

    @Test fun `channels answered from a fresh disk catalog cache counts no usage and makes no portal calls`() = runBlocking {
        val portal = FakePortal()
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val dir = Files.createTempDirectory("failover-cache-test").toFile()
        try {
            val cache = StalkerCatalogFileCache(dir)
            // A fresh catalog pre-written for the primary, in the
            // QueryOptimizationTest fixture style.
            cache.write(a, StalkerCatalog(mapOf("1" to "News"),
                listOf(Channel("10", "Chan", "", "News", "", command = "http://cdn.example/10.mpg", number = "1"))))
            val repo = repository(portal, store, listOf(a, b), cache)

            assertEquals(listOf("10"), repo.channels(a).map { it.id })
            // Nothing was established: zero handshakes on any account…
            assertEquals(0, portal.attempts(macA))
            assertEquals(0, portal.attempts(macB))
            // …and no usage increment for anyone.
            assertTrue(store.usageMap.isEmpty())
        } finally { dir.deleteRecursively() }
    }

    @Test fun `a failover records a switch event naming the serving provider and consuming clears it`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))

        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        assertEquals("b", repo.consumeAccountSwitch()?.id)
        assertNull(repo.consumeAccountSwitch())
    }

    @Test fun `a direct serve by the first attempt records no switch event`() = runBlocking {
        val portal = FakePortal()
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))

        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        assertNull(repo.consumeAccountSwitch())
    }

    @Test fun `liveWatch with refresh credits the serving account exactly once despite its live catalog fetch`() = runBlocking {
        val portal = FakePortal()
        val store = FailoverMemoryStore()
        val a = account("a", macA)
        val dir = Files.createTempDirectory("failover-refresh-test").toFile()
        try {
            // Empty disk cache: the refresh path must fetch the catalog
            // live AND create_link, yet credit only the watch itself.
            val repo = repository(portal, store, listOf(a), StalkerCatalogFileCache(dir))
            val channel = Channel("10", "Chan", "", command = "http://cdn.example/10.mpg")

            val watch = repo.liveWatch(a, channel, refresh = true)
            assertEquals("a", watch.provider?.id)
            assertEquals("http://cdn.example/10.mpg", watch.stream.url)
            assertEquals(1, portal.handshakes(macA))
            assertEquals(1, portal.createLinks(macA))
            assertEquals(1L, store.usageMap["a"]?.count)
        } finally { dir.deleteRecursively() }
    }

    @Test fun `a vodCategories in-memory cache hit does not credit the account again`() = runBlocking {
        val portal = FakePortal()
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))

        assertEquals(listOf("7"), repo.vodCategories(a).map { it.id })
        assertEquals(1L, store.usageMap["a"]?.count)
        // The second call is served from the in-memory cache: nothing
        // was established, so the count must not move.
        assertEquals(listOf("7"), repo.vodCategories(a).map { it.id })
        assertEquals(1L, store.usageMap["a"]?.count)
        assertEquals(1, portal.handshakes(macA))
        assertEquals(0, portal.attempts(macB))
    }

    @Test fun `probe is not wrapped and never attempts a sibling or counts usage`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))

        try { repo.probe(a); fail("Denied portal accepted") }
        catch (e: PortalDeniedException) { assertTrue(e.message.orEmpty().contains("denied access")) }
        assertEquals(1, portal.handshakes(macA))
        // The sibling was never attempted: not even a handshake on its MAC.
        assertEquals(0, portal.attempts(macB))
        assertEquals(0, portal.handshakes(macB))
        assertTrue(store.usageMap.isEmpty())
        assertTrue(store.active.isEmpty())
    }

    @Test fun `a token stolen by another client yields to the sibling without reauthing the victim`() = runBlocking {
        val portal = FakePortal()
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))

        // The account serves; its session (and token) is cached.
        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        assertEquals(1, portal.handshakes(macA))
        assertEquals(1L, store.usageMap["a"]?.count)

        // The user logs in via StbEmu on the same account: the portal
        // honors StbEmu's token now, ours is dead.
        portal.steal(macA)

        // The next operation yields to the sibling instead of stealing
        // the token back: the victim never re-authenticates (its
        // handshake count does not move), the sibling serves.
        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        assertEquals(1, portal.handshakes(macA))
        assertEquals(1, portal.handshakes(macB))
        assertEquals("b", store.active["portal.example"])
        assertEquals("b", repo.consumeAccountSwitch()?.id)
        assertEquals(1L, store.usageMap["b"]?.count)
        // The yielded account is stamped (held by another client), its
        // serve count untouched by the failed operation.
        assertEquals(1L, store.usageMap["a"]?.count)
        assertTrue((store.usageMap["a"]?.lastFailureMs ?: 0) > 0)
    }

    @Test fun `a stolen token at playback yields to the sibling and the victim never reauths`() = runBlocking {
        val portal = FakePortal()
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))
        val channel = Channel("10", "Chan", "", command = "http://cdn.example/10.mpg")

        // Playing on the primary; then StbEmu takes the account's token.
        assertEquals("a", repo.liveWatch(a, channel).provider?.id)
        assertEquals(1, portal.handshakes(macA))
        assertEquals(1, portal.createLinks(macA))
        portal.steal(macA)

        // The player's fresh play request is a new establishment: it
        // switches accounts instead of fighting for the token. The
        // victim saw the rejected create_link but no re-authentication.
        val watch = repo.liveWatch(a, channel)
        assertEquals("b", watch.provider?.id)
        assertEquals("http://cdn.example/10.mpg", watch.stream.url)
        assertEquals(1, portal.handshakes(macA))
        assertEquals(2, portal.createLinks(macA))
        assertEquals(1, portal.handshakes(macB))
        assertEquals(1, portal.createLinks(macB))
        assertEquals("b", store.active["portal.example"])
        assertEquals("b", repo.consumeAccountSwitch()?.id)
        assertTrue((store.usageMap["a"]?.lastFailureMs ?: 0) > 0)
    }

    @Test fun `when every sibling denies after a theft the yielded accounts deferred reauth heals as the last resort`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macB] = Mode.DENIED
        portal.modes[macC] = Mode.DENIED
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB); val c = account("c", macC)
        val repo = repository(portal, store, listOf(a, b, c))

        // Establish the primary, then another client takes its token.
        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        assertEquals(1, portal.handshakes(macA))
        portal.steal(macA)

        // Both siblings deny, so the yielded account's deferred
        // re-authentication is spent as the last resort — and heals:
        // the other client is gone, a fresh handshake revalidates.
        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        // Victim: establishment + exactly the one re-auth. Siblings: one each.
        assertEquals(2, portal.handshakes(macA))
        assertEquals(1, portal.handshakes(macB))
        assertEquals(1, portal.handshakes(macC))
        // The original account served in the end: still active, no
        // switch event, and the successful serve cleared its stamp.
        assertEquals("a", store.active["portal.example"])
        assertNull(repo.consumeAccountSwitch())
        assertEquals(2L, store.usageMap["a"]?.count)
        assertEquals(0L, store.usageMap["a"]?.lastFailureMs)
    }

    @Test fun `a single account host heals a stolen token in place with exactly its one reauth`() = runBlocking {
        val portal = FakePortal()
        val store = FailoverMemoryStore()
        val a = account("a", macA)
        val repo = repository(portal, store, listOf(a))

        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        assertEquals(1, portal.handshakes(macA))
        portal.steal(macA)

        // No sibling exists, so nothing defers: the session heals in
        // place with its single re-authentication, as before.
        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        assertEquals(2, portal.handshakes(macA))
        assertEquals(2L, store.usageMap["a"]?.count)
        assertNull(repo.consumeAccountSwitch())
    }

    @Test fun `a single account host surfaces an exhausted auth failure after exactly one reauth`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.AUTH_FAILED
        val store = FailoverMemoryStore()
        val a = account("a", macA)
        val repo = repository(portal, store, listOf(a))

        try { repo.channels(a); fail("Failing portal accepted") }
        catch (e: PortalAuthFailedException) { assertTrue(e.message.orEmpty().contains("authorization failed")) }
        // Establishment + the one in-place re-authentication, no more.
        assertEquals(2, portal.handshakes(macA))
    }

    @Test fun `a siblings rate limit after a yield aborts the pass and skips the fallback`() = runBlocking {
        val portal = FakePortal()
        val store = FailoverMemoryStore()
        val a = account("a", macA); val b = account("b", macB)
        val repo = repository(portal, store, listOf(a, b))

        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        assertEquals(1, portal.handshakes(macA))
        portal.steal(macA)
        portal.modes[macB] = Mode.RATE_LIMITED

        // The incumbent yields (token death), the sibling answers 429:
        // a non-auth failure propagates immediately — the incumbent's
        // deferred re-authentication is NOT spent as a fallback.
        try { repo.channels(a); fail("Rate-limited portal accepted") }
        catch (e: HttpFailure) { assertEquals(429, e.status) }
        assertEquals(1, portal.handshakes(macA))
        assertEquals(1, portal.attempts(macB))
        assertEquals(0, portal.handshakes(macB))
        assertEquals("a", store.active["portal.example"])
        assertNull(repo.consumeAccountSwitch())
    }

    @Test fun `with account grouping off a token death heals in place and never attempts the sibling`() = runBlocking {
        val portal = FakePortal()
        portal.modes[macA] = Mode.AUTH_FAILED
        val a = account("a", macA); val b = account("b", macB)
        // The flag-off construction: no StalkerAccounts at all.
        val repo = Repository(emptyList(), http = portal, stalkerProviders = { listOf(a, b) })

        try { repo.channels(a); fail("Failing portal accepted") }
        catch (e: PortalAuthFailedException) { assertTrue(e.message.orEmpty().contains("authorization failed")) }
        // The in-place ladder ran (establishment + one re-auth) and the
        // sibling was never attempted, even though one is configured.
        assertEquals(2, portal.handshakes(macA))
        assertEquals(0, portal.attempts(macB))
    }

    @Test fun `with account grouping off a stolen token heals in place and the sibling stays untouched`() = runBlocking {
        val portal = FakePortal()
        val a = account("a", macA); val b = account("b", macB)
        // The flag-off construction: no StalkerAccounts at all.
        val repo = Repository(emptyList(), http = portal, stalkerProviders = { listOf(a, b) })

        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        assertEquals(1, portal.handshakes(macA))
        portal.steal(macA)

        // The theft is real but switching is off: the session steals
        // the token back with its single re-authentication and serves.
        assertEquals(listOf("10"), repo.channels(a).map { it.id })
        assertEquals(2, portal.handshakes(macA))
        assertEquals(0, portal.attempts(macB))
        assertNull(repo.consumeAccountSwitch())
    }
}

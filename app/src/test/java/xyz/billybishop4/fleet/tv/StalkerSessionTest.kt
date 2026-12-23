package xyz.billybishop4.fleet.tv

import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Session-reuse behavior tests over an in-memory transport: no sockets, so
 * these run anywhere (the MockWebServer suites cover the same behavior
 * over real HTTP where the JVM allows it). Fixtures are synthetic; no
 * portal is contacted.
 */
class StalkerSessionTest {
    private class FakePortal : Http() {
        var handshakes = 0
        var handshakeAttempts = 0
        var expireNext = 0
        var rateLimitHandshake = false
        /** Once set, post-handshake calls answer with the portal's real dead-token shape — HTTP 200, bare text — until the next handshake mints a fresh token (another client with the same MAC handshaking is what kills it). */
        var tokenKilled = false
        /** Post-handshake calls always answer with the dead-token shape, even after a re-authentication. */
        var alwaysAuthorizationFailed = false
        /** Data calls answer with the portal's denial shape, bare text like the dead-token one. */
        var accessDenied = false
        /** The dead-token body arrives BOM-prefixed and newline-padded, as a transport might deliver it. */
        var padDeadText = false
        /** When set, data calls return this body verbatim (bare text, an envelope, HTML, empty — whatever the test needs). With [forcedBodyUntilReauth] the next handshake clears it, simulating a dead token that a re-authentication fixes. */
        var forcedBody: String? = null
        var forcedBodyUntilReauth = false
        /** Detail calls always return the same first page, as a portal that ignores the page parameter does. */
        var ignoreDetailPaging = false
        /** Detail calls fabricate a new full page forever, with no reported total. */
        var endlessDetailPages = false
        /** get_profile answers with this status (non-zero = the portal rejects the account/device). */
        var profileStatus = 0
        /** Every call fails at transport level, as an unreachable portal does. */
        var unreachable = false
        val queries = CopyOnWriteArrayList<Map<String, String>>()
        /** The Authorization header of every call, in order (null when none was sent). */
        val authorizations = CopyOnWriteArrayList<String?>()

        override suspend fun text(url: String, method: String, timeout: Int, headers: Map<String, String>): String {
            authorizations += headers["Authorization"]
            if (unreachable) throw java.io.IOException("unreachable")
            val params = url.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.associate {
                val parts = it.split('=', limit = 2)
                URLDecoder.decode(parts[0], "UTF-8") to URLDecoder.decode(parts.getOrElse(1) { "" }, "UTF-8")
            }
            queries += params
            val action = params["action"]
            if (action == "handshake") {
                handshakeAttempts++
                if (rateLimitHandshake) throw HttpFailure(429)
                handshakes++
                tokenKilled = false
                if (forcedBodyUntilReauth) forcedBody = null
                return """{"js":{"token":"token-$handshakes"}}"""
            }
            forcedBody?.let { return it }
            // The fake returns the body verbatim, as the real transport
            // returns an HTTP 200 body: the portal's dead-token and denial
            // answers are bare text, not JSON envelopes.
            if (accessDenied) return "Access denied."
            if (alwaysAuthorizationFailed || tokenKilled) return if (padDeadText) "\uFEFFAuthorization failed.\n" else "Authorization failed."
            if (expireNext > 0) { expireNext--; throw HttpFailure(401) }
            val body = when (action) {
                "get_profile" -> """{"id":42,"status":$profileStatus}"""
                "get_categories" -> """[{"id":"3","title":"Movies","alias":"movies"}]"""
                "get_genres_by_category_alias" -> """[{"id":"*","title":"*"},{"id":"11","title":"Comedy"}]"""
                "get_genres_by_category" -> """[{"id":"11","title":"Comedy"}]"""
                "get_ordered_list" -> listBody(params)
                "create_link" -> """{"cmd":"ffmpeg http://cdn.example/media.mpg"}"""
                else -> throw HttpFailure(404)
            }
            return "{\"js\":$body}"
        }

        override suspend fun finalUrl(url: String, timeout: Int, headers: Map<String, String>): String = url

        private fun listBody(params: Map<String, String>): String {
            val movieId = params["movie_id"] ?: "0"
            val episodeId = params["episode_id"] ?: "0"
            val page = params["p"] ?: "1"
            return when {
                episodeId != "0" -> """{"total_items":1,"max_page_items":14,"data":[{"id":"71","name":"Episode 1 file","is_file":1,"cmd":"/media/file_71.mpg"}]}"""
                movieId != "0" && endlessDetailPages -> """{"max_page_items":1,"data":[{"id":"e$page","name":"Episode $page","is_episode":1,"series_number":$page}]}"""
                movieId != "0" && ignoreDetailPaging -> """{"max_page_items":1,"data":[{"id":"51","name":"Season 1","is_season":1,"season_number":1}]}"""
                movieId != "0" && page == "1" -> """{"total_items":2,"max_page_items":1,"data":[{"id":"51","name":"Season 1","is_season":1,"season_number":1}]}"""
                movieId != "0" -> """{"total_items":2,"max_page_items":1,"data":[{"id":"52","name":"Season 2","is_season":1,"season_number":2}]}"""
                else -> """{"total_items":2,"max_page_items":14,"data":[{"id":"7","name":"A Movie","is_movie":1,"has_files":"0","cmd":"/media/7.mpg"},{"id":"41","name":"A Show","is_movie":1,"is_series":1,"has_files":"1","series":[1,2],"cmd":"/media/41.mpg"}]}"""
            }
        }
    }

    private fun provider() = Provider("p", "Test", "http://portal.example/stalker_portal/c/", mac = "00:1A:79:00:00:01")

    /** A client on a fake clock, so throttle delays are recorded, not slept through. */
    private fun client(http: Http): Pair<StalkerClient, CopyOnWriteArrayList<Long>> {
        val now = AtomicLong(0)
        val delays = CopyOnWriteArrayList<Long>()
        return StalkerClient(http, nowMs = { now.get() }, delayMs = { ms -> delays += ms; now.addAndGet(ms) }) to delays
    }

    @Test fun `vod operations reuse one authenticated session`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        val p = provider()
        assertEquals(listOf("3"), client.vodCategories(p).map { it.id })
        assertEquals(listOf("*", "11"), client.vodGenres(p, VodCategory("3", "Movies", "movies")).map { it.id })
        assertEquals(2, client.vodList(p, "3", "*", 1).movies.size)
        client.vodWatch(p, VodMovie("7", "A Movie", "/media/7.mpg"))
        assertEquals(1, portal.handshakes)
    }

    @Test fun `expired session re-authenticates exactly once and is then reused`() = runBlocking {
        val portal = FakePortal()
        val (client, delays) = client(portal)
        portal.expireNext = 1
        assertEquals(2, client.vodList(provider(), "3", "*", 1).movies.size)
        assertEquals(2, portal.handshakes)
        assertTrue(delays.any { it >= StalkerClient.REAUTH_DELAY_MS })
        client.vodList(provider(), "3", "*", 1)
        assertEquals(2, portal.handshakes)
    }

    @Test fun `persistent rejection stops after two handshakes`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        portal.expireNext = 99
        try { client.vodList(provider(), "3", "*", 1); fail("Rejected portal accepted") } catch (_: UserMessage) { }
        assertEquals(2, portal.handshakes)
    }

    @Test fun `a 429 handshake is never retried`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        portal.rateLimitHandshake = true
        try { client.vodList(provider(), "3", "*", 1); fail("Rate-limited portal accepted") }
        catch (e: HttpFailure) { assertEquals(429, e.status) }
        assertEquals(1, portal.handshakeAttempts)
    }

    @Test fun `a second provider gets its own session and a spaced handshake`() = runBlocking {
        val portal = FakePortal()
        val (client, delays) = client(portal)
        client.vodList(provider(), "3", "*", 1)
        client.vodList(provider(), "3", "*", 1)
        assertEquals(1, portal.handshakes)
        client.vodList(provider().copy(mac = "00:1A:79:00:00:02"), "3", "*", 1)
        assertEquals(2, portal.handshakes)
        assertEquals(listOf(StalkerClient.MIN_HANDSHAKE_INTERVAL_MS), delays.toList())
    }

    @Test fun `genres fall back to the id keyed call when the category has no alias`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        val genres = client.vodGenres(provider(), VodCategory("3", "Movies", ""))
        assertEquals(listOf("11"), genres.map { it.id })
        val request = portal.queries.single { it["action"] == "get_genres_by_category" }
        assertEquals("3", request["cat_id"])
    }

    @Test fun `drill down follows paging within one session`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        val seasons = client.vodSeriesDetail(provider(), "3", "*", "41")
        assertEquals(listOf("51", "52"), seasons.map { it.id })
        assertEquals(listOf(VodDetailKind.SEASON, VodDetailKind.SEASON), seasons.map { it.kind })
        // Exactly the two pages of the level were fetched, nothing more.
        assertEquals(2, portal.queries.count { it["action"] == "get_ordered_list" })
        val files = client.vodSeriesDetail(provider(), "3", "*", "41", seasonId = "51", episodeId = "61")
        assertEquals("/media/file_71.mpg", files.single().command)
        assertEquals(1, portal.handshakes)
    }

    @Test fun `a portal repeating detail pages stops the sweep after the repeat`() = runBlocking {
        val portal = FakePortal()
        portal.ignoreDetailPaging = true
        val (client, _) = client(portal)
        val seasons = client.vodSeriesDetail(provider(), "3", "*", "41")
        // Page 1's rows, once — and the sweep ended as soon as the portal
        // repeated the page instead of running to the page cap.
        assertEquals(listOf("51"), seasons.map { it.id })
        assertEquals(2, portal.queries.count { it["action"] == "get_ordered_list" })
    }

    @Test fun `vod series detail page fetches exactly one page`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        val page = client.vodSeriesDetailPage(provider(), "3", "*", "41", page = 2)
        assertEquals(listOf("52"), page.rows.map { it.id })
        assertEquals(1, portal.queries.count { it["action"] == "get_ordered_list" })
    }

    @Test fun `a portal fabricating endless detail pages stops at the page cap`() = runBlocking {
        val portal = FakePortal()
        portal.endlessDetailPages = true
        val (client, _) = client(portal)
        val rows = client.vodSeriesDetail(provider(), "3", "*", "41")
        assertEquals(StalkerClient.MAX_DETAIL_PAGES, rows.size)
        assertEquals(StalkerClient.MAX_DETAIL_PAGES, portal.queries.count { it["action"] == "get_ordered_list" })
    }

    @Test fun `a token killed mid session heals on the next data call`() = runBlocking {
        val portal = FakePortal()
        val (client, delays) = client(portal)
        val p = provider()
        assertEquals(listOf("3"), client.vodCategories(p).map { it.id })
        assertEquals(1, portal.handshakes)
        // Another client with the same MAC (e.g. StbEmu) handshakes and the
        // portal invalidates this session's token: data calls now answer
        // with the bare "Authorization failed." text, not JSON.
        portal.tokenKilled = true
        assertEquals(2, client.vodList(p, "3", "*", 1).movies.size)
        assertEquals(2, portal.handshakes)
        assertTrue(delays.any { it >= StalkerClient.REAUTH_DELAY_MS })
        // The healed session is reused, not re-authenticated per call.
        client.vodCategories(p)
        assertEquals(2, portal.handshakes)
    }

    @Test fun `a bom prefixed padded dead token body still heals`() = runBlocking {
        val portal = FakePortal()
        portal.padDeadText = true
        val (client, _) = client(portal)
        val p = provider()
        assertEquals(listOf("3"), client.vodCategories(p).map { it.id })
        portal.tokenKilled = true
        assertEquals(2, client.vodList(p, "3", "*", 1).movies.size)
        assertEquals(2, portal.handshakes)
    }

    @Test fun `persistent authorization failed text stops after two handshakes`() = runBlocking {
        val portal = FakePortal()
        portal.alwaysAuthorizationFailed = true
        val (client, _) = client(portal)
        try { client.vodList(provider(), "3", "*", 1); fail("Dead-token portal accepted") } catch (_: UserMessage) { }
        assertEquals(2, portal.handshakes)
    }

    @Test fun `access denied text is a denial not an expiry`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        val p = provider()
        assertEquals(listOf("3"), client.vodCategories(p).map { it.id })
        portal.accessDenied = true
        try { client.vodCategories(p); fail("Denied portal accepted") }
        catch (e: UserMessage) { assertTrue(e.message.orEmpty().contains("denied access")) }
        // A denial is not an expiry: no re-authentication was attempted.
        assertEquals(1, portal.handshakes)
    }

    @Test fun `authorization failed variants all heal with one reauth`() = runBlocking {
        // The 2026-11-28 fix matched only the byte-exact canonical body;
        // each of these near-variants fell through to the generic
        // invalid-response message with the dead token still cached.
        val variants = listOf(
            "Authorization failed",            // no trailing period
            "AUTHORIZATION FAILED.",           // all caps
            "aUtHoRiZaTiOn FaIlEd.",           // mixed case
            "  \uFEFFAuthorization failed.",   // BOM after leading spaces
            "\"Authorization failed.\"",       // quoted JSON-string form
        )
        for (body in variants) {
            val portal = FakePortal()
            val (client, _) = client(portal)
            val p = provider()
            assertEquals(listOf("3"), client.vodCategories(p).map { it.id })
            assertEquals(1, portal.handshakes)
            portal.forcedBody = body
            portal.forcedBodyUntilReauth = true
            assertEquals(2, client.vodList(p, "3", "*", 1).movies.size)
            assertEquals("variant: $body", 2, portal.handshakes)
        }
    }

    @Test fun `access denied variants are denials not expiries`() = runBlocking {
        val variants = listOf("Access denied", "ACCESS DENIED.", "\"Access denied.\"")
        for (body in variants) {
            val portal = FakePortal()
            val (client, _) = client(portal)
            val p = provider()
            assertEquals(listOf("3"), client.vodCategories(p).map { it.id })
            portal.forcedBody = body
            try { client.vodCategories(p); fail("Denied portal accepted: $body") }
            catch (e: UserMessage) { assertTrue(e.message.orEmpty().contains("denied access")) }
            // A denial is not an expiry: no re-authentication was attempted.
            assertEquals("variant: $body", 1, portal.handshakes)
        }
    }

    @Test fun `an empty data reply heals with one reauth`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        val p = provider()
        assertEquals(listOf("3"), client.vodCategories(p).map { it.id })
        portal.forcedBody = "  \n "
        portal.forcedBodyUntilReauth = true
        assertEquals(2, client.vodList(p, "3", "*", 1).movies.size)
        assertEquals(2, portal.handshakes)
    }

    @Test fun `a persistently empty data reply stops after two handshakes`() = runBlocking {
        val portal = FakePortal()
        portal.forcedBody = ""
        val (client, _) = client(portal)
        try { client.vodList(provider(), "3", "*", 1); fail("Empty-reply portal accepted") }
        catch (e: UserMessage) { assertTrue(e.message.orEmpty().contains("Portal authorization failed")) }
        assertEquals(2, portal.handshakes)
    }

    @Test fun `an html data reply gets its own message and no reauth`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        val p = provider()
        assertEquals(listOf("3"), client.vodCategories(p).map { it.id })
        portal.forcedBody = "<!DOCTYPE html><html><body>Sign in</body></html>"
        try { client.vodCategories(p); fail("HTML portal accepted") }
        catch (e: UserMessage) { assertTrue(e.message.orEmpty().contains("web page instead of API data")) }
        assertEquals(1, portal.handshakes)
    }

    @Test fun `envelope authorization failed without a period heals`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        val p = provider()
        assertEquals(listOf("3"), client.vodCategories(p).map { it.id })
        portal.forcedBody = """{"js":"Authorization failed"}"""
        portal.forcedBodyUntilReauth = true
        assertEquals(2, client.vodList(p, "3", "*", 1).movies.size)
        assertEquals(2, portal.handshakes)
    }

    @Test fun `envelope access denied is a denial not an expiry`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        val p = provider()
        assertEquals(listOf("3"), client.vodCategories(p).map { it.id })
        portal.forcedBody = """{"js":"ACCESS DENIED."}"""
        try { client.vodCategories(p); fail("Denied portal accepted") }
        catch (e: UserMessage) { assertTrue(e.message.orEmpty().contains("denied access")) }
        assertEquals(1, portal.handshakes)
    }

    @Test fun `unrelated non json text keeps the generic message and no reauth`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        val p = provider()
        assertEquals(listOf("3"), client.vodCategories(p).map { it.id })
        portal.forcedBody = "Service temporarily unavailable, please stand by"
        try { client.vodCategories(p); fail("Junk portal accepted") }
        catch (e: UserMessage) { assertTrue(e.message.orEmpty().contains("invalid response")) }
        assertEquals(1, portal.handshakes)
    }

    @Test fun `create link failure with a warning prefix before the auth text heals`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        val p = provider()
        assertEquals(listOf("3"), client.vodCategories(p).map { it.id })
        // A create_link answer shaped like a PHP warning line in front of
        // the dead-token text: the anchored match misses it, the
        // substring check must still classify it as expiry.
        portal.forcedBody = "Warning: session expired in /var/www/api.php on line 12\nAuthorization failed."
        portal.forcedBodyUntilReauth = true
        val channel = Channel("9", "News", "", command = "/media/9.mpg")
        val watch = client.watch(p, channel)
        assertEquals("http://cdn.example/media.mpg", watch.stream.url)
        assertEquals(2, portal.handshakes)
        // The healed session is reused: no third handshake.
        client.watch(p, channel)
        assertEquals(2, portal.handshakes)
    }

    @Test fun `access denied with trailing junk is a denial not an expiry`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        val p = provider()
        assertEquals(listOf("3"), client.vodCategories(p).map { it.id })
        portal.forcedBody = "Access denied. (account blocked by provider)"
        try { client.vodCategories(p); fail("Denied portal accepted") }
        catch (e: UserMessage) { assertTrue(e.message.orEmpty().contains("denied access")) }
        assertEquals(1, portal.handshakes)
    }

    @Test fun `envelope text containing the auth phrase heals`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        val p = provider()
        assertEquals(listOf("3"), client.vodCategories(p).map { it.id })
        // The phrase is JSON-escaped in the raw body, so the bare-body
        // checks on the raw text cannot see it: only the envelope check
        // on the decoded js string can classify this reply.
        portal.forcedBody = """{"js":"Error: Authoriz\u0061tion failed. Please sign in again."}"""
        portal.forcedBodyUntilReauth = true
        assertEquals(2, client.vodList(p, "3", "*", 1).movies.size)
        assertEquals(2, portal.handshakes)
    }

    @Test fun `envelope text containing the denial phrase is a denial`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        val p = provider()
        assertEquals(listOf("3"), client.vodCategories(p).map { it.id })
        // Escaped like the auth-phrase fixture above, so only the
        // envelope check on the decoded js string can classify it.
        portal.forcedBody = """{"js":"Error: Access den\u0069ed. Contact the provider."}"""
        try { client.vodCategories(p); fail("Denied portal accepted") }
        catch (e: UserMessage) { assertTrue(e.message.orEmpty().contains("denied access")) }
        assertEquals(1, portal.handshakes)
    }

    @Test fun `json object without js quotes a snippet of itself`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        val p = provider()
        assertEquals(listOf("3"), client.vodCategories(p).map { it.id })
        portal.forcedBody = """{"error":"mystery shape"}"""
        try { client.vodCategories(p); fail("Shapeless portal accepted") }
        catch (e: UserMessage) {
            val message = e.message.orEmpty()
            assertTrue(message.contains("invalid response"))
            assertTrue(message.contains("""Reply begins: "{"error":"mystery shape"}""""))
        }
        assertEquals(1, portal.handshakes)
    }

    @Test fun `the quoted snippet is capped at 120 characters`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        val p = provider()
        assertEquals(listOf("3"), client.vodCategories(p).map { it.id })
        portal.forcedBody = "x".repeat(200)
        try { client.vodCategories(p); fail("Junk portal accepted") }
        catch (e: UserMessage) {
            val message = e.message.orEmpty()
            assertTrue(message.contains("x".repeat(120)))
            assertTrue(!message.contains("x".repeat(121)))
        }
        assertEquals(1, portal.handshakes)
    }

    @Test fun `unrecognized junk body quotes a sanitized snippet of itself`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        val p = provider()
        assertEquals(listOf("3"), client.vodCategories(p).map { it.id })
        portal.forcedBody = "Gateway hiccup\u0007\r\n  try again later"
        try { client.vodCategories(p); fail("Junk portal accepted") }
        catch (e: UserMessage) {
            val message = e.message.orEmpty()
            assertTrue(message.contains("invalid response"))
            assertTrue(message.contains("Reply begins: \"Gateway hiccup· try again later\""))
        }
        assertEquals(1, portal.handshakes)
    }

    @Test fun `html body containing the auth words still gets the web page message`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        val p = provider()
        assertEquals(listOf("3"), client.vodCategories(p).map { it.id })
        portal.forcedBody = "<html><body>Authorization failed — please sign in</body></html>"
        try { client.vodCategories(p); fail("HTML portal accepted") }
        catch (e: UserMessage) { assertTrue(e.message.orEmpty().contains("web page instead of API data")) }
        assertEquals(1, portal.handshakes)
    }

    @Test fun `vod watch sends the chosen episode to create link`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        val show = VodMovie("41", "A Show", "/media/41.mpg", isSeries = true, series = listOf(1, 2), hasFiles = false)
        val watch = client.vodWatch(provider(), show, 3)
        val request = portal.queries.single { it["action"] == "create_link" }
        assertEquals("3", request["series"])
        assertEquals("/media/41.mpg", request["cmd"])
        assertEquals("p:41:3", watch.title.id)
        assertEquals("http://cdn.example/media.mpg", watch.stream.url)
    }

    // Post-import identity verification: a fresh sign-in that must
    // prove the portal accepts the mirrored identity without touching
    // the live session cache or the re-authentication ladder.

    @Test fun `verify signs in fresh even with a cached session and leaves the cache alone`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        val p = provider().copy(serialNumber = "SYNTHSERIAL01", deviceId = "AAAA1111BBBB2222")
        client.probe(p)
        assertEquals(1, portal.handshakes)
        client.verifyIdentity(p)
        // Fresh handshake despite the cached session: a cached probe
        // would have made zero network calls and proved nothing.
        assertEquals(2, portal.handshakes)
        // The verify sign-in presented the mirrored identity.
        val profile = portal.queries.last { it["action"] == "get_profile" }
        assertEquals("SYNTHSERIAL01", profile["sn"])
        assertEquals("AAAA1111BBBB2222", profile["device_id"])
        // The cached session was neither evicted nor replaced: the
        // next data call still carries the ORIGINAL session's token
        // (token-1 from the probe), with no new handshake. A verify
        // that inserted its session would show token-2 here; one that
        // evicted would handshake a third time.
        client.vodCategories(p)
        assertEquals(2, portal.handshakes)
        assertEquals("Bearer token-1", portal.authorizations.last())
    }

    @Test fun `verify profile rejection is a single attempt`() = runBlocking {
        val portal = FakePortal()
        portal.profileStatus = 1
        val (client, _) = client(portal)
        try { client.verifyIdentity(provider()); fail("rejected profile verified") }
        catch (e: PortalProfileRejectedException) { /* expected */ }
        assertEquals(1, portal.handshakes)
    }

    @Test fun `verify dead token does not re-authenticate`() = runBlocking {
        val portal = FakePortal()
        portal.alwaysAuthorizationFailed = true
        val (client, _) = client(portal)
        try { client.verifyIdentity(provider()); fail("dead token verified") }
        catch (e: PortalAuthFailedException) { /* expected */ }
        // Exactly one handshake: no ladder, no second attempt.
        assertEquals(1, portal.handshakes)
    }

    @Test fun `verify denial is reported, not acted on`() = runBlocking {
        val portal = FakePortal()
        portal.accessDenied = true
        val (client, _) = client(portal)
        try { client.verifyIdentity(provider()); fail("denied profile verified") }
        catch (e: PortalDeniedException) { /* expected */ }
        assertEquals(1, portal.handshakes)
    }

    @Test fun `verify unreachable and rate limited propagate as their types`() = runBlocking {
        val portal = FakePortal()
        val (client, _) = client(portal)
        portal.unreachable = true
        try { client.verifyIdentity(provider()); fail("unreachable portal verified") }
        catch (e: java.io.IOException) { assertTrue(e !is UserMessage) }
        portal.unreachable = false
        portal.rateLimitHandshake = true
        try { client.verifyIdentity(provider()); fail("rate-limited portal verified") }
        catch (e: HttpFailure) { assertEquals(429, e.status) }
    }
}

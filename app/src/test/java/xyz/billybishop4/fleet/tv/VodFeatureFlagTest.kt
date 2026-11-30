package xyz.billybishop4.fleet.tv

import java.net.URLDecoder
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * VOD feature flag (Karan, 2026-11-28): "feature flag in the settings
 * to trigger VOD on or off and leave it off by default", "Off means
 * no tab for it" / "Do not render it", "Do not query data". Pinned
 * here: default off on fresh install AND on upgrade (no vodEnabled
 * key in the stored JSON), the model's section list built WITHOUT
 * VOD while off, the startup fallback that leaves the stored start
 * section untouched, the route guard every VOD entry point consults,
 * and — over a request-counting fake portal — the exact startup /
 * Live / provider-probe sequence issuing ZERO type=vod requests.
 * One flag, two editors (Settings toggle and the IPTV setup form's
 * "Display VOD" checkbox); both write the single persisted key
 * through updatePreferences. Fixtures are synthetic; no portal is
 * contacted.
 */
class VodFeatureFlagTest {
    @Test fun `visible sections exclude vod while off and include it in order while on`() {
        assertEquals(listOf(Section.LIVE, Section.SEARCH), visibleSections(false))
        assertEquals(listOf(Section.LIVE, Section.VOD, Section.SEARCH), visibleSections(true))
    }

    @Test fun `start section falls back to live tv for vod while off`() {
        assertEquals(Section.LIVE, startSectionFor("VOD", vodEnabled = false))
        assertEquals(Section.VOD, startSectionFor("VOD", vodEnabled = true))
        assertEquals(Section.LIVE, startSectionFor("Live TV", vodEnabled = false))
        assertEquals(Section.LIVE, startSectionFor("Live TV", vodEnabled = true))
        assertEquals(Section.SEARCH, startSectionFor("On-Demand", vodEnabled = false))
        assertEquals(Section.SEARCH, startSectionFor("On-Demand", vodEnabled = true))
    }

    @Test fun `startup fallback does not rewrite the stored start section`() {
        // Stored choice "VOD" + flag off: the model starts on Live TV
        // (startSectionFor), but the persisted preference round-trips
        // unchanged, so turning the flag back on restores VOD startup.
        val stored = Preferences(startSection = "VOD", vodEnabled = false)
        val decoded = Preferences.decode(stored.json())
        assertEquals("VOD", decoded.startSection)
        assertFalse(decoded.vodEnabled)
        assertEquals(Section.LIVE, startSectionFor(decoded.startSection, decoded.vodEnabled))
        assertEquals(stored, decoded)
    }

    @Test fun `vod enabled survives the preferences json round trip both ways`() {
        val on = Preferences.decode(Preferences(vodEnabled = true).json())
        assertTrue(on.vodEnabled)
        assertEquals(Preferences(vodEnabled = true), on)
        val off = Preferences.decode(Preferences(vodEnabled = false).json())
        assertFalse(off.vodEnabled)
        assertEquals(Preferences(vodEnabled = false), off)
        assertTrue(Preferences(vodEnabled = true).json().getBoolean("vodEnabled"))
        assertFalse(Preferences(vodEnabled = false).json().getBoolean("vodEnabled"))
    }

    @Test fun `fresh install and pre-upgrade preferences both default to off`() {
        // Fresh install: the data-class default itself.
        assertFalse(Preferences().vodEnabled)
        // Pre-upgrade install: stored JSON from before the flag existed
        // has no vodEnabled key at all, and decodes to off.
        val stored = Preferences().json().apply { remove("vodEnabled") }
        assertFalse(stored.has("vodEnabled"))
        assertFalse(Preferences.decode(stored).vodEnabled)
        assertFalse(Preferences.decode(JSONObject()).vodEnabled)
    }

    @Test fun `account failover defaults on and round trips false`() {
        // Fresh install and pre-upgrade JSON (no accountFailover key) both default to on.
        assertTrue(Preferences().accountFailover)
        assertTrue(Preferences.decode(JSONObject()).accountFailover)
        val off = Preferences.decode(Preferences(accountFailover = false).json())
        assertFalse(off.accountFailover)
        assertEquals(Preferences(accountFailover = false), off)
        assertFalse(Preferences(accountFailover = false).json().getBoolean("accountFailover"))
        assertTrue(Preferences(accountFailover = true).json().getBoolean("accountFailover"))
    }

    @Test fun `vod routes are blocked while off and open while on`() {
        val provider = Provider("p", "Fixture Portal", "http://portal.example/stalker_portal/c/", mac = "00:1A:79:00:00:01")
        val vodRoutes = listOf(Route.Vod(provider), Route.Browse(Section.VOD))
        val otherRoutes = listOf(
            Route.Browse(Section.LIVE), Route.Browse(Section.SEARCH), Route.Settings, Route.Addons,
            Route.Channels(provider), Route.Detail(Title("tt1", "Fixture", "movie")))
        for (route in vodRoutes) {
            assertTrue("$route must be a VOD route", isVodRoute(route))
            assertTrue("$route must be blocked while off", vodRouteBlocked(route, vodEnabled = false))
            assertFalse("$route must be open while on", vodRouteBlocked(route, vodEnabled = true))
        }
        for (route in otherRoutes) {
            assertFalse("$route must not be a VOD route", isVodRoute(route))
            assertFalse("$route must never be blocked", vodRouteBlocked(route, vodEnabled = false))
            assertFalse("$route must never be blocked", vodRouteBlocked(route, vodEnabled = true))
        }
    }

    @Test fun `off transition lands on live tv when standing on a vod route`() {
        val provider = Provider("p", "Fixture Portal", "http://portal.example/stalker_portal/c/", mac = "00:1A:79:00:00:01")
        assertEquals(Route.Browse(Section.LIVE) to Section.LIVE, vodOffCurrent(Route.Vod(provider), Section.VOD))
        assertEquals(Route.Browse(Section.LIVE) to Section.LIVE, vodOffCurrent(Route.Browse(Section.VOD), Section.VOD))
    }

    @Test fun `off transition stays on non vod screens and only corrects the ambient section`() {
        // Settings / provider forms keep section==VOD when opened from the VOD
        // section; unchecking "Display VOD" there must not eject the user.
        assertEquals(Route.Settings to Section.LIVE, vodOffCurrent(Route.Settings, Section.VOD))
        assertEquals(Route.AddProvider to Section.LIVE, vodOffCurrent(Route.AddProvider, Section.VOD))
    }

    @Test fun `off transition leaves a live positioned screen unchanged`() {
        val provider = Provider("p", "Fixture Portal", "http://portal.example/stalker_portal/c/", mac = "00:1A:79:00:00:01")
        assertEquals(Route.Channels(provider) to Section.LIVE, vodOffCurrent(Route.Channels(provider), Section.LIVE))
    }

    @Test fun `history scrub rewrites vod locations and corrects ambient vod sections`() {
        val provider = Provider("p", "Fixture Portal", "http://portal.example/stalker_portal/c/", mac = "00:1A:79:00:00:01")
        val history = listOf(
            Location(Route.Vod(provider), Section.VOD),
            Location(Route.Browse(Section.VOD), Section.VOD),
            Location(Route.Settings, Section.VOD),
            Location(Route.Channels(provider), Section.LIVE))
        assertEquals(listOf(
            Location(Route.Browse(Section.LIVE), Section.LIVE),
            Location(Route.Browse(Section.LIVE), Section.LIVE),
            Location(Route.Settings, Section.LIVE),
            Location(Route.Channels(provider), Section.LIVE)),
            history.map(::scrubVodLocation))
    }

    /** Request-counting in-memory portal, in the StalkerSessionTest FakePortal style: no sockets. */
    private class FakePortal : Http() {
        val queries = CopyOnWriteArrayList<Map<String, String>>()
        override suspend fun text(url: String, method: String, timeout: Int, headers: Map<String, String>): String {
            val params = url.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.associate {
                val parts = it.split('=', limit = 2)
                URLDecoder.decode(parts[0], "UTF-8") to URLDecoder.decode(parts.getOrElse(1) { "" }, "UTF-8")
            }
            queries += params
            val body = when (params["action"]) {
                "handshake" -> """{"token":"token-1"}"""
                "get_profile" -> """{"id":42,"status":0}"""
                "get_genres" -> """[{"id":"1","title":"News"}]"""
                "get_all_channels" -> """{"total_items":1,"max_page_items":14,"data":[{"id":"1","name":"Channel One","cmd":"ffmpeg http://cdn.example/1.mpg","tv_genre_id":"1"}]}"""
                else -> throw HttpFailure(404)
            }
            return "{\"js\":$body}"
        }
        override suspend fun finalUrl(url: String, timeout: Int, headers: Map<String, String>): String = url
    }

    @Test fun `startup live and provider probe sequence issues zero vod requests`() = runBlocking {
        val portal = FakePortal()
        val repository = Repository(emptyList(), http = portal)
        val provider = Provider("p", "Fixture Portal", "http://portal.example/stalker_portal/c/", mac = "00:1A:79:00:00:01")
        // The exact portal sequence behind app start on Live TV, opening
        // Live, and the provider save/test probe (handshake+get_profile):
        // FleetModel itself makes no portal calls at startup, the probe
        // is auth-only, and Live is a type=itv catalog fetch.
        repository.probe(provider)
        val channels = repository.channels(provider)
        assertEquals(listOf("Channel One"), channels.map { it.name })
        // The sequence really happened (handshake, profile, itv catalog)…
        assertEquals(
            listOf("stb" to "handshake", "stb" to "get_profile", "itv" to "get_genres", "itv" to "get_all_channels"),
            portal.queries.map { it["type"] to it["action"] })
        // …and not one request in it was a VOD request.
        assertEquals(0, portal.queries.count { it["type"] == "vod" })
        assertTrue(portal.queries.none { it["action"] in setOf("get_categories", "get_genres_by_category_alias", "get_genres_by_category") && it["type"] == "vod" })
    }
}

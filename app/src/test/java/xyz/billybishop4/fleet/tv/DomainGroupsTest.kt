package xyz.billybishop4.fleet.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure tests for the domain-grouping migration and the group-scoped
 * stores: favorites and category visibility keyed by hostname group,
 * surviving account switches inside the group, with nothing lost on
 * upgrade. Fixtures are synthetic; no portal is contacted.
 */
class DomainGroupsTest {
    private fun provider(id: String, url: String, mac: String = "00:1A:79:00:00:0${id.first()}") =
        Provider(id, id, url, mac = mac)

    // Two accounts of one hostname group (scheme/port differ — one
    // group since the hostname-grouping feature) and one outsider.
    private val a = provider("a", "http://portal.example:8080/c/")
    private val b = provider("b", "https://portal.example/stalker_portal/")
    private val outsider = provider("c", "https://tv.portal.example/c/")
    private val providers = listOf(a, b, outsider)

    @Test fun `provider group key is the hostname with a per-profile fallback`() {
        assertEquals("portal.example", providerGroupKey(a))
        assertEquals("portal.example", providerGroupKey(b))
        assertEquals("tv.portal.example", providerGroupKey(outsider))
        val hostless = provider("d", "portal")
        assertEquals("provider:d", providerGroupKey(hostless))
    }

    @Test fun `category titles normalize case and whitespace`() {
        assertEquals("sports hd", normalizeCategoryTitle("  Sports   HD "))
        assertEquals("movies", normalizeCategoryTitle("MOVIES"))
        assertEquals("", normalizeCategoryTitle("   "))
    }

    // ---- Migration: union, nothing lost ----

    @Test fun `migration rewrites live favorites to the group key and unions`() {
        val chanA = Channel("10", "Chan A", "", "Sports")
        val chanB = Channel("11", "Chan B", "", "News")
        val stored = setOf(
            favoriteKey("a", chanA),
            favoriteKey("b", chanB),
            favoriteKey("c", chanA),
            "unknown-id/${chanA.identity}",
        )
        val migrated = DomainMigration.favoriteKeys(stored, providers)
        assertEquals(
            setOf(
                favoriteKey("portal.example", chanA),
                favoriteKey("portal.example", chanB),
                favoriteKey("tv.portal.example", chanA),
                "unknown-id/${chanA.identity}",
            ),
            migrated)
        // Idempotent: a second pass changes nothing.
        assertEquals(migrated, DomainMigration.favoriteKeys(migrated, providers))
    }

    @Test fun `migration unions live hidden categories across the group`() {
        val stored = mapOf(
            "a" to setOf("Sports", "News"),
            "b" to setOf("Kids", " sports "),
            "c" to setOf("Docs"),
        )
        val migrated = DomainMigration.hiddenLiveCategories(stored, providers)
        assertEquals(
            mapOf(
                "portal.example" to setOf("sports", "news", "kids"),
                "tv.portal.example" to setOf("docs"),
            ),
            migrated)
        assertEquals(migrated, DomainMigration.hiddenLiveCategories(migrated, providers))
    }

    @Test fun `migration rewrites vod favorite scopes and collapses group duplicates`() {
        val movie = VodMovie("41", "Heat", "ffmpeg http://cdn.example/41.mpg")
        val other = VodMovie("42", "Speed", "ffmpeg http://cdn.example/42.mpg")
        val stored = listOf(
            VodFavorite("a", movie),
            VodFavorite("b", movie), // same title favorited on the sibling: collapses, first wins
            VodFavorite("b", other),
            VodFavorite("c", movie),
        )
        val migrated = DomainMigration.vodFavorites(stored, providers)
        assertEquals(
            listOf(
                VodFavorite("portal.example", movie),
                VodFavorite("portal.example", other),
                VodFavorite("tv.portal.example", movie),
            ),
            migrated)
        assertEquals(migrated, DomainMigration.vodFavorites(migrated, providers))
    }

    @Test fun `migration rekeys the active map to hostnames`() {
        val stored = mapOf(
            "http://portal.example:8080" to "b",
            "https://portal.example:443" to "a", // second legacy entry for the group: first wins
            "https://tv.portal.example:443" to "c",
        )
        val migrated = DomainMigration.activeByHost(stored, providers)
        assertEquals(mapOf("portal.example" to "b", "tv.portal.example" to "c"), migrated)
        assertEquals(migrated, DomainMigration.activeByHost(migrated, providers))
    }

    @Test fun `legacy vod hidden ids translate to normalized titles`() {
        val categories = listOf(
            VodCategory("3", "Movies"),
            VodCategory("7", "  Kids  Zone "),
            VodCategory("9", "Docs"),
        )
        assertEquals(setOf("movies", "kids zone"), DomainMigration.legacyVodHiddenTitles(setOf("3", "7", "gone"), categories))
        assertEquals(emptySet<String>(), DomainMigration.legacyVodHiddenTitles(emptySet(), categories))
    }

    // ---- Group stores at work ----

    @Test fun `a live favorite written under one account renders under its sibling`() {
        val chan = Channel("10", "Chan", "", "Sports")
        val favorites = setOf(favoriteKey(providerGroupKey(a), chan))
        val channels = listOf(chan, Channel("11", "Other", "", "News"))
        // Rendering under account B: same group key, same selection.
        val visible = ChannelIndex(channels).select(
            providerGroupKey(b), "All channels", "", onlyFavorites = true,
            favorites = favorites, alphabetical = false, hiddenGroups = emptySet())
        assertEquals(listOf(chan), visible)
        // Under the outsider's group the same store yields nothing.
        assertTrue(ChannelIndex(channels).select(
            providerGroupKey(outsider), "All channels", "", onlyFavorites = true,
            favorites = favorites, alphabetical = false, hiddenGroups = emptySet()).isEmpty())
    }

    @Test fun `per group hidden categories filter both accounts catalogs`() {
        val sports = Channel("10", "A Sports", "", "Sports")
        val news = Channel("11", "B News", "", "News")
        val hidden = setOf(normalizeCategoryTitle("Sports"))
        val visible = ChannelIndex(listOf(sports, news)).select(
            "portal.example", "All channels", "", onlyFavorites = false,
            favorites = emptySet(), alphabetical = false, hiddenGroups = hidden)
        assertEquals(listOf(news), visible)
        // Raw (un-normalized) hidden values also match, for robustness.
        val visibleRaw = ChannelIndex(listOf(sports, news)).select(
            "portal.example", "All channels", "", onlyFavorites = false,
            favorites = emptySet(), alphabetical = false, hiddenGroups = setOf("Sports"))
        assertEquals(listOf(news), visibleRaw)
    }

    @Test fun `vod favorites listed for the group include titles favorited under a sibling`() {
        val movie = VodMovie("41", "Heat", "ffmpeg http://cdn.example/41.mpg")
        val stored = listOf(VodFavorite(providerGroupKey(a), movie))
        assertEquals(listOf(movie), vodFavoritesFor(stored, providerGroupKey(b)))
        assertEquals(emptyList<VodMovie>(), vodFavoritesFor(stored, providerGroupKey(outsider)))
    }
}

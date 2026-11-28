package xyz.billybishop4.fleet.tv

import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class VodCurationTest {
    @Test fun `suggestions keep dubbed and mixed categories out of the wrong filter`() {
        val expected = mapOf(
            "NETFLIX | HINDI SERIES" to VodCategoryGroup.HINDI,
            "HINDI DUB | ENGLISH MOVIES" to VodCategoryGroup.HINDI,
            "Tamil Movies" to VodCategoryGroup.SOUTH,
            "HINDI DUB | SOUTH MOVIES 4K" to VodCategoryGroup.SOUTH,
            "Telugu dubbed in Hindi" to VodCategoryGroup.SOUTH,
            "English Series" to VodCategoryGroup.ENGLISH,
            "Hindi & Tamil" to VodCategoryGroup.HIDDEN,
            "English and Spanish" to VodCategoryGroup.HIDDEN,
            "Telugu" to VodCategoryGroup.HIDDEN,
            "Unlabeled Collection" to VodCategoryGroup.HIDDEN,
        )
        expected.forEach { (name, group) -> assertEquals(name, group, suggestedVodGroup(VodCategory("1", name))) }
        assertEquals(VodCategoryGroup.ENGLISH, suggestedVodGroup(VodCategory("2", "Collection", "english-series")))
    }

    @Test fun `layout falls back to posters and category overrides remain profile scoped`() {
        val preferences = Preferences.decode(JSONObject("""{"resume":false}"""))
        assertFalse(preferences.simpleVodLayout)
        assertFalse(preferences.resume)
        assertTrue(Preferences.decode(preferences.copy(simpleVodLayout = true).json()).simpleVodLayout)

        val saved = mapOf(
            "profile-a" to mapOf("1" to VodCategoryGroup.SOUTH, "2" to VodCategoryGroup.HIDDEN),
            "profile-b" to mapOf("2" to VodCategoryGroup.ENGLISH),
        )
        val roundTrip = decodeVodCategoryGroups(encodeVodCategoryGroups(saved))
        assertEquals(saved, roundTrip)
        assertTrue(decodeVodCategoryGroups(JSONObject("""{"profile":{"1":"UNKNOWN"}}""")).isEmpty())
        val categories = listOf(VodCategory("1", "Collection"), VodCategory("2", "Tamil Movies"))
        assertEquals(listOf("1"), curatedVodCategories(categories, VodCategoryGroup.SOUTH, roundTrip.getValue("profile-a")).map { it.id })
        assertEquals(listOf("2"), curatedVodCategories(categories, VodCategoryGroup.ENGLISH, roundTrip.getValue("profile-b")).map { it.id })
    }

    @Test fun `paging rotates categories and preserves the source of each unique title`() = runBlocking {
        val pager = CuratedVodPages(listOf(VodCategory("a", "Hindi A"), VodCategory("b", "Hindi B")), "")
        val requested = mutableListOf<Pair<String, Int>>()
        val one = movie("1", "First")
        val two = movie("2", "Second")
        val three = movie("3", "Third")
        suspend fun fetch(category: String, page: Int, query: String): VodPage {
            assertEquals("", query)
            requested += category to page
            return when (category to page) {
                "a" to 1 -> VodPage(listOf(one), 2, 1)
                "b" to 1 -> VodPage(listOf(one, two), 2, 2)
                "a" to 2 -> VodPage(listOf(three), 2, 1)
                else -> error("Unexpected page")
            }
        }
        assertEquals(listOf(CuratedVodEntry("a", one)), pager.next(::fetch))
        assertEquals(listOf(CuratedVodEntry("b", two)), pager.next(::fetch))
        assertEquals(listOf(CuratedVodEntry("a", three)), pager.next(::fetch))
        assertEquals(listOf("a" to 1, "b" to 1, "a" to 2), requested)
        assertFalse(pager.hasMore)
    }

    @Test fun `when search is ignored one load checks one page per category and filters locally`() = runBlocking {
        val pager = CuratedVodPages(listOf(VodCategory("a", "English")), "  THE    Show ")
        val title = movie("2", "The Show Season One")
        suspend fun fetch(category: String, page: Int, query: String): VodPage {
            assertEquals("a", category)
            assertEquals("  THE    Show ", query)
            return if (page == 1) VodPage(listOf(movie("1", "Other")), 2, 1) else VodPage(listOf(title), 2, 1)
        }
        assertTrue(pager.next(::fetch).isEmpty())
        assertTrue(pager.limitedSearch)
        assertTrue(pager.hasMore)
        assertEquals(listOf(CuratedVodEntry("a", title)), pager.next(::fetch))
        assertFalse(pager.hasMore)
    }

    @Test fun `unsupported search falls back to browse and repeated pages terminate`() = runBlocking {
        val pager = CuratedVodPages(listOf(VodCategory("a", "Hindi")), "find me")
        val title = movie("1", "Find Me")
        val queries = mutableListOf<String>()
        suspend fun fetch(category: String, page: Int, query: String): VodPage {
            queries += query
            if (query.isNotEmpty()) throw HttpFailure(400)
            return VodPage(listOf(title), -1, 1)
        }
        assertEquals(listOf(CuratedVodEntry("a", title)), pager.next(::fetch))
        assertTrue(pager.limitedSearch)
        assertTrue(pager.next(::fetch).isEmpty())
        assertFalse(pager.hasMore)
        assertEquals(listOf("find me", "", ""), queries)
    }

    private fun movie(id: String, name: String) = VodMovie(id, name, "/media/$id.mpg")
}

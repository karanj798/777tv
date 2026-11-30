package xyz.billybishop4.fleet.tv

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Local-store VOD favorites (Karan's branch (b), 2026-11-28): the
 * pure core behind Store.vodFavorites — snapshot JSON round-trip,
 * the symmetric toggle, per-scope isolation, malformed-entry
 * skipping — plus a regression pin that this feature adds no
 * favorites parameters to the portal browse call. Fixtures are
 * synthetic; no portal is contacted and nothing here touches the
 * portal's server-side favorites protocol.
 */
class VodFavoritesTest {
    private fun movie(id: String = "41", name: String = "Heat") = VodMovie(
        id = id, name = name, command = "ffmpeg http://cdn.example/$id.mpg",
        poster = "http://cdn.example/$id.jpg", year = "1995", rating = "8.2",
        description = "A heist film.", duration = "170", genres = "Crime, Drama",
        series = listOf(1, 2, 3), isSeries = true, hasFiles = true)

    @Test fun `favorite json round trip preserves every field`() {
        val original = VodFavorite("provider-a", movie())
        val decoded = VodFavorite.decode(original.json())
        assertEquals(original, decoded)

        // hasFiles false and unreported (null) both survive distinctly.
        val noFiles = VodFavorite("provider-a", movie().copy(hasFiles = false))
        assertEquals(noFiles, VodFavorite.decode(noFiles.json()))
        assertEquals(false, VodFavorite.decode(noFiles.json())!!.movie.hasFiles)
        val unreported = VodFavorite("provider-a", movie().copy(hasFiles = null, series = emptyList(), isSeries = false))
        assertEquals(unreported, VodFavorite.decode(unreported.json()))
        assertNull(VodFavorite.decode(unreported.json())!!.movie.hasFiles)

        // The stored form is one object with the provider and the movie snapshot.
        val stored = original.json()
        assertEquals("provider-a", stored.getString("providerId"))
        assertEquals("41", stored.getJSONObject("movie").getString("id"))
        assertEquals(JSONArray(listOf(1, 2, 3)).toString(), stored.getJSONObject("movie").getJSONArray("series").toString())
    }

    @Test fun `toggle is symmetric and appends a snapshot`() {
        val m = movie()
        val once = toggleVodFavorite(emptyList(), "provider-a", m)
        assertEquals(listOf(VodFavorite("provider-a", m)), once)
        val twice = toggleVodFavorite(once, "provider-a", m)
        assertEquals(emptyList<VodFavorite>(), twice)
        val thrice = toggleVodFavorite(twice, "provider-a", m)
        assertEquals(once, thrice)
    }

    @Test fun `favorites are isolated per scope even with identical movie ids`() {
        // The scope is the profile's hostname group key: two accounts of
        // one group pass the same scope and share the entry; another
        // group is a different scope and is fully isolated.
        val shared = movie(id = "9")
        var list = toggleVodFavorite(emptyList(), "portal.example", shared)
        assertEquals(listOf(shared), vodFavoritesFor(list, "portal.example"))
        assertEquals(emptyList<VodMovie>(), vodFavoritesFor(list, "other.example"))

        // Toggling under the shared scope removes the group's only
        // entry — a sibling account's view of the same scope.
        list = toggleVodFavorite(list, "portal.example", shared)
        assertEquals(emptyList<VodMovie>(), vodFavoritesFor(list, "portal.example"))

        // A different scope's snapshot of the same movie id is untouched.
        list = toggleVodFavorite(list, "other.example", shared)
        list = toggleVodFavorite(list, "portal.example", shared)
        list = toggleVodFavorite(list, "portal.example", shared)
        assertEquals(emptyList<VodMovie>(), vodFavoritesFor(list, "portal.example"))
        assertEquals(listOf(shared), vodFavoritesFor(list, "other.example"))
    }

    @Test fun `malformed entries are skipped without failing the valid ones`() {
        val good = VodFavorite("provider-a", movie())
        val stored = JSONArray().apply {
            put(good.json())
            put(JSONObject().put("providerId", "provider-a").put("movie",
                JSONObject().put("id", "1").put("name", "No Command"))) // missing command
            put(JSONObject().put("providerId", "provider-a").put("movie",
                JSONObject().put("name", "No Id").put("command", "ffmpeg http://cdn.example/x.mpg"))) // missing id
            put(JSONObject().put("movie", good.json().getJSONObject("movie"))) // missing providerId
            put("not an object")
            put(JSONObject().put("providerId", "provider-a").put("movie",
                JSONObject().put("id", "2").put("command", "ffmpeg http://cdn.example/2.mpg"))) // missing name
        }
        val decoded = (0 until stored.length()).mapNotNull { stored.optJSONObject(it) }.mapNotNull { VodFavorite.decode(it) }
        assertEquals(listOf(good), decoded)
        // The pure decode itself also rejects each broken shape directly.
        assertNull(decodeVodMovie(JSONObject().put("id", "1").put("name", "X")))
        assertNull(VodFavorite.decode(JSONObject().put("providerId", "provider-a")))
    }

    @Test fun `browse params stay exactly mains map with no favorites additions`() {
        val params = vodBrowseParams("3", "*", page = 1)
        assertEquals(
            linkedMapOf(
                "movie_id" to "0", "season_id" to "0", "episode_id" to "0",
                "category" to "3", "genre" to "*", "sortby" to "added",
                "fav" to "0", "hd" to "0", "not_ended" to "0", "p" to "1"),
            params)
        assertEquals(
            listOf("movie_id", "season_id", "episode_id", "category", "genre", "sortby", "fav", "hd", "not_ended", "p"),
            params.keys.toList())
        assertFalse(params.containsKey("search"))
    }
}

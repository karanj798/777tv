package xyz.billybishop4.fleet.tv

import java.net.URI
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONObject

data class Title(
    val id: String, val name: String, val type: String = "movie", val year: String = "",
    val poster: String = "", val background: String = "", val description: String = "",
    val rating: String = "", val genres: List<String> = emptyList(),
    val episodes: List<Episode> = emptyList(),
) {
    val key get() = "$type/$id"
    fun json() = JSONObject().put("id", id).put("name", name).put("type", type)
        .put("year", year).put("poster", poster).put("background", background)
        .put("description", description).put("imdbRating", rating).put("genres", JSONArray(genres))
}
data class Episode(val id: String, val season: Int, val number: Int, val name: String, val description:String="") {
    val label get() = "S$season · E$number  $name"
}
data class Stream(val name: String, val url: String, val description: String = "", val sizeBytes: Double? = null,
    val addonName:String="",val headers:Map<String,String> = emptyMap()) {
    val identity:String=java.util.UUID.nameUUIDFromBytes((url+"\n"+headers.toSortedMap().entries.joinToString("\n"){it.key+":"+it.value}).toByteArray(Charsets.UTF_8)).toString()
    val label get() = name.lineSequence().firstOrNull()?.ifBlank { addonName.ifBlank { "Stream" } } ?: "Stream"
}
data class Shelf(val name: String, val titles: List<Title>,val id:String=name)
data class Progress(val title: Title, val episode: Episode?, val positionMs: Long, val durationMs: Long, val updated: Long) {
    val key get() = title.key + (episode?.id?.let { "/$it" } ?: "")
    val finished get() = durationMs > 0 && positionMs.toDouble() / durationMs >= .95
}
data class Provider(val id: String, val name: String, val url: String, val kind: String = "stalker", val username: String = "", val password: String = "", val userAgent: String = "",
    val mac: String = "", val serialNumber: String = "", val deviceId: String = "", val deviceId2: String = "", val signature: String = "",
    val stbType: String = "MAG250", val timezone: String = "", val hwVersion: String = "",
    val hwVersion2: String = "", val pin: String = "", val version: String = "", val imageVersion: String = "")
data class Channel(val id: String, val name: String, val url: String, val group: String = "Channels", val logo: String = "", val headers: Map<String, String> = emptyMap(), val command: String = "", val number: String = "") {
    val identity = channelIdentity(id, name, url, group)
    val searchName = name.lowercase(java.util.Locale.ROOT)
}
data class GuideProgram(val name: String, val startMs: Long, val endMs: Long, val description: String = "")
/** A Stalker portal VOD category or genre; both lists share the id/title shape. [alias] is set on categories: the portal's genre call is keyed by it. */
data class VodCategory(val id: String, val title: String, val alias: String = "")
/**
 * One row from a portal VOD list. [command] is the portal's opaque play
 * command, only ever sent back to that portal's create_link as data.
 * A row is a TV show when the portal marks it as series or carries a
 * [series] episode-number list: the list itself contains shows alongside
 * movies, and a show plays by passing the chosen episode number back to
 * create_link (or by drilling into its seasons/episodes, see VodDetailRow).
 * [hasFiles] mirrors the portal client's own branch condition: explicitly
 * false means the row plays in place (with the flat [series] picker when
 * the list is non-empty); true or unreported means selecting the row
 * drills into its seasons/episodes/files first.
 */
data class VodMovie(val id: String, val name: String, val command: String, val poster: String = "", val year: String = "",
    val rating: String = "", val description: String = "", val duration: String = "", val genres: String = "",
    val series: List<Int> = emptyList(), val isSeries: Boolean = false, val hasFiles: Boolean? = null) {
    fun asTitle() = Title(id, name, if (isSeries) "series" else "movie", year, poster, description = description, rating = rating)
}
/** One page of a portal VOD list; [pageSize] is the portal-reported page capacity, 0 when it does not report one. [totalItems] is -1 when the portal reports no usable total. */
data class VodPage(val movies: List<VodMovie>, val totalItems: Int, val pageSize: Int)
/**
 * One locally stored VOD favorite: a snapshot of the title's list row,
 * kept per provider group because VOD rows are paged — an id alone
 * could not render the favorites list without refetching the catalog.
 * [providerId] carries the scope the favorite belongs to: since the
 * domain-grouping feature that is the profile's hostname group key
 * (see [providerGroupKey]), so every account of the group shares the
 * favorite; the JSON key keeps its historical name. Favorites are
 * local only (Karan's call, 2026-11-28): nothing here is ever sent to
 * the portal. The snapshot carries every field the UI, playback and
 * drill-down need, so a favorite behaves exactly like its browse row.
 */
data class VodFavorite(val providerId: String, val movie: VodMovie) {
    fun json(): JSONObject = JSONObject().put("providerId", providerId).put("movie", encodeVodMovie(movie))
    companion object {
        /** Decodes one stored entry; null when it lacks a provider or anything playback needs (id, name, command), so corrupt entries are skipped, never fatal. */
        fun decode(j: JSONObject): VodFavorite? {
            val providerId = j.optString("providerId")
            val movie = j.optJSONObject("movie")?.let { decodeVodMovie(it) }
            return if (providerId.isBlank() || movie == null) null else VodFavorite(providerId, movie)
        }
    }
}
/** Encodes a VOD row for local storage; the nullable [VodMovie.hasFiles] is written as an explicit null so "unreported" survives the round-trip. */
fun encodeVodMovie(movie: VodMovie): JSONObject = JSONObject().apply {
    put("id", movie.id); put("name", movie.name); put("command", movie.command)
    put("poster", movie.poster); put("year", movie.year); put("rating", movie.rating)
    put("description", movie.description); put("duration", movie.duration); put("genres", movie.genres)
    put("series", JSONArray(movie.series)); put("isSeries", movie.isSeries)
    if (movie.hasFiles != null) put("hasFiles", movie.hasFiles) else put("hasFiles", JSONObject.NULL)
}
/** Decodes a stored VOD row; null when id, name or command is missing — such a row could never play. */
fun decodeVodMovie(j: JSONObject): VodMovie? {
    val id = j.optString("id"); val name = j.optString("name"); val command = j.optString("command")
    if (id.isBlank() || name.isBlank() || command.isBlank()) return null
    return VodMovie(
        id = id, name = name, command = command,
        poster = j.optString("poster"), year = j.optString("year"), rating = j.optString("rating"),
        description = j.optString("description"), duration = j.optString("duration"), genres = j.optString("genres"),
        series = j.optJSONArray("series")?.let { a -> (0 until a.length()).map { a.optInt(it) }.filter { it > 0 } } ?: emptyList(),
        isSeries = j.optBoolean("isSeries"),
        hasFiles = if (j.has("hasFiles") && !j.isNull("hasFiles")) j.optBoolean("hasFiles") else null,
    )
}
/** Symmetric favorite toggle: a present (scope, movie) entry is removed, an absent one is appended as a snapshot. Other scopes' entries never move. */
fun toggleVodFavorite(list: List<VodFavorite>, scope: String, movie: VodMovie): List<VodFavorite> =
    if (list.any { it.providerId == scope && it.movie.id == movie.id })
        list.filterNot { it.providerId == scope && it.movie.id == movie.id }
    else list + VodFavorite(scope, movie)
/** One scope's favorited movies, in the order they were favorited. */
fun vodFavoritesFor(list: List<VodFavorite>, scope: String): List<VodMovie> =
    list.filter { it.providerId == scope }.map { it.movie }
/** How selecting a VOD list row proceeds: play in place, pick an episode from the row's flat episode list first, or drill into seasons/episodes/files. */
enum class VodRowFlow { PLAY, EPISODE_PICKER, DRILL }
/** Which level of a series drill-down a VodDetailRow belongs to, from the portal's own row flags. */
enum class VodDetailKind { SEASON, EPISODE, FILE }
/**
 * One row of a series drill-down (the vod get_ordered_list follow-up with
 * movie_id/season_id/episode_id): a season to open, an episode to open, or
 * a playable file. [command] is set on files only and is only ever sent
 * back to that portal's create_link as data. [seriesNumber] is the
 * episode's number within its season, on episode rows.
 */
data class VodDetailRow(val id: String, val name: String, val kind: VodDetailKind, val command: String = "", val seriesNumber: Int = 0)
/** One page of a series drill-down list; same total/page-size conventions as VodPage. */
data class VodDetailPage(val rows: List<VodDetailRow>, val totalItems: Int, val pageSize: Int)
data class Watch(val title: Title, val stream: Stream, val episode: Episode? = null, val headers: Map<String, String> = emptyMap(), val live: Boolean = false,
    val provider: Provider? = null, val channel: Channel? = null)

/**
 * Whether playing this watch writes a stored progress entry — the one
 * store behind both Continue Watching and resume. Live TV never
 * records. Portal VOD never records either (Karan's rule, 2026-11-28:
 * content from the VOD tab must not land in Continue Watching; a
 * portal watch is the one carrying a provider with no channel, as
 * StalkerClient.vodWatch builds it). On-Demand watches carry no
 * provider and record as before.
 */
internal fun Watch.recordsProgress(): Boolean = !live && !(provider != null && channel == null)

object Decode {
    fun title(j: JSONObject, fallbackType: String = "movie"): Title {
        val id = j.optString("id").ifBlank { j.optString("imdb_id") }
        val episodes = j.optJSONArray("videos")?.objects()?.mapNotNull { v ->
            val s = v.optInt("season", -1); val e = v.optInt("episode", v.optInt("number", -1))
            val description=(v.opt("description") as? String).orEmpty().ifBlank { (v.opt("overview") as? String).orEmpty() }
            if (s < 0 || e < 0) null else Episode(v.optString("id").ifBlank { "$id:$s:$e" }, s, e, v.optString("name").ifBlank { v.optString("title") },description)
        } ?: emptyList()
        return Title(id, j.optString("name").ifBlank { id }, j.optString("type").ifBlank { fallbackType },
            j.optString("releaseInfo").ifBlank { j.optString("year") }, j.optString("poster"), j.optString("background"),
            j.optString("description").ifBlank { j.optString("overview") }, j.optString("imdbRating"),
            (j.optJSONArray("genres") ?: j.optJSONArray("genre"))?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList(),
            episodes.distinctBy { it.id }.sortedWith(compareBy({ it.season }, { it.number })))
    }
    fun titles(a: JSONArray, type: String = "movie") = a.objects().map { title(it, type) }.filter { it.id.isNotBlank() }.distinctBy { it.key }
    fun streams(j: JSONObject, base: String): List<Stream> = j.optJSONArray("streams")?.objects()?.mapNotNull { s ->
        val url = runCatching { URI(base + "/").resolve(s.optString("url")).toString() }.getOrNull()
        if (s.optString("url").isBlank() || !isHttp(url.orEmpty())) null else {
            val desc = s.optString("title").ifBlank { s.optString("description") }
            Stream(s.optString("name", "Stream"), url!!, desc, size(desc))
        }
    }?.sortedWith(compareBy<Stream> { it.sizeBytes == null }.thenByDescending { it.sizeBytes }) ?: emptyList()
    fun size(s: String): Double? {
        val match = Regex("([0-9]+(?:\\.[0-9]+)?)\\s*(TB|GB|MB|KB|B)\\b", RegexOption.IGNORE_CASE).find(s) ?: return null
        val power = listOf("B", "KB", "MB", "GB", "TB").indexOf(match.groupValues[2].uppercase())
        return match.groupValues[1].toDoubleOrNull()?.times(Math.pow(1000.0, power.toDouble()))?.takeIf { it > 0 && it.isFinite() }
    }
}
fun JSONArray.objects() = (0 until length()).mapNotNull { optJSONObject(it) }
fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
fun isHttp(s: String) = runCatching { val u = URI(s); u.scheme?.lowercase(java.util.Locale.ROOT) in listOf("https", "http") && !u.host.isNullOrBlank() && u.userInfo == null }.getOrDefault(false)
fun baseUrl(s: String): String {
    val u = URI(s.trim())
    require(isHttp(s.trim()) && u.userInfo == null) { "Enter an HTTP or HTTPS server address." }
    val path = u.path.trimEnd('/').removeSuffix("/watch")
    return URI(u.scheme, u.rawAuthority, path, null, null).toString().trimEnd('/')
}
fun query(url: String, args: Map<String, String>): String {
    val u = URI(url)
    val existing = u.rawQuery.orEmpty().split('&').filter { it.isNotBlank() && it.substringBefore('=') !in args }
    val raw = (existing + args.map { "${enc(it.key)}=${enc(it.value)}" }).joinToString("&")
    return url.substringBefore('#').substringBefore('?') + if (raw.isEmpty()) "" else "?$raw"
}

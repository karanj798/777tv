package xyz.billybishop4.fleet.tv

import java.net.URI
import java.util.Locale
import java.util.TimeZone
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Optional provider-issued identity values are never invented or substituted. */
fun validatedPortal(p: Provider): Provider {
    if (p.kind != "stalker") throw UserMessage("Edit this provider to configure a Stalker portal.")
    portalAddress(p.url)
    val mac = p.mac.trim().replace('-', ':').uppercase(Locale.ROOT)
    if (!Regex("(?:[0-9A-F]{2}:){5}[0-9A-F]{2}").matches(mac)) throw UserMessage("Enter the portal's registered MAC address, for example 00:1A:79:12:34:56.")
    if (listOf(p.userAgent, p.serialNumber, p.deviceId, p.deviceId2, p.signature, p.stbType, p.timezone, p.hwVersion, p.hwVersion2, p.pin, p.version, p.imageVersion).any { it.any { c -> c == '\r' || c == '\n' } })
        throw UserMessage("Device settings must each be a single line.")
    if (p.username.isBlank() != p.password.isBlank()) throw UserMessage("Enter both username and password, or leave both empty.")
    if (p.timezone.isNotBlank() && p.timezone.trim() !in TimeZone.getAvailableIDs()) throw UserMessage("Enter a valid timezone, such as America/Los_Angeles.")
    if (p.imageVersion.isNotBlank() && !Regex("[0-9]{1,10}").matches(p.imageVersion.trim())) throw UserMessage("Image Version must be a number, or empty for the default.")
    val model = p.stbType.trim().ifBlank { "MAG250" }
    if (!Regex("[A-Za-z0-9_-]{1,32}").matches(model)) throw UserMessage("Enter a valid STB model, such as MAG250.")
    return p.copy(name = p.name.trim().ifBlank { URI(p.url.trim()).host }, url = p.url.trim(), mac = mac,
        username = p.username.trim(), serialNumber = p.serialNumber.trim(), deviceId = p.deviceId.trim(), deviceId2 = p.deviceId2.trim(),
        signature = p.signature.trim(), stbType = model, timezone = p.timezone.trim(), hwVersion = p.hwVersion.trim(),
        hwVersion2 = p.hwVersion2.trim(), pin = p.pin.trim(), version = p.version.trim(), imageVersion = p.imageVersion.trim())
}

internal data class PortalAddress(val endpoints: List<String>, val referer: String, val base: String)
internal fun portalAddress(value: String): PortalAddress {
    if (!isHttp(value.trim())) throw UserMessage("Enter an HTTP or HTTPS portal address.")
    val uri = URI(value.trim()); val path = uri.rawPath.trimEnd('/')
    val root = when {
        path.endsWith("/server/load.php") -> path.removeSuffix("/server/load.php")
        path.endsWith(".php") -> path.substringBeforeLast('/', "")
        path.endsWith("/c") -> path.removeSuffix("/c")
        else -> path
    }
    val origin = "${uri.scheme}://${uri.rawAuthority}"
    val suffix = uri.rawQuery?.let { "?$it" }.orEmpty()
    val endpoints = if (path.endsWith(".php")) listOf(origin + uri.rawPath + suffix)
        else listOf("$origin$root/server/load.php$suffix", "$origin$root/portal.php$suffix")
    return PortalAddress(endpoints, "$origin$root/c/", "$origin$root/")
}

/**
 * Candidate portal addresses for discovery, best first: the entered address,
 * the address its redirects land on, ancestor prefixes of both paths, and the
 * well-known /stalker_portal/ prefix. Endpoints are deduplicated across
 * candidates so no URL is handshaken twice.
 */
internal fun discoveryAddresses(entered: String, resolved: String?): List<PortalAddress> {
    val out = mutableListOf<PortalAddress>(); val seen = mutableSetOf<String>()
    fun add(value: String) {
        val address = runCatching { portalAddress(value) }.getOrNull() ?: return
        val fresh = address.endpoints.filter { seen.add(it) }
        if (fresh.isNotEmpty()) out += address.copy(endpoints = fresh)
    }
    fun ancestors(value: String) {
        val uri = runCatching { URI(value.trim()) }.getOrNull() ?: return
        val origin = "${uri.scheme}://${uri.rawAuthority}"
        var path = uri.rawPath.orEmpty().trimEnd('/')
        while (path.isNotEmpty()) {
            path = path.substringBeforeLast('/', "")
            add(origin + path + "/")
        }
    }
    add(entered)
    // A cross-origin redirect target never receives this portal's MAC cookie,
    // so only same-origin redirect results feed discovery.
    if (!resolved.isNullOrBlank() && resolved != entered && sameOrigin(entered, resolved)) { add(resolved); ancestors(resolved) }
    ancestors(entered)
    runCatching { URI(entered.trim()) }.getOrNull()?.let { add("${it.scheme}://${it.rawAuthority}/stalker_portal/") }
    return out
}

private class ExpiredPortal : java.io.IOException()
private class WrongEndpoint : java.io.IOException()

private const val PORTAL_DENIED_MESSAGE = "The portal denied access for this account or device. Check the registered MAC and optional device credentials."

/** The portal denied this account outright; re-authentication cannot fix it, but a sibling account on the same host may serve. Message is byte-identical to the plain [UserMessage] it replaces. */
internal open class PortalDeniedException(message: String = PORTAL_DENIED_MESSAGE) : UserMessage(message)

/**
 * `get_profile` answered but rejected this account or device
 * (`status != 0` or `blocked != 0`): denial semantics, like
 * [PortalDeniedException] — re-authentication cannot fix a rejected
 * account/device, so selection moves to a sibling immediately and the
 * failure is stamped — with the rejection's own user-facing message,
 * byte-identical to the plain [UserMessage] it replaces.
 */
internal class PortalProfileRejectedException : PortalDeniedException(
    "The portal rejected this account or device. Check your provider's registered MAC and device settings.")

/** The portal kept rejecting this account's token after the single re-authentication; a sibling account on the same host may serve. Message is byte-identical to the plain [UserMessage] it replaces. */
internal class PortalAuthFailedException : UserMessage("Portal authorization failed. Check the registered MAC and optional device credentials.")

/**
 * The session's token was rejected while re-authentication was deferred:
 * the caller (the Repository failover wrapper) decides whether a sibling
 * account serves first and spends this account's single re-authentication
 * only as a last resort, so a token stolen by another client (the user
 * logging in via a different app) yields instead of being stolen back.
 * Internal signal between the client and the wrapper; never shown.
 */
internal class PortalTokenDiedException : java.io.IOException()

/** Verdict for a portal answer that is not a JSON envelope, from [classifyBareBody]. */
private enum class BareBody { AUTH_FAILED, ACCESS_DENIED, EMPTY, HTML, OTHER }

/**
 * Normalizes a raw portal body for classification and parsing: BOM
 * characters are dropped wherever they appear among the leading
 * whitespace (a transport usually adds one leading BOM, but padding can
 * precede it), and both ends are trimmed.
 */
private fun normalizePortalBody(raw: String): String =
    raw.dropWhile { it == '\uFEFF' || it.isWhitespace() }
        .trimEnd { it == '\uFEFF' || it.isWhitespace() }

/**
 * Anchored phrase match for the portal's bare-text signals: the whole
 * body, compared case-insensitively, with one optional trailing period.
 * [phrase] is the lower-case signal without its period
 * ("authorization failed", "access denied").
 */
private fun isPortalPhrase(body: String, phrase: String): Boolean =
    body.removeSuffix(".").equals(phrase, ignoreCase = true)

/**
 * Classifies a normalized portal body that may not be JSON. Whole-body
 * matches classify first: the auth-failure / denial phrases (bare, or
 * wrapped as a JSON string), an empty body, or an HTML page. Bodies
 * that match none of those are then checked for the phrases as
 * substrings (case-insensitive): every recurrence of the dead-token
 * trap on a real portal was a near-variant of the same two texts — a
 * warning prefix, trailing junk — that the anchored match let fall
 * through with the dead token still cached. The HTML check stays
 * before the substring checks, so a web page that merely contains the
 * words still classifies as a web page. The residual risk is bounded:
 * a non-HTML junk body containing a phrase triggers at most the one
 * re-authentication the session layer already allows per operation.
 */
private fun classifyBareBody(normalized: String): BareBody {
    if (normalized.isEmpty()) return BareBody.EMPTY
    val unquoted = if (normalized.length >= 2 && normalized.first() == '"' && normalized.last() == '"')
        normalizePortalBody(normalized.substring(1, normalized.lastIndex)) else normalized
    if (isPortalPhrase(unquoted, "authorization failed")) return BareBody.AUTH_FAILED
    if (isPortalPhrase(unquoted, "access denied")) return BareBody.ACCESS_DENIED
    if (normalized.startsWith("<")) return BareBody.HTML
    if (normalized.contains("authorization failed", ignoreCase = true)) return BareBody.AUTH_FAILED
    if (normalized.contains("access denied", ignoreCase = true)) return BareBody.ACCESS_DENIED
    return BareBody.OTHER
}

/** Maximum characters of an unexpected portal reply quoted in its error message. */
private const val REPLY_SNIPPET_CHARS = 120

/**
 * The marker [replySnippet] prefixes its quote with. Shared so the
 * post-import consistency report can strip the snippet by the exact
 * same string the producer emits — if the format ever changes, the
 * strip and its pinning test move with it instead of silently
 * stopping matching.
 */
internal const val REPLY_SNIPPET_MARKER = " Reply begins: \""

/**
 * A short, sanitized quote of an unexpected portal reply for the
 * invalid-response error, so the next unrecognized shape self-reports
 * instead of needing another blind classification round. Control and
 * non-printable characters become '·' and whitespace runs collapse to
 * single spaces. The quote is portal response text; the length cap
 * bounds it even if a malformed reply echoed request data.
 */
private fun replySnippet(normalizedBody: String): String {
    val cleaned = buildString(normalizedBody.length) {
        var lastWasSpace = false
        for (c in normalizedBody) {
            when {
                c.isWhitespace() -> { if (!lastWasSpace) append(' '); lastWasSpace = true }
                c.code < 0x20 || c.code in 0x7F..0x9F -> { append('·'); lastWasSpace = false }
                else -> { append(c); lastWasSpace = false }
            }
        }
    }.trim().take(REPLY_SNIPPET_CHARS).dropLastWhile { it.isHighSurrogate() }
    return if (cleaned.isEmpty()) "" else "$REPLY_SNIPPET_MARKER$cleaned\""
}

/**
 * The device-identity parameters a profile presents in `get_profile`
 * (and, for device_id/device_id2, in `do_auth`): trimmed, non-blank
 * values only, exactly as sent on the wire (the session's provider
 * has already been through [validatedPortal], which trims; trimming
 * here too makes the map exact for any profile). The single
 * construction site — the session sends this map and the post-import
 * consistency check compares against it, so the two can never drift.
 */
internal fun wireIdentity(p: Provider): Map<String, String> = mapOf(
    "sn" to p.serialNumber.trim(), "device_id" to p.deviceId.trim(),
    "device_id2" to p.deviceId2.trim(), "signature" to p.signature.trim(),
    "hw_version_2" to p.hwVersion2.trim(), "pin" to p.pin.trim(),
).filterValues { it.isNotEmpty() }

/**
 * Portal operations share one authenticated session per provider, cached in
 * memory only: the token never reaches disk or a log, and it is dropped the
 * moment the portal rejects it. Re-authentication after a rejection goes
 * through the same throttled handshake path as a first login.
 */
class StalkerClient(
    private val http: Http,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val delayMs: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
) {
    companion object {
        /** Pause before the single allowed re-authentication after a token is rejected. */
        const val REAUTH_DELAY_MS: Long = 2000
        /** Minimum spacing between handshakes across operations, so portals are not bombarded with token requests. */
        const val MIN_HANDSHAKE_INTERVAL_MS: Long = 2000
        /** How many providers keep a reusable session; beyond this the least recently used session is forgotten. */
        const val SESSION_CACHE_SIZE: Int = 4
        /** How long a period-wide get_epg_info fallback response is reused per provider; matches the Repository guide cache TTL. */
        const val EPG_FALLBACK_CACHE_MS: Long = 300_000
        /**
         * Backstop bound on pages fetched for one series drill-down
         * level. Termination is data-driven (see VodDetailAccumulator);
         * this only guards against a portal fabricating endless distinct
         * pages. Portal page sizes are at least 14 in practice, so 20
         * pages still cover 280+ rows — far beyond one season's episodes
         * or one episode's files.
         */
        const val MAX_DETAIL_PAGES: Int = 20
    }
    private val operations = Mutex()
    // Only touched while holding the operations mutex, which every session does.
    private var lastHandshakeAtMs: Long? = null
    private val sessions = LruMap<Provider, Session>(SESSION_CACHE_SIZE) { it.invalidate() }
    // Period-wide get_epg_info fallback responses (raw result + fetch time),
    // keyed by provider hash. Only touched inside session(), i.e. while
    // holding the operations mutex, like the session state above.
    private val epgInfoCache = mutableMapOf<Int, Pair<Long, Any>>()
    /**
     * Runs [block] in [provider]'s authenticated session. A token
     * rejection evicts the session and normally re-authenticates exactly
     * once, after a pause. With [deferReauth] the rejection instead
     * throws [PortalTokenDiedException] with the re-authentication left
     * unspent, so the caller can yield to a sibling account first; a
     * later deferred call for the same provider then spends that
     * re-authentication as its fresh establishment (the evicted session
     * is never reused).
     */
    private suspend fun <T> session(provider: Provider, deferReauth: Boolean = false, block: suspend Session.() -> T): T = operations.withLock {
        val p = validatedPortal(provider)
        repeat(2) { attempt ->
            val cached = sessions[p]
            val s = cached ?: Session(p)
            try {
                // Cache the session as soon as it authenticates, so a later
                // failure inside the operation does not throw away a token
                // the portal still accepts.
                if (cached == null || !s.authenticated) { s.authenticate(); sessions.put(p, s) }
                return s.block()
            } catch (e: ExpiredPortal) {
                // The portal rejected this session's token (or the handshake
                // itself): forget the session so nothing stale is reused, then
                // re-authenticate exactly once, after a pause. The mutex is
                // held throughout, so no other operation can handshake during
                // the wait. An HttpFailure (including 429) is not caught here
                // and never triggers a re-authentication.
                sessions.remove(p)
                s.invalidate()
                if (deferReauth) throw PortalTokenDiedException()
                if (attempt == 1) throw PortalAuthFailedException()
                delayMs(REAUTH_DELAY_MS)
            }
        }
        error("Unreachable")
    }
    suspend fun channels(provider: Provider, deferReauth: Boolean = false): List<Channel> = session(provider, deferReauth) { channels() }
    suspend fun catalog(provider: Provider, deferReauth: Boolean = false): StalkerCatalog = session(provider, deferReauth) { catalog() }
    suspend fun guide(provider: Provider, channel: Channel, deferReauth: Boolean = false): List<GuideProgram> = session(provider, deferReauth) {
        val result = try { call("itv", "get_short_epg", mapOf("ch_id" to channel.id, "size" to "8")) }
        catch (e: HttpFailure) {
            if (e.status !in listOf(400, 404, 405, 501)) throw e
            // The fallback is period-wide (the portal's own client sends no
            // ch_id), so cache the raw response per provider and parse each
            // channel's rows locally from it instead of refetching per channel.
            val key = p.hashCode()
            val cached = epgInfoCache[key]
            if (cached != null && nowMs() - cached.first < EPG_FALLBACK_CACHE_MS) cached.second
            else call("itv", "get_epg_info", mapOf("period" to "2")).also { epgInfoCache[key] = nowMs() to it }
        }
        parseGuide(result, channel.id, p.timezone)
    }
    /** Auth-only connectivity check: one empty session operation, so session creation performs exactly handshake + get_profile. */
    suspend fun probe(provider: Provider) { session(provider) { } }
    /**
     * Diagnostic identity verification: a FRESH handshake + get_profile
     * with [provider]'s identity, exactly once. Unlike [probe] this
     * never reuses a cached session (a cached probe makes zero network
     * calls and proves nothing), and the fresh session is never put in
     * the cache, so the live session for the active account is neither
     * reused nor evicted. Single attempt: no re-authentication ladder —
     * a rejected token surfaces as [PortalAuthFailedException], a
     * rejected account/device as [PortalDeniedException]; outcomes are
     * for the caller to report, never acted on here. Signing in as
     * this device takes over its portal session (one device record,
     * one token), so callers must warn the user first.
     */
    suspend fun verifyIdentity(provider: Provider) = operations.withLock {
        val p = validatedPortal(provider)
        try { Session(p).authenticate() }
        catch (_: ExpiredPortal) { throw PortalAuthFailedException() }
    }
    suspend fun watch(provider: Provider, channel: Channel, deferReauth: Boolean = false): Watch = session(provider, deferReauth) {
        val response = call("itv", "create_link", mapOf("cmd" to channel.command, "series" to "0", "forced_storage" to "undefined", "disable_ad" to "0", "download" to "0") +
            provider.pin.takeIf { it.isNotBlank() }?.let { mapOf("pin" to it) }.orEmpty())
        val command = (response as? JSONObject)?.optString("cmd").orEmpty()
        val media = playableUrl(command) ?: throw UserMessage("The portal did not return a playable HTTP channel link.")
        Watch(Title(channel.id, channel.name, "channel"), Stream(channel.name, media),
            headers = mapOf("User-Agent" to agent, "Referer" to address.referer), live = true, provider = provider, channel = channel)
    }
    suspend fun vodCategories(provider: Provider, deferReauth: Boolean = false): List<VodCategory> = session(provider, deferReauth) { vodCategories() }
    suspend fun vodGenres(provider: Provider, category: VodCategory, deferReauth: Boolean = false): List<VodCategory> = session(provider, deferReauth) { vodGenres(category) }
    suspend fun vodList(provider: Provider, categoryId: String, genreId: String, page: Int, search: String = "", deferReauth: Boolean = false): VodPage = session(provider, deferReauth) {
        vodListPage(categoryId, genreId, page, search)
    }
    /** One page of one series drill-down level (seasons, episodes or files), through one session operation. */
    suspend fun vodSeriesDetailPage(provider: Provider, categoryId: String, genreId: String, movieId: String, seasonId: String = "0", episodeId: String = "0", page: Int, deferReauth: Boolean = false): VodDetailPage =
        session(provider, deferReauth) { vodDetailPage(categoryId, genreId, movieId, seasonId, episodeId, page) }
    /**
     * Every row of one series drill-down level (seasons, episodes or
     * files), following the level's paging to its end through a
     * [VodDetailAccumulator], so a portal that repeats pages or never
     * reports a total cannot keep the sweep going. Each page is its own
     * session operation, so the operations mutex is released between pages
     * and other portal work is never stuck behind a long level.
     */
    suspend fun vodSeriesDetail(provider: Provider, categoryId: String, genreId: String, movieId: String, seasonId: String = "0", episodeId: String = "0", deferReauth: Boolean = false): List<VodDetailRow> {
        val acc = VodDetailAccumulator()
        for (page in 1..MAX_DETAIL_PAGES) {
            if (!acc.add(vodSeriesDetailPage(provider, categoryId, genreId, movieId, seasonId, episodeId, page, deferReauth))) break
        }
        return acc.rows
    }
    suspend fun vodWatch(provider: Provider, movie: VodMovie, episode: Int = 0, deferReauth: Boolean = false): Watch = session(provider, deferReauth) {
        val response = call("vod", "create_link", mapOf("cmd" to movie.command, "series" to episode.toString(), "forced_storage" to "undefined", "disable_ad" to "0", "download" to "0") +
            provider.pin.takeIf { it.isNotBlank() }?.let { mapOf("pin" to it) }.orEmpty())
        val command = (response as? JSONObject)?.optString("cmd").orEmpty()
        val media = playableUrl(command) ?: throw UserMessage("The portal did not return a playable HTTP movie link.")
        // Portal movie ids are only unique within one portal; scope the
        // title id by provider so watch history/resume never collide across
        // providers whose portals reuse the same numeric ids. An episode
        // play gets its own id so each episode resumes independently.
        val titleId = if (episode > 0) "${provider.id}:${movie.id}:$episode" else "${provider.id}:${movie.id}"
        Watch(movie.asTitle().copy(id = titleId), Stream(movie.name, media),
            headers = mapOf("User-Agent" to agent, "Referer" to address.referer), live = false, provider = provider)
    }

    private inner class Session(val p: Provider) {
        var address = portalAddress(p.url)
        val agent = p.userAgent.ifBlank { "Mozilla/5.0 (QtEmbedded; U; Linux; C) AppleWebKit/533.3 (KHTML, like Gecko) MAG250 stbapp ver: 2 rev: 250 Safari/533.3" }
        private var endpoint = address.endpoints.first()
        private var token = ""
        private var notValid = "0"
        /** True once a handshake has produced a token this session can reuse. The token itself never leaves this class. */
        val authenticated: Boolean get() = token.isNotEmpty()
        /** Drops the token so the next use of this session must authenticate again. */
        fun invalidate() { token = "" }
        private val cookie = "mac=${enc(p.mac)}; stb_lang=en; timezone=${enc(p.timezone.ifBlank { TimeZone.getDefault().id })}"
        suspend fun call(type: String, action: String, args: Map<String, String> = emptyMap()): Any {
            val headers = mutableMapOf("User-Agent" to agent, "X-User-Agent" to "Model: ${p.stbType}; Link: WiFi", "Referer" to address.referer, "Cookie" to cookie)
            if (token.isNotEmpty()) headers["Authorization"] = "Bearer $token"
            val raw = try { http.text(query(endpoint, mapOf("type" to type, "action" to action, "JsHttpRequest" to "1-xml") + args), timeout = 15000, headers = headers) }
                catch (e: HttpFailure) { if (e.status in listOf(401, 403)) throw ExpiredPortal(); throw e }
            val body = normalizePortalBody(raw)
            // Classify bare-text answers before JSON parsing (the
            // handshake keeps its endpoint-discovery semantics instead).
            // A portal answers a data call whose token it no longer
            // accepts with HTTP 200 and the bare text "Authorization
            // failed." instead of JSON (the portal's own client,
            // xpcom.common.js, compares the raw response text and
            // re-authenticates). Classify it as expiry so the session is
            // dropped and re-authenticated once; without this the dead
            // token stays cached and every data call keeps failing.
            // "Access denied." is the client's cut-off case, a denial
            // re-authentication cannot fix, so it surfaces as a message
            // instead. The comparison is tolerant of the byte shape
            // (case, trailing period, JSON-string quoting, BOM
            // placement): the byte-exact match shipped 2026-11-28 let
            // near-variants fall through to the generic invalid-response
            // message with the dead token still cached, so
            // classifyBareBody matches the phrases anchored to the
            // whole body first and then as substrings (after its HTML
            // check) for the prefixed/suffixed shapes, and the generic
            // message now quotes the reply.
            if (action != "handshake") {
                when (classifyBareBody(body)) {
                    BareBody.AUTH_FAILED -> throw ExpiredPortal()
                    BareBody.ACCESS_DENIED -> throw PortalDeniedException()
                    BareBody.EMPTY -> throw ExpiredPortal()
                    BareBody.HTML -> throw UserMessage("The portal returned a web page instead of API data. Check the portal address.")
                    BareBody.OTHER -> Unit
                }
            }
            val json = try { JSONObject(body) } catch (_: JSONException) {
                if (action == "handshake") throw WrongEndpoint()
                throw UserMessage("The portal returned an invalid response. Check the portal address." + replySnippet(body))
            }
            if (!json.has("js")) {
                if (action == "handshake") throw WrongEndpoint()
                throw UserMessage("The portal returned an invalid response." + replySnippet(body))
            }
            val result = json.opt("js")
            if (result == null || result == JSONObject.NULL || result == false) throw ExpiredPortal()
            if (result is String) {
                // The envelope form of the same bare-text signals, with
                // the same tolerant comparison — anchored first, then
                // the substring form, as in classifyBareBody.
                val text = normalizePortalBody(result)
                if (isPortalPhrase(text, "authorization failed")) throw ExpiredPortal()
                if (isPortalPhrase(text, "access denied")) throw PortalDeniedException()
                if (text.contains("authorization failed", ignoreCase = true)) throw ExpiredPortal()
                if (text.contains("access denied", ignoreCase = true)) throw PortalDeniedException()
            }
            return result
        }
        suspend fun authenticate() {
            // Space handshakes out across operations: if the previous handshake
            // was less than the minimum interval ago, wait out the remainder.
            val last = lastHandshakeAtMs
            if (last != null) {
                val wait = MIN_HANDSHAKE_INTERVAL_MS - (nowMs() - last)
                if (wait > 0) delayMs(wait)
            }
            val handshake = discoverHandshake()
            token = handshake?.optString("token").orEmpty()
            if (token.isBlank() || token.any { it == '\r' || it == '\n' }) throw ExpiredPortal()
            notValid = handshake?.optString("not_valid", "0") ?: "0"
            var profile = profile(false)
            if (profile.optInt("status", 0) == 2) {
                if (p.username.isBlank()) throw UserMessage("This portal also requires a username and password. Add them in Advanced device settings.")
                val auth = call("stb", "do_auth", mapOf("login" to p.username, "password" to p.password) + identity().filterKeys { it in listOf("device_id", "device_id2") })
                if (auth == false || (auth is JSONObject && auth.optInt("auth", 1) == 0)) throw ExpiredPortal()
                profile = profile(true)
            }
            if (profile.optInt("status", 0) != 0 || profile.optInt("blocked", 0) != 0)
                throw PortalProfileRejectedException()
        }
        /**
         * Handshakes the entered address first. Only when it proves not to be a
         * Stalker API (wrong content, 404/405) are discovered addresses tried:
         * providers often hand out a bare domain that redirects to the real
         * portal root. The winning candidate becomes this session's address.
         */
        private suspend fun discoverHandshake(): JSONObject? {
            val candidates = mutableListOf(address)
            var index = 0
            while (index < candidates.size) {
                val candidate = candidates[index]
                val (answered, handshake) = tryHandshake(candidate)
                if (answered) { address = candidate; return handshake }
                index++
                if (index == candidates.size && candidates.size == 1) candidates += discoveryCandidates()
            }
            throw UserMessage("No Stalker API was found at this portal address.")
        }
        /** @return answered=true when an endpoint responded as a Stalker API, even if it rejected the account. */
        private suspend fun tryHandshake(candidate: PortalAddress): Pair<Boolean, JSONObject?> {
            for ((index, candidateEndpoint) in candidate.endpoints.withIndex()) {
                endpoint = candidateEndpoint
                lastHandshakeAtMs = nowMs()
                try { return true to (call("stb", "handshake", mapOf("token" to "", "prehash" to "false")) as? JSONObject) }
                catch (e: WrongEndpoint) { if (index == candidate.endpoints.lastIndex) return false to null }
                catch (e: HttpFailure) { if (e.status !in listOf(404, 405)) throw e; if (index == candidate.endpoints.lastIndex) return false to null }
            }
            return false to null
        }
        private suspend fun discoveryCandidates(): List<PortalAddress> {
            val resolved = try { http.finalUrl(p.url, headers = mapOf("User-Agent" to agent, "Cookie" to cookie, "Referer" to address.referer)) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { null }
            return discoveryAddresses(p.url, resolved).drop(1)
        }
        private fun identity() = wireIdentity(p)
        private suspend fun profile(second: Boolean): JSONObject {
            val args = mapOf("stb_type" to p.stbType, "hd" to "1", "num_banks" to "1", "image_version" to p.imageVersion.ifBlank { "216" }, "hw_version" to p.hwVersion.ifBlank { "1.7-BD-00" },
                "ver" to p.version.ifBlank { "ImageDescription: 0.2.16-250; PORTAL version: 4.9.9; API Version: JS API version: 328; STB API version: 134; Player Engine version: 0x566" },
                "auth_second_step" to if (second) "1" else "0", "not_valid_token" to notValid) + identity()
            return call("stb", "get_profile", args) as? JSONObject ?: throw ExpiredPortal()
        }
        suspend fun channels(): List<Channel> = catalog().channels
        suspend fun vodCategories(): List<VodCategory> =
            // dropPseudoAll: the portal's "All" row is a whole-catalog wildcard
            // that cannot be fetched; genres keep the raw parse (VodScreen adds
            // its own scoped "All genres" entry instead).
            parseVodCategories(call("vod", "get_categories"), dropPseudoAll = true)
        suspend fun vodGenres(category: VodCategory): List<VodCategory> =
            // The portal's own video-club client asks for genres by category
            // alias, not by id; the categories response carries the alias.
            // A portal whose categories omit the alias gets the id-keyed
            // call instead of an empty alias that can never resolve.
            if (category.alias.isNotBlank())
                parseVodCategories(call("vod", "get_genres_by_category_alias", mapOf("cat_alias" to category.alias)))
            else
                parseVodCategories(call("vod", "get_genres_by_category", mapOf("cat_id" to category.id)))
        suspend fun vodListPage(categoryId: String, genreId: String, page: Int, search: String = ""): VodPage =
            parseVodPage(call("vod", "get_ordered_list", vodBrowseParams(categoryId, genreId, page = page, search = search)), address.base)
        suspend fun vodDetailPage(categoryId: String, genreId: String, movieId: String, seasonId: String, episodeId: String, page: Int): VodDetailPage =
            parseVodDetail(call("vod", "get_ordered_list", vodBrowseParams(categoryId, genreId, movieId, seasonId, episodeId, page)))
        suspend fun catalog(): StalkerCatalog {
            val genres = try { rows(call("itv", "get_genres")).associate { it.optString("id") to it.optString("title", "Channels") } }
                catch (e: HttpFailure) { if (e.status !in listOf(404, 405, 501)) throw e; emptyMap() }
            var response: Any? = try { call("itv", "get_all_channels") }
                catch (e: HttpFailure) { if (e.status !in listOf(400, 404, 405, 501)) throw e; null }
            val entries = linkedMapOf<String, Channel>()
            fun append(data: Any): Int {
                val before = entries.size
                for (j in rows(data)) {
                    val id = j.optString("id"); val cmd = j.optString("cmd")
                    if (id.isBlank() || cmd.isBlank()) continue
                    val logo = j.optString("logo").takeIf { it.isNotBlank() }?.let { runCatching { URI(address.base).resolve(it).toString() }.getOrNull() }.orEmpty()
                    entries[id] = Channel(id, j.optString("name").ifBlank { "Channel $id" }, "", genres[j.optString("tv_genre_id")] ?: "Channels", logo.takeIf(::isHttp).orEmpty(), command = cmd, number = j.optString("number").take(12))
                    if (entries.size > 30000) throw UserMessage("This portal's channel list is too large. Ask your provider for a smaller channel package.")
                }
                return entries.size - before
            }
            if (response != null) append(response)
            val total = (response as? JSONObject)?.optInt("total_items", entries.size) ?: entries.size
            val pageSize = (response as? JSONObject)?.optInt("max_page_items", 0) ?: 0
            // Some portals count hidden/deleted channels in total_items even in
            // their complete get_all_channels response. A bulk response larger
            // than a normal page is already complete; do not fetch it again.
            if (response != null && (total <= rows(response).size || (pageSize > 0 && rows(response).size > pageSize))) return StalkerCatalog(genres, entries.values.toList())
            entries.clear()
            for (page in 1..3000) {
                response = call("itv", "get_ordered_list", mapOf("genre" to "*", "fav" to "0", "sortby" to "number", "p" to page.toString()))
                val added = append(response)
                val target = (response as? JSONObject)?.optInt("total_items", entries.size) ?: entries.size
                val count = rows(response).size
                val capacity = (response as? JSONObject)?.optInt("max_page_items", count) ?: count
                if (entries.size >= target || count == 0 || (capacity > 0 && count < capacity)) return StalkerCatalog(genres, entries.values.toList())
                if (added == 0) throw UserMessage("The portal stopped returning channel pages. Try refreshing the channels.")
            }
            throw UserMessage("The portal returned too many channel pages.")
        }
        private fun rows(value: Any): List<JSONObject> = stalkerRows(value)
        fun playableUrl(command: String): String? = playableUrl(command, address.base, p.url)
    }
}

/**
 * Extracts the playable URL from a create_link response command, or null
 * when the portal returned nothing usable. A loopback URL is only trusted
 * when it belongs to the portal's own origin.
 */
internal fun playableUrl(command: String, base: String, portalUrl: String): String? {
    val media = Regex("https?://[^\\s\"']+", RegexOption.IGNORE_CASE).find(command)?.value
        ?: command.trim().takeIf { it.startsWith('/') }?.let { runCatching { URI(base).resolve(it).toString() }.getOrNull() }
    if (media == null || !isHttp(media)) return null
    if (URI(media).host.lowercase(Locale.ROOT) in setOf("localhost", "127.0.0.1", "::1", "[::1]") && !sameOrigin(media, portalUrl)) return null
    return media
}

/** Rows of a Stalker list response: a bare array, a {data: [...]} envelope, or an id-keyed object. */
internal fun stalkerRows(value: Any): List<JSONObject> = when (value) {
    is JSONArray -> value.objects()
    is JSONObject -> if (value.has("data")) stalkerRows(value.opt("data") ?: JSONArray()) else value.keys().asSequence().mapNotNull { value.optJSONObject(it) }.toList()
    else -> emptyList()
}

/**
 * The portal's pseudo "All" VOD category: a wildcard row (id "*"/"0", or a
 * row titled just "All") that stands for the whole catalog. Selecting it
 * makes the portal try to serve every movie at once, which fails, so the
 * categories parse drops it. A real category whose title merely contains
 * "all" ("All Movies", "Smallville") is kept — the title must equal "all".
 */
internal fun isVodPseudoAllCategory(id: String, title: String): Boolean =
    id == "*" || id == "0" || title.trim().equals("all", ignoreCase = true)

/**
 * A tiny access-ordered map that evicts the eldest entry once it grows past
 * [capacity]. Not thread-safe; callers serialize access (StalkerClient only
 * touches its instance while holding the operations mutex).
 */
internal class LruMap<K, V>(private val capacity: Int, private val onEvict: (V) -> Unit = {}) {
    private val entries = java.util.LinkedHashMap<K, V>(16, 0.75f, true)
    operator fun get(key: K): V? = entries[key]
    fun put(key: K, value: V) {
        entries[key] = value
        while (entries.size > capacity) entries.remove(entries.keys.first())?.let(onEvict)
    }
    fun remove(key: K): V? = entries.remove(key)
    val size: Int get() = entries.size
}

/**
 * The vod get_ordered_list parameter map, shaped the way the portal's own
 * video-club client sends it: one call drives browsing at every level, the
 * drill-down ids are always present (zeroed at the top level), the default
 * sort is the client's first sort-menu entry ("added", newest first), and
 * "all genres" is the client's "*" wildcard, which the server treats as no
 * genre filter. fav/hd/not_ended are the client's defaults. A top-level
 * search is the same call plus the client's "search" entry (its
 * video_search sets load_params.search and reloads, scoped to the current
 * category); the key is sent only while a query is active, so plain browse
 * and drill-down requests keep the exact shape they have always had.
 */
internal fun vodBrowseParams(categoryId: String, genreId: String, movieId: String = "0", seasonId: String = "0", episodeId: String = "0", page: Int, search: String = ""): Map<String, String> = linkedMapOf(
    "movie_id" to movieId, "season_id" to seasonId, "episode_id" to episodeId,
    "category" to categoryId, "genre" to genreId, "sortby" to "added",
    "fav" to "0", "hd" to "0", "not_ended" to "0", "p" to page.toString()
).apply { if (search.isNotBlank()) put("search", search) }

/**
 * Page count of a vod list from its reported total and page size, or null
 * when either is unusable (unknown total, no page size): callers then fall
 * back to on-demand paging instead of prefetching.
 */
internal fun vodPageCount(totalItems: Int, pageSize: Int): Int? =
    if (totalItems < 0 || pageSize <= 0) null else (totalItems + pageSize - 1) / pageSize

/**
 * How selecting a vod list row proceeds, mirroring the portal client's own
 * branch conditions: a row whose has_files is explicitly off plays in
 * place — through the flat episode picker when it carries an episode
 * list — while a row with files (or no has_files reported) drills into
 * its seasons/episodes/files first.
 */
internal fun vodRowFlow(movie: VodMovie): VodRowFlow = when {
    movie.hasFiles == false && movie.series.isNotEmpty() -> VodRowFlow.EPISODE_PICKER
    movie.hasFiles == false -> VodRowFlow.PLAY
    else -> VodRowFlow.DRILL
}

/** A portal row flag that arrives as 1/"1"/true in the wild and 0/"0"/absent otherwise. */
private fun vodFlag(j: JSONObject, key: String): Boolean = when (val v = j.opt(key)) {
    is Number -> v.toInt() != 0
    is Boolean -> v
    is String -> v == "1" || v.equals("true", ignoreCase = true)
    else -> false
}

/** Positive ints from a portal JSON array field (episode numbers arrive as numbers or numeric strings). */
private fun vodIntList(j: JSONObject, key: String): List<Int> {
    val a = j.optJSONArray(key) ?: return emptyList()
    return (0 until a.length()).map { a.optInt(it) }.filter { it > 0 }
}

/** The episode number spelled out in an "Episode N" row name, or 0 when the name does not carry one. */
private fun vodEpisodeNumber(name: String): Int =
    Regex("(?i)episode\\s*(\\d+)").find(name)?.groupValues?.get(1)?.toIntOrNull() ?: 0

/** Portal VOD categories and genres share the {id, title} row shape; categories also carry the alias the genre call is keyed by. */
internal fun parseVodCategories(value: Any, dropPseudoAll: Boolean = false): List<VodCategory> = stalkerRows(value).mapNotNull { j ->
    val id = j.optString("id")
    if (id.isBlank()) null else {
        val title = j.optString("title").ifBlank { j.optString("name") }.ifBlank { "Category $id" }
        if (dropPseudoAll && isVodPseudoAllCategory(id, title)) null else VodCategory(id, title, j.optString("alias"))
    }
}.distinctBy { it.id }

/** Parses one get_ordered_list page of portal VOD movies; rows without an id or play command are unusable and dropped. */
internal fun parseVodPage(value: Any, base: String): VodPage {
    val movies = stalkerRows(value).mapNotNull { j ->
        val id = j.optString("id"); val cmd = j.optString("cmd")
        if (id.isBlank() || cmd.isBlank()) null else {
            val episodes = vodIntList(j, "series")
            VodMovie(
                id = id,
                name = j.optString("name").ifBlank { "Movie $id" },
                command = cmd,
                poster = j.optString("screenshot_uri").takeIf { it.isNotBlank() }
                    ?.let { runCatching { URI(base).resolve(it).toString() }.getOrNull() }?.takeIf(::isHttp).orEmpty(),
                year = j.optString("year"),
                rating = j.optString("rating").ifBlank { j.optString("rating_imdb") },
                description = j.optString("description"),
                duration = j.optString("time"),
                genres = j.optString("genres_str").ifBlank {
                    (j.optJSONArray("genres")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()).joinToString(", ")
                },
                series = episodes,
                isSeries = vodFlag(j, "is_series") || episodes.isNotEmpty(),
                hasFiles = if (j.has("has_files")) vodFlag(j, "has_files") else null,
            )
        }
    }
    val envelope = value as? JSONObject
    // total_items is -1 when the portal does not report a usable total
    // (absent, or 0 alongside actual rows): paging then relies on the
    // full-page rule instead of a bogus total.
    val reported = if (envelope?.has("total_items") == true) envelope.optInt("total_items") else -1
    val total = if (reported <= 0 && movies.isNotEmpty()) -1 else reported.coerceAtLeast(0)
    return VodPage(movies, total, envelope?.optInt("max_page_items", 0) ?: 0)
}

/**
 * Parses one get_ordered_list drill-down page (movie_id/season_id/episode_id
 * set). Rows are seasons, episodes or files, told apart by the portal's own
 * row flags; unlike list rows, season and episode rows carry no play
 * command and are kept. Rows with none of the three flags are not part of
 * the drill-down and are dropped.
 */
internal fun parseVodDetail(value: Any): VodDetailPage {
    val rows = stalkerRows(value).mapNotNull { j ->
        val id = j.optString("id")
        if (id.isBlank()) null else {
            val kind = when {
                vodFlag(j, "is_season") -> VodDetailKind.SEASON
                vodFlag(j, "is_episode") -> VodDetailKind.EPISODE
                // A file row without a play command is as unusable as a
                // list row without one; the server synthesizes one for
                // every real file, so a blank one is not a real file.
                vodFlag(j, "is_file") -> if (j.optString("cmd").isBlank()) return@mapNotNull null else VodDetailKind.FILE
                else -> return@mapNotNull null
            }
            val seriesNumber = when {
                j.optInt("series_number") > 0 -> j.optInt("series_number")
                kind == VodDetailKind.EPISODE -> vodEpisodeNumber(j.optString("name"))
                else -> 0
            }
            VodDetailRow(
                id = id,
                name = j.optString("name").ifBlank {
                    when (kind) {
                        VodDetailKind.SEASON -> j.optInt("season_number").takeIf { it > 0 }?.let { "Season $it" } ?: "Season"
                        VodDetailKind.EPISODE -> seriesNumber.takeIf { it > 0 }?.let { "Episode $it" } ?: "Episode"
                        VodDetailKind.FILE -> "File $id"
                    }
                },
                kind = kind,
                command = j.optString("cmd"),
                seriesNumber = seriesNumber,
            )
        }
    }
    val envelope = value as? JSONObject
    val reported = if (envelope?.has("total_items") == true) envelope.optInt("total_items") else -1
    val total = if (reported <= 0 && rows.isNotEmpty()) -1 else reported.coerceAtLeast(0)
    return VodDetailPage(rows, total, envelope?.optInt("max_page_items", 0) ?: 0)
}

/**
 * Accumulates one drill-down level's pages in portal order, dropping
 * rows a portal repeats, and decides when the level is complete.
 *
 * Rows are deduped by id with the first occurrence kept: some portals
 * effectively ignore the page parameter on drill-down calls and return
 * the same page again, which must neither duplicate rows nor keep the
 * sweep alive. [add] returns whether another page may exist; paging
 * stops on an empty page, on a page that adds no new row ids (the
 * repeated-page case), on the reported total being reached, or on a
 * short page when the portal reports a page size. A portal that
 * reports no total (`totalItems` -1) and no page size therefore still
 * terminates as soon as it repeats or empties a page.
 */
internal class VodDetailAccumulator {
    private val seen = HashSet<String>()
    val rows = mutableListOf<VodDetailRow>()

    /** Adds [page]'s new rows; returns true when another page may exist. */
    fun add(page: VodDetailPage): Boolean {
        if (page.rows.isEmpty()) return false
        val fresh = page.rows.filter { seen.add(it.id) }
        if (fresh.isEmpty()) return false
        rows += fresh
        if (page.totalItems >= 0 && rows.size >= page.totalItems) return false
        if (page.pageSize > 0 && page.rows.size < page.pageSize) return false
        return true
    }
}

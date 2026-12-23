package xyz.billybishop4.fleet.tv

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** On-demand requests go to installed addons; Stalker remains an independent Live TV source. */
class Repository(addons: List<Addon>, val http: Http = Http(), private val stalkerCatalogCache: StalkerCatalogFileCache? = null,
    private val stalkerProviders: () -> List<Provider> = { emptyList() }, private val accounts: StalkerAccounts? = null) {
    private val client = AddonClient(addons.toList(), http)
    private val cacheLock = Any()
    private var cacheEpoch = 0
    private val catalogCache = linkedMapOf<Triple<String, String, String?>, List<Title>>()
    private val homeCache = linkedMapOf<CatalogFilter, CatalogPage>()
    private val searchCache = linkedMapOf<String, CatalogPage>()
    private val metaCache = linkedMapOf<String, Title>()
    private val metaTokens = linkedMapOf<String, Long>()
    private var metaSequence = 0L
    private val guideCache = linkedMapOf<String, Pair<Long, List<GuideProgram>>>()
    private val vodCategoryCache = linkedMapOf<String, List<VodCategory>>()
    private val vodPageCache = linkedMapOf<String, VodPage>()
    private val vodDrillPageCache = linkedMapOf<String, VodDetailPage>()
    private val stalker = StalkerClient(http)

    fun refresh() {
        synchronized(cacheLock) { cacheEpoch++; catalogCache.clear(); homeCache.clear(); searchCache.clear(); metaCache.clear(); metaTokens.clear(); guideCache.clear(); vodCategoryCache.clear(); vodPageCache.clear(); vodDrillPageCache.clear() }
        client.refresh()
    }
    private fun <K, V> remember(cache: MutableMap<K, V>, key: K, value: V, capacity: Int, epoch: Int) = synchronized(cacheLock) {
        if (cacheEpoch == epoch) {
            if (cache.size >= capacity && key !in cache) cache.remove(cache.keys.first())
            cache[key] = value
        }
    }
    suspend fun catalog(type: String, id: String = "top", genre: String? = null): List<Title> {
        val key = Triple(type, id, genre)
        val (cached, epoch) = synchronized(cacheLock) { catalogCache[key] to cacheEpoch }
        if (cached != null) return cached
        val result = client.catalog(type, id, genre)
        remember(catalogCache, key, result, 12, epoch)
        return result
    }
    suspend fun search(q: String): List<Title> = client.search(q)
    suspend fun homeCatalogs(filter: CatalogFilter = CatalogFilter()): CatalogPage {
        val key = filter.copy(extras = filter.extras.toMap())
        val (cached, epoch) = synchronized(cacheLock) { homeCache[key] to cacheEpoch }
        if (cached != null) return cached
        val result = client.homeCatalogs(key)
        remember(homeCache, key, result, 8, epoch)
        return result
    }
    suspend fun searchCatalogs(query: String): CatalogPage {
        val key = query.trim()
        val (cached, epoch) = synchronized(cacheLock) { searchCache[key] to cacheEpoch }
        if (cached != null) return cached
        val result = client.searchCatalogs(key)
        remember(searchCache, key, result, 3, epoch)
        return result
    }
    suspend fun detail(title: Title, refresh: Boolean = false): Title {
        val (cached, epoch, token) = synchronized(cacheLock) {
            val value = if (refresh) null else metaCache[title.key]
            val version = if (value == null) (++metaSequence).also {
                metaTokens[title.key] = it
                if (metaTokens.size > 128) metaTokens.remove(metaTokens.keys.first())
            } else 0L
            Triple(value, cacheEpoch, version)
        }
        if (cached != null) return cached
        val result = client.detail(title)
        synchronized(cacheLock) {
            if (cacheEpoch == epoch && metaTokens[title.key] == token) {
                if (metaCache.size >= 32 && title.key !in metaCache) metaCache.remove(metaCache.keys.first())
                metaCache[title.key] = result
            }
        }
        return result
    }
    suspend fun streams(title: Title, episode: Episode?): List<Stream> = client.streams(title, episode)
    fun artwork(url: String): String = url.takeIf(::isHttp).orEmpty()

    /** The serving provider of the most recent failover switch, held until the UI consumes it via [consumeAccountSwitch]. */
    private val switchLock = Any()
    private var pendingSwitch: Provider? = null
    /** Returns and clears the recorded failover switch, or null when no switch is pending. */
    fun consumeAccountSwitch(): Provider? = synchronized(switchLock) { val p = pendingSwitch; pendingSwitch = null; p }
    /** The account that actually serves operations for [requested]: its host group's active account, or [requested] itself when grouping is off. */
    fun activeAccountFor(requested: Provider): Provider = accounts?.activeFor(stalkerProviders(), requested) ?: requested
    /**
     * Runs one Stalker operation against the host group's active account,
     * failing over to the remaining same-host siblings in selection order
     * when — and only when — an account fails with an auth-class signal
     * ([PortalDeniedException] or [PortalAuthFailedException]). A failed
     * candidate's failure timestamp is recorded (starting its cooldown)
     * before the next sibling is tried; the serving account becomes the
     * recorded active, and a serve by anyone but the first attempt is
     * recorded as a switch event for the UI. Usage is NOT credited here:
     * each fetch worker credits the serving account at the exact point
     * its portal answer succeeds, so cache hits never count. If every
     * candidate auth-fails, a denial (the more informative error)
     * outranks an authorization failure. Every other failure — rate
     * limits, network errors, invalid responses — propagates
     * immediately with no sibling attempted. With no account grouping
     * configured the operation runs against [requested] exactly as
     * before.
     *
     * Switch-first on token death: when a sibling exists, the first
     * attempt runs with the session's re-authentication deferred
     * ([PortalTokenDiedException] instead of the in-place heal), so a
     * token stolen by another client yields to a sibling rather than
     * stealing the token back from the user's other app. Only when
     * every sibling has failed too is the yielded account retried —
     * still deferred, but its session was evicted by the first attempt,
     * so that call's fresh authentication is the deferred re-auth being
     * spent as the last resort; a renewed token death there converts
     * to the [PortalAuthFailedException] the in-place heal would have
     * produced. A single-account host never defers: it heals in place
     * exactly as before.
     */
    private suspend fun <T> stalkerOp(requested: Provider, op: suspend (Provider, Boolean) -> T): T {
        val acc = accounts ?: return op(requested, false)
        if (requested.kind != "stalker") return op(requested, false)
        val all = stalkerProviders()
        val attempts = acc.failoverOrder(all, requested)
        val recordedActiveId = acc.recordedActiveId(all, requested)
        var denial: PortalDeniedException? = null
        var authFailure: PortalAuthFailedException? = null
        var incumbentYielded = false
        for ((index, candidate) in attempts.withIndex()) {
            // Only the serving account's first attempt defers, and only
            // when a sibling could take over; siblings run with their
            // normal in-session re-authentication.
            val deferReauth = index == 0 && attempts.size > 1
            try {
                val result = op(candidate, deferReauth)
                // A one-account host gains no active-provider entry from
                // ordinary operations; the record only matters when a
                // sibling could be picked instead.
                if (attempts.size > 1 && candidate.id != recordedActiveId) acc.markActive(candidate)
                if (candidate.id != attempts.first().id) synchronized(switchLock) { pendingSwitch = candidate }
                return result
            } catch (e: PortalTokenDiedException) {
                // Only the deferred first attempt can raise this: the
                // account's token died and its re-authentication is
                // still unspent.
                acc.noteAuthFailure(candidate)
                if (index == 0) incumbentYielded = true
            } catch (e: PortalDeniedException) { acc.noteAuthFailure(candidate); denial = e }
            catch (e: PortalAuthFailedException) { acc.noteAuthFailure(candidate); authFailure = e }
        }
        if (incumbentYielded) {
            val incumbent = attempts.first()
            try {
                val result = op(incumbent, true)
                if (attempts.size > 1 && incumbent.id != recordedActiveId) acc.markActive(incumbent)
                return result
            } catch (e: PortalTokenDiedException) { authFailure = PortalAuthFailedException() }
            catch (e: PortalDeniedException) { acc.noteAuthFailure(incumbent); denial = e }
            catch (e: PortalAuthFailedException) { acc.noteAuthFailure(incumbent); authFailure = e }
        }
        throw denial ?: authFailure ?: error("No account attempted")
    }
    /** Startup account-state resolution over the app's current profiles: each host group keeps its recorded active account (sticky across restarts), bootstrapping only groups with none recorded or whose recorded account is gone; a no-op without account grouping. */
    fun ensureStartupAccounts(providers: List<Provider>) { accounts?.ensureStartupActive(providers) }
    /** One-time upgrade seeding of active accounts from the legacy default-profile designation; returns false (and seeds nothing) without account grouping, so the caller leaves its one-shot marker unset. */
    fun seedActiveAccounts(providers: List<Provider>, legacyDefaultId: String?): Boolean {
        val acc = accounts ?: return false
        acc.seedActiveFromLegacyDefault(providers, legacyDefaultId)
        return true
    }
    /** An explicitly opened profile becomes its host group's active account; a no-op without account grouping. */
    fun noteProfileOpened(provider: Provider) { if (provider.kind == "stalker") accounts?.markActive(provider) }
    /**
     * Stalker channels, served from the persistent catalog cache while it is
     * fresh (see StalkerCatalogCodec.TTL_MS) unless [forceRefresh] is set.
     * A cache miss or a forced refresh fetches the catalog live and rewrites
     * the cache; cache read/write failures never fail the load itself.
     */
    suspend fun channels(provider: Provider, forceRefresh: Boolean = false): List<Channel> =
        stalkerOp(provider) { p, defer -> fetchChannels(p, forceRefresh, deferReauth = defer) }
    /**
     * The live-fetch path credits the serving account once the catalog
     * answer succeeds ([countServe]); the disk-cache return path counts
     * nothing — nothing was established. [liveWatch]'s refresh path
     * passes countServe = false: its catalog re-resolve is part of the
     * watch's own establishment, which the watch answer credits.
     */
    private suspend fun fetchChannels(provider: Provider, forceRefresh: Boolean = false, countServe: Boolean = true, deferReauth: Boolean = false): List<Channel> = withContext(Dispatchers.Default) {
        val cache = stalkerCatalogCache
        if (cache != null && !forceRefresh) runCatching { cache.read(provider) }.getOrNull()?.let { return@withContext it.channels }
        val catalog = stalker.catalog(provider, deferReauth)
        if (countServe) accounts?.noteServed(provider)
        if (cache != null) runCatching { cache.write(provider, catalog) }
        catalog.channels
    }
    /** Auth-only provider connectivity check (handshake + get_profile); no catalog is fetched. Deliberately not wrapped: the provider form's Test button must test exactly the account entered. */
    suspend fun probe(p: Provider) { withContext(Dispatchers.Default) { stalker.probe(p) } }
    /**
     * Post-import identity verification: a fresh handshake + get_profile
     * with exactly this profile's identity. Deliberately NOT wrapped in
     * [stalkerOp] and never touches account state — no usage counting,
     * no failure stamp or cooldown, no active-account change. It is a
     * diagnostic the user explicitly confirmed, not an operation.
     */
    suspend fun verifyIdentity(p: Provider) { withContext(Dispatchers.Default) { stalker.verifyIdentity(p) } }
    /**
     * Live playback link for [c]. With [refresh] (the playback-retry path)
     * the channel's current command is resolved through the private
     * channel fetch — the disk catalog cache — instead of a live catalog
     * fetch inside the portal session: the common retry costs exactly one
     * create_link, and a cache miss fetches the catalog once through the
     * shared cache path. The private fetch keeps one [liveWatch] call on
     * exactly one resolved account.
     */
    suspend fun liveWatch(p: Provider, c: Channel, refresh: Boolean = false): Watch =
        stalkerOp(p) { candidate, defer -> fetchLiveWatch(candidate, c, refresh, defer) }
    private suspend fun fetchLiveWatch(p: Provider, c: Channel, refresh: Boolean = false, deferReauth: Boolean = false): Watch = withContext(Dispatchers.Default) {
        if (!refresh) {
            val watch = stalker.watch(p, c, deferReauth)
            accounts?.noteServed(p)
            return@withContext watch
        }
        val resolved = fetchChannels(p, countServe = false, deferReauth = deferReauth).find { it.id == c.id }
            ?: fetchChannels(p, forceRefresh = true, countServe = false, deferReauth = deferReauth).find { it.id == c.id }
            ?: throw UserMessage("This channel is no longer in the portal. Refresh the channels.")
        val watch = stalker.watch(p, resolved, deferReauth)
        accounts?.noteServed(p)
        watch
    }
    /**
     * Portal VOD browsing, cached in memory for this session only; VOD pages
     * are never written to disk. Keys carry the provider's hash (like the
     * guide cache) so editing a provider's address or credentials can never
     * serve the old portal's pages under the same provider id.
     */
    suspend fun vodCategories(p: Provider): List<VodCategory> = stalkerOp(p) { candidate, defer -> fetchVodCategories(candidate, defer) }
    private suspend fun fetchVodCategories(p: Provider, deferReauth: Boolean = false): List<VodCategory> {
        val key = "${p.hashCode()}"
        val (cached, epoch) = synchronized(cacheLock) { vodCategoryCache[key] to cacheEpoch }
        if (cached != null) return cached
        val result = withContext(Dispatchers.Default) { stalker.vodCategories(p, deferReauth) }
        accounts?.noteServed(p)
        remember(vodCategoryCache, key, result, 8, epoch)
        return result
    }
    /**
     * One page of a category's VOD list, or of a search within the
     * category when [search] is non-blank (the portal client's search
     * is the same get_ordered_list plus its search entry). The query
     * only ever appears in this in-memory cache key — VOD pages are
     * session-memory-only and the key is never logged or persisted.
     */
    suspend fun vodMovies(p: Provider, categoryId: String, genreId: String, page: Int, search: String = ""): VodPage =
        stalkerOp(p) { candidate, defer -> fetchVodMovies(candidate, categoryId, genreId, page, search, defer) }
    private suspend fun fetchVodMovies(p: Provider, categoryId: String, genreId: String, page: Int, search: String = "", deferReauth: Boolean = false): VodPage {
        val key = "${p.hashCode()}/$categoryId/$genreId/$page" + if (search.isBlank()) "" else "/s:$search"
        val (cached, epoch) = synchronized(cacheLock) { vodPageCache[key] to cacheEpoch }
        if (cached != null) return cached
        val result = withContext(Dispatchers.Default) { stalker.vodList(p, categoryId, genreId, page, search, deferReauth) }
        accounts?.noteServed(p)
        remember(vodPageCache, key, result, 64, epoch)
        return result
    }
    /** One page of one series drill-down level, cached in memory for this session like VOD list pages, so backing out of a season and re-entering it does not refetch its pages. */
    suspend fun vodSeriesDetailPage(p: Provider, categoryId: String, genreId: String, movieId: String, seasonId: String = "0", episodeId: String = "0", page: Int): VodDetailPage =
        stalkerOp(p) { candidate, defer -> fetchVodSeriesDetailPage(candidate, categoryId, genreId, movieId, seasonId, episodeId, page, defer) }
    private suspend fun fetchVodSeriesDetailPage(p: Provider, categoryId: String, genreId: String, movieId: String, seasonId: String = "0", episodeId: String = "0", page: Int, deferReauth: Boolean = false): VodDetailPage {
        val key = "${p.hashCode()}/drill/$categoryId/$genreId/$movieId/$seasonId/$episodeId/$page"
        val (cached, epoch) = synchronized(cacheLock) { vodDrillPageCache[key] to cacheEpoch }
        if (cached != null) return cached
        val result = withContext(Dispatchers.Default) { stalker.vodSeriesDetailPage(p, categoryId, genreId, movieId, seasonId, episodeId, page, deferReauth) }
        accounts?.noteServed(p)
        remember(vodDrillPageCache, key, result, 64, epoch)
        return result
    }
    suspend fun vodWatch(p: Provider, movie: VodMovie, episode: Int = 0): Watch =
        stalkerOp(p) { candidate, defer -> fetchVodWatch(candidate, movie, episode, defer) }
    private suspend fun fetchVodWatch(p: Provider, movie: VodMovie, episode: Int = 0, deferReauth: Boolean = false): Watch {
        val watch = withContext(Dispatchers.Default) { stalker.vodWatch(p, movie, episode, deferReauth) }
        accounts?.noteServed(p)
        return watch
    }
    suspend fun guide(p: Provider, c: Channel): List<GuideProgram> = stalkerOp(p) { candidate, defer -> fetchGuide(candidate, c, defer) }
    private suspend fun fetchGuide(p: Provider, c: Channel, deferReauth: Boolean = false): List<GuideProgram> {
        val key = "${p.hashCode()}/${c.id}"
        val (cached, epoch) = synchronized(cacheLock) { guideCache[key] to cacheEpoch }
        cached?.takeIf { System.currentTimeMillis() - it.first < 300000 }?.let { return it.second }
        val result = withContext(Dispatchers.Default) { stalker.guide(p, c, deferReauth) }
        accounts?.noteServed(p)
        remember(guideCache, key, System.currentTimeMillis() to result, 24, epoch)
        return result
    }
}

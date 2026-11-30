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

    /**
     * Runs one Stalker operation against the host group's active account,
     * failing over to the remaining same-host siblings in LFU order when
     * — and only when — an account fails with an auth-class signal
     * ([PortalDeniedException] or [PortalAuthFailedException]). The first
     * success is credited to the serving account, which becomes the
     * recorded active; if every candidate auth-fails, a denial (the more
     * informative error) outranks an authorization failure. Every other
     * failure — rate limits, network errors, invalid responses —
     * propagates immediately with no sibling attempted. With no account
     * grouping configured the operation runs against [requested] exactly
     * as before.
     */
    private suspend fun <T> stalkerOp(requested: Provider, op: suspend (Provider) -> T): T {
        val acc = accounts ?: return op(requested)
        if (requested.kind != "stalker") return op(requested)
        val all = stalkerProviders()
        val attempts = acc.failoverOrder(all, requested)
        val recordedActiveId = acc.recordedActiveId(all, requested)
        var denial: PortalDeniedException? = null
        var authFailure: PortalAuthFailedException? = null
        for (candidate in attempts) {
            try {
                val result = op(candidate)
                acc.noteServed(candidate)
                // A one-account host gains no active-provider entry from
                // ordinary operations; the record only matters when a
                // sibling could be picked instead.
                if (attempts.size > 1 && candidate.id != recordedActiveId) acc.markActive(candidate)
                return result
            } catch (e: PortalDeniedException) { denial = e }
            catch (e: PortalAuthFailedException) { authFailure = e }
        }
        throw denial ?: authFailure ?: error("No account attempted")
    }
    /** Cold-start LFU rotation over the app's current profiles; a no-op without account grouping. */
    fun rotateAccountsForColdStart(providers: List<Provider>) { accounts?.rotateForColdStart(providers) }
    /** An explicitly opened profile becomes its host group's active account; a no-op without account grouping. */
    fun noteProfileOpened(provider: Provider) { if (provider.kind == "stalker") accounts?.markActive(provider) }
    /**
     * Stalker channels, served from the persistent catalog cache while it is
     * fresh (see StalkerCatalogCodec.TTL_MS) unless [forceRefresh] is set.
     * A cache miss or a forced refresh fetches the catalog live and rewrites
     * the cache; cache read/write failures never fail the load itself.
     */
    suspend fun channels(provider: Provider, forceRefresh: Boolean = false): List<Channel> =
        stalkerOp(provider) { fetchChannels(it, forceRefresh) }
    private suspend fun fetchChannels(provider: Provider, forceRefresh: Boolean = false): List<Channel> = withContext(Dispatchers.Default) {
        val cache = stalkerCatalogCache
        if (cache != null && !forceRefresh) runCatching { cache.read(provider) }.getOrNull()?.let { return@withContext it.channels }
        val catalog = stalker.catalog(provider)
        if (cache != null) runCatching { cache.write(provider, catalog) }
        catalog.channels
    }
    /** Auth-only provider connectivity check (handshake + get_profile); no catalog is fetched. Deliberately not wrapped: the provider form's Test button must test exactly the account entered. */
    suspend fun probe(p: Provider) { withContext(Dispatchers.Default) { stalker.probe(p) } }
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
        stalkerOp(p) { fetchLiveWatch(it, c, refresh) }
    private suspend fun fetchLiveWatch(p: Provider, c: Channel, refresh: Boolean = false): Watch = withContext(Dispatchers.Default) {
        if (!refresh) return@withContext stalker.watch(p, c)
        val resolved = fetchChannels(p).find { it.id == c.id }
            ?: fetchChannels(p, forceRefresh = true).find { it.id == c.id }
            ?: throw UserMessage("This channel is no longer in the portal. Refresh the channels.")
        stalker.watch(p, resolved)
    }
    /**
     * Portal VOD browsing, cached in memory for this session only; VOD pages
     * are never written to disk. Keys carry the provider's hash (like the
     * guide cache) so editing a provider's address or credentials can never
     * serve the old portal's pages under the same provider id.
     */
    suspend fun vodCategories(p: Provider): List<VodCategory> = stalkerOp(p) { fetchVodCategories(it) }
    private suspend fun fetchVodCategories(p: Provider): List<VodCategory> {
        val key = "${p.hashCode()}"
        val (cached, epoch) = synchronized(cacheLock) { vodCategoryCache[key] to cacheEpoch }
        if (cached != null) return cached
        val result = withContext(Dispatchers.Default) { stalker.vodCategories(p) }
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
        stalkerOp(p) { fetchVodMovies(it, categoryId, genreId, page, search) }
    private suspend fun fetchVodMovies(p: Provider, categoryId: String, genreId: String, page: Int, search: String = ""): VodPage {
        val key = "${p.hashCode()}/$categoryId/$genreId/$page" + if (search.isBlank()) "" else "/s:$search"
        val (cached, epoch) = synchronized(cacheLock) { vodPageCache[key] to cacheEpoch }
        if (cached != null) return cached
        val result = withContext(Dispatchers.Default) { stalker.vodList(p, categoryId, genreId, page, search) }
        remember(vodPageCache, key, result, 64, epoch)
        return result
    }
    /** One page of one series drill-down level, cached in memory for this session like VOD list pages, so backing out of a season and re-entering it does not refetch its pages. */
    suspend fun vodSeriesDetailPage(p: Provider, categoryId: String, genreId: String, movieId: String, seasonId: String = "0", episodeId: String = "0", page: Int): VodDetailPage =
        stalkerOp(p) { fetchVodSeriesDetailPage(it, categoryId, genreId, movieId, seasonId, episodeId, page) }
    private suspend fun fetchVodSeriesDetailPage(p: Provider, categoryId: String, genreId: String, movieId: String, seasonId: String = "0", episodeId: String = "0", page: Int): VodDetailPage {
        val key = "${p.hashCode()}/drill/$categoryId/$genreId/$movieId/$seasonId/$episodeId/$page"
        val (cached, epoch) = synchronized(cacheLock) { vodDrillPageCache[key] to cacheEpoch }
        if (cached != null) return cached
        val result = withContext(Dispatchers.Default) { stalker.vodSeriesDetailPage(p, categoryId, genreId, movieId, seasonId, episodeId, page) }
        remember(vodDrillPageCache, key, result, 64, epoch)
        return result
    }
    suspend fun vodWatch(p: Provider, movie: VodMovie, episode: Int = 0): Watch =
        stalkerOp(p) { candidate -> withContext(Dispatchers.Default) { stalker.vodWatch(candidate, movie, episode) } }
    suspend fun guide(p: Provider, c: Channel): List<GuideProgram> = stalkerOp(p) { fetchGuide(it, c) }
    private suspend fun fetchGuide(p: Provider, c: Channel): List<GuideProgram> {
        val key = "${p.hashCode()}/${c.id}"
        val (cached, epoch) = synchronized(cacheLock) { guideCache[key] to cacheEpoch }
        cached?.takeIf { System.currentTimeMillis() - it.first < 300000 }?.let { return it.second }
        val result = withContext(Dispatchers.Default) { stalker.guide(p, c) }
        remember(guideCache, key, System.currentTimeMillis() to result, 24, epoch)
        return result
    }
}

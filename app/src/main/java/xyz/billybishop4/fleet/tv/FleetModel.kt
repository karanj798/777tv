package xyz.billybishop4.fleet.tv

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import java.net.SocketTimeoutException
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class Section(val label: String) { LIVE("Live TV"), VOD("VOD"), SEARCH("On-Demand") }
/** The shell's section list: VOD exists only while its feature flag is on — never rendered, never queried while off. */
internal fun visibleSections(vodEnabled: Boolean): List<Section> =
    if (vodEnabled) listOf(Section.LIVE, Section.VOD, Section.SEARCH) else listOf(Section.LIVE, Section.SEARCH)
/** True for the two routes that render the VOD section: the video club itself and its no-profile browse root. */
internal fun isVodRoute(route: Route): Boolean = route is Route.Vod || route == Route.Browse(Section.VOD)
/** The model guard: while the flag is off, a VOD route is blocked at every entry point (open, back, preference toggle). */
internal fun vodRouteBlocked(route: Route, vodEnabled: Boolean): Boolean = !vodEnabled && isVodRoute(route)
/** Startup resolution: a stored "VOD" start falls back to Live TV while the flag is off (stored value untouched). */
internal fun startSectionFor(startSection: String, vodEnabled: Boolean): Section = when (startSection) {
    "Live TV" -> Section.LIVE
    "VOD" -> if (vodEnabled) Section.VOD else Section.LIVE
    else -> Section.SEARCH
}
internal fun streamLinksFresh(loadedAtMs:Long?,nowMs:Long,ttlMs:Long=300_000L)=loadedAtMs!=null && loadedAtMs>=0 && nowMs>=loadedAtMs && nowMs-loadedAtMs<=ttlMs
/** A navigation position: the route on screen plus the shell's ambient section at the time. */
internal data class Location(val route:Route,val section:Section)
/**
 * Flag-off history scrub: a VOD route location becomes the Live TV root;
 * a non-VOD route keeps its screen and only a VOD ambient section corrects
 * to Live TV; anything else is unchanged.
 */
internal fun scrubVodLocation(location: Location): Location = when {
    isVodRoute(location.route) -> Location(Route.Browse(Section.LIVE), Section.LIVE)
    location.section == Section.VOD -> location.copy(section = Section.LIVE)
    else -> location
}
/**
 * Flag-off current-position decision: standing ON a VOD route lands on
 * Live TV; standing on any other screen (Settings, a provider form, …)
 * stays on that screen — only a VOD ambient section corrects to Live TV.
 */
internal fun vodOffCurrent(route: Route, section: Section): Pair<Route, Section> = when {
    isVodRoute(route) -> Route.Browse(Section.LIVE) to Section.LIVE
    section == Section.VOD -> route to Section.LIVE
    else -> route to section
}
sealed interface Route {
    data class Browse(val section: Section) : Route
    data class Detail(val title: Title, val episode:Episode?=null) : Route
    data class Sources(val title: Title, val episode: Episode? = null) : Route
    data object AddProvider : Route
    data object StbEmuImport : Route
    data class EditProvider(val provider: Provider) : Route
    data object Settings : Route
    data object Addons : Route
    data class Channels(val provider: Provider) : Route
    data class Vod(val provider: Provider) : Route
    data class Player(val watch: Watch) : Route
}

class FleetModel(application: Application) : AndroidViewModel(application) {
    val changes = androidx.lifecycle.MutableLiveData<Unit>()
    private fun <T> state(initial: T) = kotlin.properties.Delegates.observable(initial) { _, old, value ->
        if (if (old is Collection<*> && value is Collection<*>) old !== value else old != value) changes.postValue(Unit)
    }
    val store = Store(application)
    var preferences by state(store.preferences()); private set
    private val addonLoad=store.addons()
    var addons by state(addonLoad.getOrDefault(emptyList())); private set
    var addonStorageError by state(addonLoad.isFailure); private set
    var addonStatus by state<String?>(null); private set
    private var addonDraftValue by state("")
    val addonDraft:String get()=addonDraftValue
    private var fixtureAddons:List<Addon>?=null
    /** The one account-grouping instance: shared by every Repository construction and by the provider save path (a MAC-changing edit resets the account record), so all accounting writes serialize on the same lock. Declared before [repository], whose factory reads it. */
    private val stalkerAccounts = StalkerAccounts(store)
    var repository by state(makeRepository()); private set
    /** The one Repository factory: every construction gets the live profile list and — only while the account-failover preference is on — the account-grouping store, so flag-off is the pre-feature code path by construction. */
    private fun makeRepository(): Repository = Repository(addons, stalkerCatalogCache = store.stalkerCatalogCache(),
        stalkerProviders = { providers }, accounts = if (preferences.accountFailover) stalkerAccounts else null)
    /** One-shot notice naming the account an automatic switch landed on; MainActivity shows it as a Toast and clears it. */
    var accountNotice by state<String?>(null); private set
    fun noteAccountSwitch(p: Provider) { accountNotice = "Switched to account '${p.name}'" }
    fun clearAccountNotice() { accountNotice = null }
    private val initialSection = startSectionFor(preferences.startSection, preferences.vodEnabled)
    val sections: List<Section> get() = visibleSections(preferences.vodEnabled)
    var route by state<Route>(Route.Browse(initialSection)); private set
    var section by state(initialSection); private set
    var busy by state(false); private set
    var error by state<String?>(null); private set
    var shelves by state<List<Shelf>>(emptyList()); private set
    var results by state<List<Title>>(emptyList()); private set
    var catalogDefinitions by state<List<CatalogDefinition>>(emptyList()); private set
    var catalogFilter by state(CatalogFilter()); private set
    var searchShelves by state<List<Shelf>>(emptyList()); private set
    var detail by state<Title?>(null); private set
    var selectedEpisode by state<Episode?>(null); private set
    var streams by state<List<Stream>>(emptyList()); private set
    var streamsBusy by state(false); private set
    var streamsError by state<String?>(null); private set
    var channels by state<List<Channel>>(emptyList()); private set
    private val providerLoad = store.providers()
    var providerStorageError by state(providerLoad.isFailure); private set
    var providers by state(providerLoad.getOrDefault(emptyList())); private set
    var connectionStatus by state<String?>(null); private set
    var providerDraft by state<Provider?>(null); private set
    private var providerDraftIsNew = true
    var favorites by state(migratedFavorites()); private set
    var vodFavorites by state(migratedVodFavorites()); private set
    var hiddenCategories by state(migratedHiddenCategories()); private set
    /** Group-scoped VOD hidden categories (hostname group key → normalized titles); see [legacyHiddenVodCategories] for the pre-migration store. Kept unfiltered in memory: later visibility writes persist this map wholesale, and a group whose last profile was deleted must keep its hides for a re-add. */
    var hiddenVodCategories by state(store.hiddenVodGroupCategories()); private set
    /** The legacy per-profile, id-valued VOD hidden map, kept only until each profile's first VOD load translates it into the group store ([migrateLegacyVodHidden]). */
    var legacyHiddenVodCategories by state(store.hiddenVodCategories()); private set
    var channelGroup by state("All channels")
    var channelQuery by state("")
    var onlyFavoriteChannels by state(false)
    private var browsingProvider = ""
    private var channelProvider: Provider? = null
    private var forceChannelRefresh = false
    var saved by state(store.saved()); private set
    var progress by state(store.progress()); private set
    var searchText by state(""); private set
    private val history = mutableListOf<Location>()
    private data class SearchData(val page:CatalogPage,val titles:List<Title>)
    private var lastSearch:Pair<String,SearchData>?=null
    private var homeWarning:String?=null
    private var job: Job? = null
    private var generation = 0
    private var streamJob: Job? = null
    private var streamGeneration = 0
    private var detailStreamKey:String?=null
    private data class SeriesPage(var detail:Title?=null,var episode:Episode?=null,var explicit:Boolean=false,var streams:List<Stream>?=null,var streamsAt:Long?=null,
        var metadataAt:Long?=null,var refreshMetadata:Boolean=false)
    private val seriesPages=linkedMapOf<String,SeriesPage>()

    /**
     * The persisted id of the profile the user is currently on — the
     * last explicitly opened provider, or the account a load last
     * reconciled to as serving. App-managed state (there is no
     * user-designated default profile anymore): it survives restarts,
     * so the app resumes on the profile it was last using.
     */
    private var currentProfileId: String = store.currentProfileId()
        set(value) { if (field != value) { field = value; store.currentProfileId(value) } }
    /** The profile the user is currently on, or null when no stalker profile has been opened yet (or the recorded one was deleted). */
    val currentProfile: Provider? get() = providers.firstOrNull { it.kind == "stalker" && it.id == currentProfileId }
    /** The profile a shell section opens: the current profile, else the first stalker profile overall (bootstrap). */
    private fun entryProfile(): Provider? = resolveEntryProfile(providers, currentProfile?.id)

    // One-time, idempotent migrations from per-profile storage to
    // hostname-group storage (see DomainMigration). Each reads the
    // store once, converts, and writes back only when something moved.
    private fun migratedFavorites(): Set<String> {
        val stored = store.favorites()
        val migrated = DomainMigration.favoriteKeys(stored, providers)
        if (migrated != stored) store.favorites(migrated)
        return migrated
    }
    private fun migratedVodFavorites(): List<VodFavorite> {
        val stored = store.vodFavorites()
        val migrated = DomainMigration.vodFavorites(stored, providers)
        if (migrated != stored) store.vodFavorites(migrated)
        return migrated
    }
    private fun migratedHiddenCategories(): Map<String, Set<String>> {
        val stored = store.hiddenCategories()
        val migrated = DomainMigration.hiddenLiveCategories(stored, providers)
        if (migrated != stored) store.hiddenCategories(migrated)
        // Returned unfiltered on purpose: this map is persisted
        // wholesale by later visibility writes, and a group whose
        // last profile was deleted keeps its hides for a re-add.
        return migrated
    }

    init {
        // Re-key any legacy "scheme://host:port" active-account entries
        // to hostname groups before startup selection reads the map.
        val storedActive = store.activeByHost()
        val migratedActive = DomainMigration.activeByHost(storedActive, providers)
        if (migratedActive != storedActive) store.setActiveByHost(migratedActive)
        // One-time upgrade seed: on the first launch of the build that
        // replaced the default-profile designation with managed state,
        // groups with no recorded active account are seeded from the
        // legacy default rule, so this launch starts where the previous
        // build would have. The marker is set only when the seed
        // actually ran (with the failover flag off there is no grouping
        // state to seed; it happens at the first flag-on start instead).
        if (!store.activeStateSeeded() && repository.seedActiveAccounts(providers, store.legacyDefaultProfileId())) store.markActiveStateSeeded()
        // Startup keeps each group's recorded active account (sticky
        // across restarts) and bootstraps only the groups that have
        // none — it never re-picks an account.
        repository.ensureStartupAccounts(providers)
        when (initialSection) {
            Section.LIVE -> enterLive()
            Section.VOD -> enterVod()
            Section.SEARCH -> Unit
        }
        load()
    }
    private fun enterLive() {
        val profile = entryProfile()
        if (profile == null) route = Route.Browse(Section.LIVE)
        else { currentProfileId = profile.id; route = Route.Channels(profile) }
    }
    /** The VOD section is the current profile's video club — the profile the user is on, not a designated default; entering via VOD makes the resolved profile current. With no profile it lands on the same profiles screen Live TV uses. */
    private fun enterVod() {
        if (!preferences.vodEnabled) return
        val profile = entryProfile()
        if (profile == null) route = Route.Browse(Section.VOD)
        else { currentProfileId = profile.id; route = Route.Vod(profile) }
    }
    fun top(section: Section) {
        if (section == Section.VOD && !preferences.vodEnabled) return
        val root=history.isEmpty() && when(section) {
            Section.SEARCH -> route==Route.Browse(Section.SEARCH)
            Section.LIVE -> route is Route.Channels || (route==Route.Browse(Section.LIVE) && entryProfile()==null)
            Section.VOD -> route is Route.Vod || (route==Route.Browse(Section.VOD) && entryProfile()==null)
        }
        if(this.section==section && root)return
        this.section = section; history.clear(); route = Route.Browse(section)
        if (section == Section.LIVE) enterLive()
        if (section == Section.VOD) enterVod()
        load()
    }
    fun showProfiles() { section = Section.LIVE; history.clear(); route = Route.Browse(Section.LIVE); load() }
    fun manageProfiles() { open(Route.Browse(Section.LIVE));section=Section.LIVE }
    fun open(next: Route) {
        val target=if(next is Route.Sources && next.title.type=="series")Route.Detail(next.title,next.episode) else next
        if (vodRouteBlocked(target, preferences.vodEnabled)) return
        // Explicitly opening a profile makes it the active account for
        // its host and the app's current profile.
        when (target) {
            is Route.Channels -> { repository.noteProfileOpened(target.provider); currentProfileId = target.provider.id }
            is Route.Vod -> { repository.noteProfileOpened(target.provider); currentProfileId = target.provider.id }
            else -> Unit
        }
        if(target is Route.Detail && target.title.type=="series" && (route as? Route.Detail)?.title?.key==target.title.key) {
            target.episode?.let(::selectEpisode)
            return
        }
        if (target == route) return
        if(target is Route.Detail && target.title.type=="series")beginSeriesPage(target)
        if(history.size>=32)history.removeAt(0)
        history += Location(route,section)
        route = target
        if(target is Route.Channels)section=Section.LIVE
        if(target is Route.Vod)section=Section.VOD
        load()
    }
    fun back(): Boolean {
        while(history.isNotEmpty()) {
            val previous=history.removeAt(history.lastIndex)
            if(previous.route==route && previous.section==section)continue
            if(vodRouteBlocked(previous.route, preferences.vodEnabled))continue
            route=previous.route;section=previous.section;load();return true
        }
        if (route == Route.Browse(Section.SEARCH) && searchText.isNotEmpty()) { search(""); return true }
        return false
    }
    fun retry() {
        (route as? Route.Detail)?.takeIf { it.title.type=="series" }?.let { page ->
            seriesPages[page.title.key]?.apply { refreshMetadata=true }
        }
        // On the Channels route, retry is the "Refresh channels" action: it is
        // the cache-reload path and must bypass the persistent catalog cache.
        if (route is Route.Channels) { channelProvider = null; forceChannelRefresh = true }
        if (route == Route.Browse(Section.SEARCH)) {
            lastSearch=null;repository.refresh()
            if(searchText.trim().length < 2) { shelves = emptyList();homeWarning=null }
        }
        load()
    }
    fun failure(message: String?) { error = message }
    private fun loadMessage(e:Exception):String = when(e) {
        is UserMessage -> e.message.orEmpty()
        is SocketTimeoutException -> "The server took too long. Try again."
        is HttpFailure -> if(e.status==401 || e.status==403) "The server refused this request. Check its address and access settings." else "The service is unavailable. Try again."
        else -> "Couldn't load this page. Check your connection and add-on settings."
    }
    private fun request(block: suspend () -> Unit) {
        job?.cancel(); val g = ++generation; busy = true; error = null
        job = viewModelScope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (g == generation) error = loadMessage(e)
            } finally { if (g == generation) busy = false }
        }
    }
    private fun load() {
        // A failover inside a previous screen's own loads surfaces here,
        // at the next model load, instead of being lost.
        repository.consumeAccountSwitch()?.let { noteAccountSwitch(it) }
        cancelStreams()
        if((route as? Route.Detail)?.title?.type!="series")selectedEpisode=null
        progress = store.progress()
        connectionStatus = null
        when (val page = route) {
            is Route.Browse -> when (page.section) {
                Section.SEARCH -> search(searchText)
                Section.LIVE -> cancelLoad()
                Section.VOD -> cancelLoad()
            }
            is Route.Detail -> {
                if(page.title.type=="series")loadSeriesDetail(page)
                else { detail = page.title; request { detail = repository.detail(page.title) };loadMovieStreams(page.title) }
            }
            is Route.Sources -> loadSourceStreams(page.title,page.episode)
            is Route.Channels -> {
                // Reconcile the route to the account that actually serves
                // this host before the screen is built, so headers and
                // per-profile UI state name and key to the serving account.
                // The serving account is also the app's current profile:
                // a failover moves "current" to the account now serving.
                val serving = repository.activeAccountFor(page.provider)
                currentProfileId = serving.id
                if (serving.id != page.provider.id) { route = Route.Channels(serving); noteAccountSwitch(serving); load(); return }
                if (browsingProvider != page.provider.id) { browsingProvider = page.provider.id; channelGroup = "All channels"; channelQuery = ""; onlyFavoriteChannels = false }
                if (channelProvider == page.provider && channels.isNotEmpty()) { forceChannelRefresh = false; cancelLoad() }
                else { val force = forceChannelRefresh; forceChannelRefresh = false
                    channels = emptyList(); request { channels = repository.channels(page.provider, force); channelProvider = page.provider } }
            }
            is Route.Vod -> {
                val serving = repository.activeAccountFor(page.provider)
                currentProfileId = serving.id
                if (serving.id != page.provider.id) { route = Route.Vod(serving); noteAccountSwitch(serving) }
                cancelLoad()
            }
            Route.AddProvider -> {
                cancelLoad()
                if (providerDraft == null || !providerDraftIsNew) { providerDraft = Provider(UUID.randomUUID().toString(), "", ""); providerDraftIsNew = true }
            }
            is Route.EditProvider -> {
                cancelLoad()
                if (providerDraft?.id != page.provider.id || providerDraftIsNew) { providerDraft = page.provider.copy(kind = "stalker"); providerDraftIsNew = false }
            }
            else -> cancelLoad()
        }
    }
    private fun cancelStreams() {
        streamJob?.cancel();streamJob=null;streamGeneration++
        detailStreamKey=null
        streams=emptyList();streamsBusy=false;streamsError=null
    }
    private fun loadMovieStreams(title:Title) {
        loadDetailStreams(title,null,null)
    }
    private fun loadDetailStreams(title:Title,episode:Episode?,page:SeriesPage?) {
        streamJob?.cancel();val g=++streamGeneration
        detailStreamKey=title.key+"/"+episode?.id.orEmpty()
        val client=repository
        page?.apply { streams=null;streamsAt=null }
        streams=emptyList();streamsBusy=true;streamsError=null
        streamJob=viewModelScope.launch {
            try {
                val found=client.streams(title,episode)
                if(g==streamGeneration && (route as? Route.Detail)?.title?.key==title.key && (episode==null || selectedEpisode?.id==episode.id)) {
                    streams=found;page?.apply { streams=found;streamsAt=android.os.SystemClock.elapsedRealtime() }
                }
            } catch(e:CancellationException){throw e}
            catch(e:Exception){if(g==streamGeneration)streamsError=loadMessage(e)}
            finally{if(g==streamGeneration)streamsBusy=false}
        }
    }
    private fun loadSourceStreams(title:Title,episode:Episode?) {
        val g=++streamGeneration
        val client=repository
        streams=emptyList();streamsBusy=true;streamsError=null
        request {
            try { val found=client.streams(title,episode);if(g==streamGeneration)streams=found }
            catch(e:CancellationException){throw e}
            catch(e:Exception){if(g==streamGeneration)streamsError=loadMessage(e);throw e}
            finally{if(g==streamGeneration)streamsBusy=false}
        }
    }
    fun retryStreams() {
        when(val page=route) {
            is Route.Detail -> if(page.title.type!="series")loadMovieStreams(page.title)
                else selectedEpisode?.let { loadDetailStreams(detail?:page.title,it,seriesPages[page.title.key]) }
            is Route.Sources -> loadSourceStreams(page.title,page.episode)
            else -> Unit
        }
    }
    private fun initialEpisode(title:Title?):Episode? {
        val episodes=title?.episodes.orEmpty()
        return (if(preferences.resume)store.progress().asSequence().filter { it.title.key==title?.key && it.episode!=null && it.positionMs>0 && !it.finished }
            .sortedByDescending { it.updated }.mapNotNull { progress -> episodes.firstOrNull { it.id==progress.episode?.id } }.firstOrNull() else null)
            ?:episodes.firstOrNull { it.season>0 } ?:episodes.firstOrNull()
    }
    private fun beginSeriesPage(route:Route.Detail) {
        val previous=seriesPages.remove(route.title.key)
        val metadata=previous?.detail?:route.title.takeIf { it.episodes.isNotEmpty() }
        val episode=route.episode?:initialEpisode(metadata)
        val cached=previous?.streams?.takeIf { previous.episode?.id==episode?.id && streamLinksFresh(previous.streamsAt,android.os.SystemClock.elapsedRealtime()) }
        seriesPages[route.title.key]=SeriesPage(metadata,episode,route.episode!=null,
            cached,previous?.streamsAt?.takeIf { cached!=null },previous?.metadataAt?:android.os.SystemClock.elapsedRealtime().takeIf { metadata!=null },previous?.refreshMetadata?:false)
        while(seriesPages.size>8)seriesPages.remove(seriesPages.keys.first())
    }
    private fun loadSeriesDetail(route:Route.Detail) {
        if(route.title.key !in seriesPages)beginSeriesPage(route)
        val page=seriesPages.getValue(route.title.key)
        detail=page.detail?:detail?.takeIf { it.key==route.title.key }?:route.title;selectedEpisode=page.episode
        val refresh=page.refreshMetadata || page.detail!=null && !streamLinksFresh(page.metadataAt,android.os.SystemClock.elapsedRealtime(),900_000L)
        if(page.detail!=null && !refresh) { cancelLoad();applySeriesMetadata(route.title,page,page.detail!!);return }
        page.episode?.let { restoreSeriesStreams(route.title,page) }
        request {
            val loaded=repository.detail(route.title,refresh=refresh)
            if((this@FleetModel.route as? Route.Detail)?.title?.key==route.title.key && seriesPages[route.title.key]===page) {
                page.detail=loaded;page.metadataAt=android.os.SystemClock.elapsedRealtime();page.refreshMetadata=false
                detail=loaded;applySeriesMetadata(route.title,page,loaded)
            }
        }
    }
    private fun applySeriesMetadata(title:Title,page:SeriesPage,metadata:Title) {
        val resolved=metadata.episodes.firstOrNull { it.id==page.episode?.id }
            ?:page.episode?.takeIf { page.explicit && metadata.episodes.isEmpty() }
            ?:initialEpisode(metadata)
        if(resolved?.id!=page.episode?.id) { page.streams=null;page.streamsAt=null }
        page.episode=resolved;selectedEpisode=resolved
        if(resolved==null)cancelStreams() else restoreSeriesStreams(title,page)
    }
    private fun restoreSeriesStreams(title:Title,page:SeriesPage) {
        val episode=page.episode?:return
        val key=title.key+"/"+episode.id
        val cached=page.streams?.takeIf { streamLinksFresh(page.streamsAt,android.os.SystemClock.elapsedRealtime()) }
        if(cached!=null) {
            if(detailStreamKey!=key || streams!==cached) { cancelStreams();detailStreamKey=key;streams=cached }
        } else if(detailStreamKey!=key || streamJob?.isActive!=true)loadDetailStreams(page.detail?:title,episode,page)
    }
    fun selectEpisode(episode:Episode) {
        val route=route as? Route.Detail?:return
        if(route.title.type!="series")return
        val page=seriesPages[route.title.key]?:return
        val valid=(page.detail?:detail?.takeIf { it.key==route.title.key })?.episodes?.firstOrNull { it.id==episode.id }?:return
        if(page.episode?.id==valid.id)return
        page.episode=valid;page.explicit=true;page.streams=null;page.streamsAt=null;selectedEpisode=valid
        loadDetailStreams(page.detail?:route.title,valid,page)
    }
    fun selectSeason(season:Int) {
        val route=route as? Route.Detail?:return
        val first=(seriesPages[route.title.key]?.detail?:detail?.takeIf { it.key==route.title.key })?.episodes?.firstOrNull { it.season==season }?:return
        if(selectedEpisode?.season!=season)selectEpisode(first)
    }
    private fun invalidateSeriesPages() { seriesPages.values.forEach { it.detail=null;it.metadataAt=null;it.refreshMetadata=false;it.streams=null;it.streamsAt=null } }
    private fun cancelLoad() { job?.cancel(); generation++; busy = false; error = null }
    private fun searchHome() {
        if (shelves.isNotEmpty()) { cancelLoad();error=homeWarning;return }
        request {
            val loaded=repository.homeCatalogs(catalogFilter)
            catalogDefinitions=loaded.catalogs;shelves=loaded.shelves
            homeWarning=if(loaded.partial)"Some catalogs couldn't load. Try again to refresh." else null
            error=homeWarning
        }
    }
    fun selectCatalog(filter:CatalogFilter) {
        val next=filter.copy(extras=filter.extras.toMap())
        if(next==catalogFilter)return
        catalogFilter=next;shelves=emptyList();homeWarning=null
        if(route==Route.Browse(Section.SEARCH) && searchText.trim().length<2)searchHome()
    }
    fun search(text: String) {
        searchText = text
        if (text.trim().length < 2) { results = emptyList();searchShelves=emptyList();searchHome(); return }
        lastSearch?.takeIf { it.first==text.trim() }?.let { cached ->
            cancelLoad();catalogDefinitions=cached.second.page.catalogs;searchShelves=cached.second.page.shelves;results=cached.second.titles
            error=if(cached.second.page.partial)"Some search catalogs couldn't load. Try again." else null
            return
        }
        results = emptyList();searchShelves=emptyList()
        request {
            delay(350);val found=repository.searchCatalogs(text.trim())
            val titles=found.shelves.flatMap { it.titles }.distinctBy { it.key }
            lastSearch=text.trim() to SearchData(found,titles);catalogDefinitions=found.catalogs;searchShelves=found.shelves;results=titles
            if(found.partial)error="Some search catalogs couldn't load. Try again."
        }
    }
    fun toggle(title: Title) {
        saved = if (saved.any { it.key == title.key }) saved.filter { it.key != title.key } else (listOf(title.copy(episodes=emptyList())) + saved).take(500)
        store.saveTitles(saved)
    }
    fun resume(title: Title, episode: Episode?): Long = if (!preferences.resume) 0L else store.progress().find { it.title.key == title.key && it.episode?.id == episode?.id && !it.finished }?.positionMs ?: 0L
    fun saveProgress(watch: Watch, positionMs: Long, durationMs: Long) {
        if (watch.recordsProgress() && positionMs > 0) {
            store.progress(Progress(watch.title, watch.episode, positionMs, durationMs.coerceAtLeast(0), System.currentTimeMillis()))
            progress = store.progress()
        }
    }
    @androidx.annotation.VisibleForTesting
    internal fun server(value:String):Boolean = try {
        val base=baseUrl(value)
        require(java.net.URI(base).host in setOf("10.0.2.2","127.0.0.1","localhost"))
        cancelLoad()
        fixtureAddons=defaultAddons().map { addon ->
            val kind=if(addon.id=="com.linvo.cinemeta")"cinemeta" else "streams"
            val document=org.json.JSONObject(addon.manifest).apply { remove("idPrefixes");put("name",if(kind=="cinemeta")"Fixture Cinemeta" else "Fixture Streams") }
            addon.copy(manifestUrl="$base/addons/$kind/manifest.json",
                manifest=document.toString())
        }
        store.addons(fixtureAddons!!);addons=fixtureAddons!!;addonStorageError=false;reloadAddons();true
    } catch (_:Exception) { error="Enter a local fixture address.";false }
    fun addonEdited() { addonStatus=null;error=null }
    fun setAddonDraft(value:String) { addonDraftValue=value;addonEdited() }
    private fun reloadAddons() {
        invalidateSeriesPages()
        repository=makeRepository();shelves=emptyList();results=emptyList();searchShelves=emptyList();catalogDefinitions=emptyList();catalogFilter=CatalogFilter();lastSearch=null;homeWarning=null;error=null
        if(route==Route.Browse(Section.SEARCH) || route is Route.Detail || route is Route.Sources)load()
    }
    private fun saveAddons(value:List<Addon>):Boolean = try {
        if(addonStorageError)throw UserMessage("Saved add-ons couldn't be read. Reset add-ons to restore defaults.")
        store.addons(value);addons=value;reloadAddons();true
    } catch(e:Exception) { error=(e as? UserMessage)?.message?:"Couldn't save add-ons. Try again.";false }
    fun installAddon(value:String) {
        if(addonStorageError) { error="Saved add-ons couldn't be read. Reset add-ons to restore defaults.";return }
        val normalized=try { addonManifestUrl(value) } catch(_:Exception) { error="Enter an HTTP, HTTPS or Stremio manifest URL.";return }
        if(addons.size>=32 && addons.none{it.manifestUrl==normalized}) { error="Remove an add-on before installing more.";return }
        val submittedDraft=addonDraftValue
        request {
            val installed=fetchAddon(normalized,repository.http)
            val previous=addons.firstOrNull{it.manifestUrl==installed.manifestUrl}
            val next=if(previous==null)addons+installed else addons.map{if(it.manifestUrl==installed.manifestUrl)installed.copy(enabled=it.enabled) else it}
            if(saveAddons(next)) { if(addonDraftValue==submittedDraft)addonDraftValue="";addonStatus="Add-on installed." }
        }
    }
    fun setAddonEnabled(url:String,enabled:Boolean) {
        if(addons.none{it.manifestUrl==url})return
        if(saveAddons(addons.map{if(it.manifestUrl==url)it.copy(enabled=enabled) else it}))addonStatus=if(enabled)"Add-on enabled." else "Add-on disabled."
    }
    fun removeAddon(url:String) {
        if(addons.none{it.manifestUrl==url})return
        if(saveAddons(addons.filterNot{it.manifestUrl==url}))addonStatus="Add-on removed."
    }
    fun refreshAddon(url:String) {
        val existing=addons.firstOrNull{it.manifestUrl==url}?:return
        request {
            val refreshed=fetchAddon(url,repository.http).copy(enabled=existing.enabled)
            if(saveAddons(addons.map{if(it.manifestUrl==url)refreshed else it}))addonStatus="Add-on refreshed."
        }
    }
    fun resetAddons() {
        cancelLoad()
        try {
            store.resetAddons();addonStorageError=false;addons=fixtureAddons?:defaultAddons();store.addons(addons)
            addonDraftValue="";reloadAddons();addonStatus="Default add-ons restored."
        } catch(_:Exception) { addonStorageError=true;error="Couldn't reset add-ons. Try again." }
    }
    fun validateProvider(value: Provider): Provider = validatedPortal(value)
    fun saveProvider(value: Provider) {
        if (providerStorageError) { error = "Saved providers could not be decrypted. Reset provider storage in Settings before adding a provider."; return }
        try {
            val provider = validateProvider(value)
            duplicateAccount(providers, provider)?.let { existing ->
                throw UserMessage("This account already exists — \"${existing.name}\" uses the same server and MAC address.")
            }
            val openFirstProfile=route==Route.AddProvider && providers.isEmpty()
            val previous = providers.firstOrNull { it.id == provider.id }
            val updated = if (previous != null) providers.map { if (it.id == provider.id) provider else it } else providers + provider
            store.providers(updated); providers = updated
            // An edit that changes the MAC makes this a different account:
            // drop the old account's usage count and failure stamp (spec §10).
            if (previous != null) stalkerAccounts.resetIfMacChanged(previous, provider)
            for(i in history.indices)history[i]=history[i].copy(route=when(val old=history[i].route) {
                is Route.Channels -> if(old.provider.id==provider.id)Route.Channels(provider) else old
                is Route.Vod -> if(old.provider.id==provider.id)Route.Vod(provider) else old
                is Route.EditProvider -> if(old.provider.id==provider.id)Route.EditProvider(provider) else old
                else -> old
            })
            providerDraft = null; back()
            if(openFirstProfile)open(Route.Channels(provider))
        }
        catch (e: IllegalArgumentException) { error = e.message }
        catch (e: UserMessage) { error = e.message }
        catch (_: Exception) { error = "Couldn't save this provider on this device. Try again." }
    }
    fun testProvider(value: Provider) {
        val valid = try { validateProvider(value) } catch (e: Exception) { error = e.message ?: "Check the provider settings."; return }
        request { repository.probe(valid); connectionStatus = "Connected" }
    }
    fun providerEdited() { if (connectionStatus != null || busy) cancelLoad(); connectionStatus = null;error=null;importStatus=null }
    fun editProviderDraft(value: Provider) {
        val previous = providerDraft
        if (value == previous) return
        if (previous?.copy(name = "") != value.copy(name = "")) providerEdited()
        providerDraft = value
    }
    fun discardProviderDraft() { providerDraft = null; back() }
    fun updatePreferences(value: Preferences) {
        val failoverWas = preferences.accountFailover
        preferences = Preferences.decode(value.json()); store.preferences(preferences)
        // Flipping the failover flag rebuilds the Repository so the new
        // construction (accounts present or null) takes effect at once;
        // turning it on mid-session does not re-run startup selection
        // (process start only).
        if (preferences.accountFailover != failoverWas) repository = makeRepository()
        if (!preferences.vodEnabled) {
            val scrubbed = history.map(::scrubVodLocation)
            history.clear(); history.addAll(scrubbed)
            val (newRoute, newSection) = vodOffCurrent(route, section)
            val routeChanged = newRoute != route
            route = newRoute; section = newSection
            if (routeChanged) { enterLive(); load() }
        }
    }
    fun toggleFavorite(provider: Provider, channel: Channel) {
        val key = favoriteKey(providerGroupKey(provider), channel)
        favorites = if (key in favorites) favorites - key else favorites + key
        store.favorites(favorites)
    }
    /** Local VOD favorite toggle: applies the pure toggle at the profile's group scope and persists synchronously, like [toggleFavorite]. */
    fun toggleVodFavorite(provider: Provider, movie: VodMovie) {
        vodFavorites = toggleVodFavorite(vodFavorites, providerGroupKey(provider), movie)
        store.vodFavorites(vodFavorites)
    }
    /** Live category visibility is chosen per hostname group and stored by normalized title, so every account of the group shares it. */
    fun setCategoryVisible(provider: Provider, category: String, visible: Boolean) {
        val key = providerGroupKey(provider)
        val hidden = hiddenCategories[key].orEmpty()
        val title = normalizeCategoryTitle(category)
        val updated = if (visible) hidden - title else hidden + title
        if (updated == hidden) return
        hiddenCategories = if (updated.isEmpty()) hiddenCategories - key else hiddenCategories + (key to updated)
        store.hiddenCategories(hiddenCategories)
        if (!visible && (route as? Route.Channels)?.provider?.let { providerGroupKey(it) } == key && normalizeCategoryTitle(channelGroup) == title) channelGroup = "All channels"
    }
    fun showAllCategories(provider: Provider) {
        val key = providerGroupKey(provider)
        if (key !in hiddenCategories) return
        hiddenCategories = hiddenCategories - key
        store.hiddenCategories(hiddenCategories)
    }
    /** VOD category visibility: same group scope and normalized-title keying as Live. [categoryTitle] is the category's display title. */
    fun setVodCategoryVisible(provider: Provider, categoryTitle: String, visible: Boolean) {
        val key = providerGroupKey(provider)
        val hidden = hiddenVodCategories[key].orEmpty()
        val title = normalizeCategoryTitle(categoryTitle)
        saveHiddenVodCategories(key, if (visible) hidden - title else hidden + title)
    }
    fun showAllVodCategories(provider: Provider) = saveHiddenVodCategories(providerGroupKey(provider), emptySet())

    private fun saveHiddenVodCategories(key: String, hidden: Set<String>) {
        val updated = if (hidden.isEmpty()) hiddenVodCategories - key
        else hiddenVodCategories + (key to hidden)
        if (updated == hiddenVodCategories) return
        hiddenVodCategories = updated
        store.hiddenVodGroupCategories(updated)
    }

    /**
     * The lazy half of the VOD category migration: [provider]'s legacy
     * hidden set holds portal category ids, which only a loaded
     * category list can resolve. Called from VodScreen when the
     * provider's categories arrive: the ids are translated to
     * normalized titles, unioned into the group store, and the legacy
     * entry is dropped. A provider whose VOD is never opened keeps its
     * legacy entry untouched — inert, but never lost.
     */
    fun migrateLegacyVodHidden(provider: Provider, categories: List<VodCategory>) {
        // An empty catalog translates nothing; leave the legacy entry
        // untouched so a later, non-empty load can still resolve it.
        if (categories.isEmpty()) return
        val legacy = legacyHiddenVodCategories[provider.id].orEmpty()
        if (legacy.isEmpty()) return
        val titles = DomainMigration.legacyVodHiddenTitles(legacy, categories)
        if (titles.isNotEmpty()) {
            val key = providerGroupKey(provider)
            saveHiddenVodCategories(key, hiddenVodCategories[key].orEmpty() + titles)
        }
        legacyHiddenVodCategories = legacyHiddenVodCategories - provider.id
        store.hiddenVodCategories(legacyHiddenVodCategories)
    }

    /** The bulk-import report for the provider form: how many accounts were added, then one problem per rejected line. Null until an import runs. */
    var importStatus by state<String?>(null); private set

    /**
     * Imports a pasted collection of accounts (see [parseAccountImport])
     * in one action. Every parsed line is validated exactly like a
     * hand-typed profile and checked against the duplicate guard —
     * against the saved profiles and against earlier lines of the same
     * paste. Valid lines import together (one providers write);
     * invalid or duplicate lines are reported by line number and block
     * nothing. No network calls are made: nothing here touches the
     * repository or test-connection.
     */
    fun importAccounts(text: String) {
        if (providerStorageError) {
            importStatus = "Saved providers could not be decrypted. Reset provider storage in Settings before adding a provider."
            return
        }
        val parsed = parseAccountImport(text)
        val problems = parsed.problems.toMutableList()
        val takenNames = providers.mapTo(mutableSetOf()) { it.name }
        val added = mutableListOf<Provider>()
        var universe = providers
        for (draft in parsed.drafts) {
            when (val outcome = importLine(draft, universe, takenNames, UUID.randomUUID().toString())) {
                is ImportLineOutcome.Accepted -> { added += outcome.provider; universe = universe + outcome.provider }
                is ImportLineOutcome.Rejected -> problems += outcome.problem
            }
        }
        if (added.isEmpty() && problems.isEmpty()) {
            importStatus = "Nothing to import — paste one account per line: a portal address and a MAC address."
            return
        }
        if (added.isNotEmpty()) {
            try {
                val updated = providers + added
                store.providers(updated); providers = updated
            } catch (_: Exception) {
                importStatus = "Couldn't save the imported accounts on this device. Try again."
                return
            }
        }
        importStatus = buildString {
            append(if (added.size == 1) "Imported 1 account." else "Imported ${added.size} accounts.")
            problems.forEach { append('\n').append(it) }
        }
    }
    /** The StbEmu import preview awaiting the user's Import tap, and the plain-language status/report beside it. */
    var stbEmuPreview by state<StbEmuImportPreview?>(null); private set
    var stbEmuStatus by state<String?>(null); private set
    /** The post-import consistency report (read-back + wire-identity verdicts, opt-in Verify per profile); built by [importStbEmu], cleared by the next preview. */
    var stbEmuReport by state<StbEmuImportReport?>(null); private set
    private var stbEmuVerifyJob: Job? = null
    /** The parsed backup behind the preview, kept in memory only so Import can re-classify against the then-current profiles; cleared with the preview. */
    private var stbEmuParse: StbEmuImportParse? = null

    /**
     * Previews an acquired StbEmu backup (either variant's bytes, or
     * pasted JSON text) against the saved profiles: parse, validate,
     * classify new/update/skip. Nothing is written and no network is
     * touched; [importStbEmu] applies the preview the user confirmed.
     * The raw backup is not kept — only the classified preview rows.
     */
    fun previewStbEmuBackup(bytes: ByteArray) = previewStbEmu(parseStbEmuBackupBytes(bytes))
    fun previewStbEmuBackupText(text: String) = previewStbEmu(parseStbEmuBackup(text))
    private fun previewStbEmu(parse: StbEmuImportParse) {
        if (providerStorageError) {
            stbEmuPreview = null
            stbEmuStatus = "Saved providers could not be decrypted. Reset provider storage in Settings before adding a provider."
            stbEmuVerifyJob?.cancel(); stbEmuVerifyJob = null
            stbEmuReport = null
            return
        }
        val preview = previewStbEmuImport(parse, providers) { UUID.randomUUID().toString() }
        stbEmuParse = parse
        stbEmuPreview = preview
        stbEmuStatus = preview.fatal
        // A new preview supersedes the previous import's report.
        stbEmuVerifyJob?.cancel(); stbEmuVerifyJob = null
        stbEmuReport = null
    }

    /** A plain-language acquisition failure (no backup found, picker cancelled): shown beside the import section, preview untouched. */
    fun stbEmuAcquisitionFailed(message: String) { stbEmuStatus = message }

    /** Drops any unapplied preview (leaving the import section); an applied import's report stays until the next preview. */
    fun clearStbEmuPreview() { stbEmuPreview = null; stbEmuParse = null }

    /**
     * Applies the previewed StbEmu import in one providers write:
     * matched profiles update identity in place (same id — current
     * profile, group active account, favorites, categories and usage
     * are preserved), new profiles join their hostname group. The
     * current profile and group active accounts never change, except
     * the first-profile bootstrap when the app had no profiles at
     * all. No network calls. The consistency report is built here:
     * each applied profile is re-read from storage and checked
     * against the backup (read-back + wire identity); the functional
     * sign-in check is the user's opt-in Verify tap.
     */
    fun importStbEmu() {
        if (stbEmuPreview == null) return
        // Re-classify against the current profiles: if they changed
        // since the preview (a bulk import in the same form, a
        // delete), the applied outcome is the fresh classification,
        // never a stale snapshot that could duplicate an account.
        val preview = stbEmuParse?.let { previewStbEmuImport(it, providers) { UUID.randomUUID().toString() } }
            ?: stbEmuPreview ?: return
        if (providerStorageError) {
            stbEmuStatus = "Saved providers could not be decrypted. Reset provider storage in Settings before adding a provider."
            return
        }
        val hadProfiles = providers.isNotEmpty()
        val updated = applyStbEmuImport(providers, preview)
        val added = preview.rows.filterIsInstance<StbEmuImportRow.New>()
            .filter { row -> updated.any { it.id == row.provider.id } }
        val changed = preview.rows.filterIsInstance<StbEmuImportRow.Update>()
            .filter { row -> updated.any { it.id == row.updated.id } }
        val skipped = preview.rows.count { it is StbEmuImportRow.Skip }
        try {
            store.providers(updated); providers = updated
        } catch (_: Exception) {
            stbEmuStatus = "Couldn't save the imported profiles on this device. Try again."
            return
        }
        // Refresh any open route naming an updated profile, like a
        // hand edit does, so screens key to the mirrored identity.
        val byId = updated.associateBy { it.id }
        for (i in history.indices) history[i] = history[i].copy(route = when (val old = history[i].route) {
            is Route.Channels -> byId[old.provider.id]?.let { Route.Channels(it) } ?: old
            is Route.Vod -> byId[old.provider.id]?.let { Route.Vod(it) } ?: old
            is Route.EditProvider -> byId[old.provider.id]?.let { Route.EditProvider(it) } ?: old
            else -> old
        })
        if (!hadProfiles) added.firstOrNull()?.let { currentProfileId = it.provider.id }
        stbEmuPreview = null; stbEmuParse = null
        stbEmuReport = buildStbEmuReport(preview,
            (added.map { it.provider.id } + changed.map { it.updated.id }).toSet())
        stbEmuStatus = buildString {
            append("Imported from StbEmu: ")
            append(if (added.size == 1) "1 new profile" else "${added.size} new profiles")
            append(", ")
            append(if (changed.size == 1) "1 updated" else "${changed.size} updated")
            if (skipped > 0) append(if (skipped == 1) ", 1 skipped" else ", $skipped skipped")
            append('.')
            (added.map { it.provider.name } + changed.map { it.updated.name })
                .takeIf { it.isNotEmpty() }
                ?.let { append('\n').append(it.joinToString(", ")) }
        }
    }
    /**
     * The consistency report for an applied import: every applied
     * profile is re-read from storage (a fresh decrypt round-trip,
     * not the in-memory list) and checked against its backup draft.
     * Null when nothing was applied. A failed re-read is reported as
     * unchecked, never upgraded to verified.
     */
    private fun buildStbEmuReport(preview: StbEmuImportPreview, appliedIds: Set<String>): StbEmuImportReport? {
        val rows = preview.rows.filter { row ->
            when (row) {
                is StbEmuImportRow.New -> row.provider.id in appliedIds
                is StbEmuImportRow.Update -> row.updated.id in appliedIds
                is StbEmuImportRow.Skip -> false
            }
        }
        if (rows.isEmpty()) return null
        val readBack = store.providers().getOrNull()
        val entries = rows.map { row ->
            val (expected, draft) = when (row) {
                is StbEmuImportRow.New -> row.provider to row.draft
                is StbEmuImportRow.Update -> row.updated to row.draft
                is StbEmuImportRow.Skip -> error("Skip rows are filtered out above")
            }
            val stored = readBack?.firstOrNull { it.id == expected.id }
            val verdict = when {
                readBack == null -> "Couldn't re-read saved profiles to check them."
                stored == null -> "Couldn't find this profile after saving."
                else -> stbEmuConsistencyVerdict(checkStbEmuConsistency(stored, expected, draft))
            }
            StbEmuReportEntry(expected.id, expected.name, verdict)
        }
        return StbEmuImportReport(UUID.randomUUID().toString(), entries)
    }

    /**
     * The opt-in functional check for one report entry: a fresh
     * sign-in with the imported identity (the screen warns first —
     * it takes over the device session). One verify at a time; the
     * outcome is reported in the entry and acted on nowhere: no
     * failover accounting, no active/current changes.
     */
    fun verifyImportedProfile(profileId: String) {
        val report = stbEmuReport ?: return
        if (report.entries.any { it.verify is StbEmuVerifyState.Running }) return
        if (report.entries.none { it.profileId == profileId }) return
        val provider = providers.firstOrNull { it.id == profileId }
        if (provider == null) {
            updateStbEmuVerify(report.id, profileId,
                StbEmuVerifyState.Done("This profile no longer exists."))
            return
        }
        updateStbEmuVerify(report.id, profileId, StbEmuVerifyState.Running)
        stbEmuVerifyJob = viewModelScope.launch {
            val outcome = try { repository.verifyIdentity(provider); null }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { e }
            updateStbEmuVerify(report.id, profileId,
                StbEmuVerifyState.Done(stbEmuVerifyOutcomeText(outcome)))
        }
    }

    /** Writes a verify state into the report it belongs to; a superseded report drops late results. */
    private fun updateStbEmuVerify(reportId: String, profileId: String, verify: StbEmuVerifyState) {
        val report = stbEmuReport ?: return
        if (report.id != reportId) return
        stbEmuReport = report.copy(entries = report.entries.map {
            if (it.profileId == profileId) it.copy(verify = verify) else it
        })
    }
    fun clearHistory() { store.clearHistory(); progress = emptyList() }
    fun resetProviders() {
        try {
            currentProfileId = ""; store.resetProviders(); providers = emptyList(); providerStorageError = false; favorites = emptySet(); store.favorites(emptySet()); hiddenCategories = emptyMap(); providerDraft = null
            hiddenVodCategories = emptyMap(); legacyHiddenVodCategories = emptyMap(); vodFavorites = emptyList(); store.vodFavorites(emptyList())
            channelProvider = null; channels = emptyList()
            for(i in history.indices)if(history[i].route is Route.Channels || history[i].route is Route.Vod || history[i].route is Route.EditProvider || (history[i].route as? Route.Player)?.watch?.live==true)
                history[i]=Location(Route.Browse(Section.LIVE),Section.LIVE)
            if(route is Route.Channels || route is Route.Vod || route is Route.EditProvider || (route as? Route.Player)?.watch?.live==true) {
                route=Route.Browse(Section.LIVE);section=Section.LIVE;cancelLoad()
            }
        } catch (_: Exception) { error = "Couldn't reset provider storage. Try again after unlocking the device." }
    }
    fun refreshContent() { repository.refresh();invalidateSeriesPages(); shelves = emptyList(); results = emptyList();searchShelves=emptyList();catalogDefinitions=emptyList();lastSearch=null;homeWarning=null; if (route == Route.Settings) { connectionStatus = "Content cache cleared." } else load() }
    fun trimMemory() {
        repository.refresh()
        val active=(route as? Route.Detail)?.title?.key?:(route as? Route.Player)?.watch?.title?.key
        seriesPages.keys.filter { it!=active }.forEach(seriesPages::remove)
        if(route!=Route.Browse(Section.SEARCH)) { shelves=emptyList();results=emptyList();searchShelves=emptyList();catalogDefinitions=emptyList();lastSearch=null;homeWarning=null }
        if(route !is Route.Channels && (route as? Route.Player)?.watch?.live!=true) { channels=emptyList();channelProvider=null }
    }
    fun removeProvider(id: String) {
        try {
            providers.firstOrNull { it.id == id }?.let { store.deleteStalkerCatalog(it) }
            store.providers(providers.filter { it.id != id }); providers = providers.filter { it.id != id }
            // Scrub the removed profile from both account-grouping maps.
            val activeMap = store.activeByHost()
            if (activeMap.values.contains(id)) store.setActiveByHost(activeMap.filterValues { it != id })
            val usageMap = store.usage()
            if (id in usageMap) store.setUsage(usageMap - id)
            // Deleting the current profile clears the recorded current
            // id: nothing dangles — section entry bootstraps to the
            // earliest remaining profile on next use.
            if (currentProfileId == id) currentProfileId = ""
            // Group data — favorites and category visibility — belongs to
            // the hostname group, not to this profile: it is NOT scrubbed
            // here. It survives for the group's remaining accounts, and
            // even past the last one's deletion, so re-adding an account
            // on the same hostname restores it (see the plan).
            if(providerDraft?.id==id)providerDraft=null
            if (channelProvider?.id == id) { channelProvider = null; channels = emptyList(); browsingProvider = "" }
            for(i in history.indices) {
                val old=history[i].route
                if((old is Route.Channels && old.provider.id==id) || (old is Route.Vod && old.provider.id==id) || (old is Route.EditProvider && old.provider.id==id) || (old is Route.Player && old.watch.provider?.id==id))
                    history[i]=Location(Route.Browse(Section.LIVE),Section.LIVE)
            }
            if ((route as? Route.Channels)?.provider?.id == id || (route as? Route.Vod)?.provider?.id == id || (route as? Route.EditProvider)?.provider?.id==id || (route as? Route.Player)?.watch?.provider?.id == id) {
                route=Route.Browse(Section.LIVE);section=Section.LIVE;load()
            }
        }
        catch (_: Exception) { error = "Couldn't remove the provider. Try again." }
    }
}

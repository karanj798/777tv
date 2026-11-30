package xyz.billybishop4.fleet.tv

import java.util.Locale

/**
 * The portable key for a portal category title, shared by Live and
 * VOD category visibility at group scope: trimmed, internal
 * whitespace collapsed, lowercased. Sibling accounts on one portal
 * serve the same genre table, but titles are compared through this
 * normalization so case/whitespace drift between accounts cannot
 * split one category into two. Two categories whose titles normalize
 * equal are, for visibility, one category.
 */
fun normalizeCategoryTitle(title: String): String =
    title.trim().replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)

/**
 * One-time, idempotent migrations from per-profile storage to
 * hostname-group storage (domain-grouped accounts feature). Every
 * function is pure and keyed on formats that cannot collide: profile
 * ids are UUIDs, group keys are hostnames, and legacy active-account
 * keys contain "://". Running any of them twice converts nothing the
 * second time. Nothing is ever dropped: values union across the
 * profiles of a group.
 */
object DomainMigration {

    /** Live channel favorites: keys "<providerId>/<channel.identity>" whose prefix is a current profile id are rewritten to "<groupKey>/<channel.identity>"; collisions union (the store is a set). Keys already group-scoped, or prefixed by an unknown id, pass through untouched. */
    fun favoriteKeys(favorites: Set<String>, providers: List<Provider>): Set<String> {
        val byId = providers.associateBy { it.id }
        return favorites.mapTo(linkedSetOf()) { key ->
            val prefix = key.substringBefore('/', "")
            val provider = byId[prefix]
            if (provider == null) key else "${providerGroupKey(provider)}/${key.substringAfter('/')}"
        }
    }

    /** Live hidden categories: provider-id map keys become group keys and the (already title-valued) sets union across the group, normalized. Entries keyed by anything else pass through untouched. */
    fun hiddenLiveCategories(stored: Map<String, Set<String>>, providers: List<Provider>): Map<String, Set<String>> {
        val byId = providers.associateBy { it.id }
        val out = linkedMapOf<String, MutableSet<String>>()
        stored.forEach { (key, titles) ->
            val target = byId[key]?.let { providerGroupKey(it) } ?: key
            out.getOrPut(target) { linkedSetOf() }.addAll(titles.map { normalizeCategoryTitle(it) })
        }
        return out.mapValues { it.value.toSet() }
    }

    /** VOD favorites: entries whose scope is a current profile id are rewritten to that profile's group key. Duplicates on (group, movie id) collapse, first entry wins — the same account favorited on two of its profiles keeps the earliest snapshot. */
    fun vodFavorites(favorites: List<VodFavorite>, providers: List<Provider>): List<VodFavorite> {
        val byId = providers.associateBy { it.id }
        val seen = HashSet<Pair<String, String>>()
        return favorites.mapNotNull { favorite ->
            val scoped = byId[favorite.providerId]?.let { favorite.copy(providerId = providerGroupKey(it)) } ?: favorite
            if (seen.add(scoped.providerId to scoped.movie.id)) scoped else null
        }
    }

    /**
     * Active-account map: legacy keys are "scheme://host:port" and are
     * re-keyed through the recorded provider's group; the first
     * recorded active per group wins. Keys without "://" are already
     * group keys and pass through. Startup selection re-pins every
     * multi-account group to its default immediately after this runs,
     * so the conversion only needs to be lossless, not clever.
     */
    fun activeByHost(stored: Map<String, String>, providers: List<Provider>): Map<String, String> {
        val byId = providers.associateBy { it.id }
        val out = linkedMapOf<String, String>()
        stored.forEach { (key, id) ->
            val target = if ("://" in key) byId[id]?.let { portalGroupKey(it.url) } else key
            if (target != null && target !in out) out[target] = id
        }
        return out
    }

    /**
     * The one lazy migration: a provider's legacy VOD hidden set holds
     * portal category ids, which only that provider's loaded category
     * list can resolve. Translates the ids present in [categories] to
     * normalized titles; ids the catalog no longer carries are
     * dropped (they name a category that does not exist anymore).
     */
    fun legacyVodHiddenTitles(legacyIds: Set<String>, categories: List<VodCategory>): Set<String> =
        categories.filter { it.id in legacyIds }.mapTo(linkedSetOf()) { normalizeCategoryTitle(it.title) }
}

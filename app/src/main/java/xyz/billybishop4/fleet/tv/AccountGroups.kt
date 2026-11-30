package xyz.billybishop4.fleet.tv

import java.net.URI
import java.util.Locale

/**
 * The group key for a portal profile URL: the lowercase scheme plus
 * the lowercase host plus the effective port (the explicit port, else
 * 443 for https / 80 for http), parsed from the stored URL. Two entries
 * for the same server group together even if one was typed as a bare
 * domain and the other as a fuller path; an http and an https entry
 * for the same host are different keys, even on the same explicit
 * port. Null when the URL does not parse to a host (with a determinable
 * port): such a profile is always a singleton group.
 */
fun portalHostKey(url: String): String? {
    val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
    val host = uri.host?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return null
    val scheme = uri.scheme?.lowercase(Locale.ROOT)?.takeIf { it.isNotBlank() } ?: return null
    val port = when {
        uri.port >= 0 -> uri.port
        scheme == "https" -> 443
        scheme == "http" -> 80
        else -> return null
    }
    return "$scheme://$host:$port"
}

/** Persisted per-profile usage: how many Repository operations the account has served, and when it last served one. */
data class AccountUsage(val count: Long = 0, val lastUsedMs: Long = 0)

/** The two persisted non-secret maps behind multi-account grouping: the active provider per host group, and per-provider usage stats. */
interface ActiveAccountStore {
    fun activeByHost(): Map<String, String>
    fun setActiveByHost(value: Map<String, String>)
    fun usage(): Map<String, AccountUsage>
    fun setUsage(value: Map<String, AccountUsage>)
}

/**
 * Multi-account grouping, least-frequently-used (LFU) selection and
 * failover ordering for Stalker profiles that share one portal host.
 *
 * Selection policy: ascending usage count, ties broken by
 * least-recently-used (smallest lastUsed), remaining ties keep the
 * stored profile order (stable sort) — so the most-used account is
 * deliberately the last resort. Counts are cumulative with no decay:
 * LFU self-balances as the least-used account is picked until its
 * count catches up.
 *
 * The active account per host group is sticky within a session: it
 * changes only on a cold-start re-pick, an explicit selection
 * ([markActive]), or a failover success — never merely because its
 * usage count rose past a sibling's mid-session.
 */
class StalkerAccounts(
    private val store: ActiveAccountStore,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    /** Guards every read-modify-write of the persisted maps, so concurrent Repository operations cannot lose a usage increment or race the active record. */
    private val lock = Any()
    /** All stalker groups in [providers], in stored order; a profile whose URL yields no host key is its own singleton group. */
    fun groups(providers: List<Provider>): List<List<Provider>> {
        val byKey = linkedMapOf<String, MutableList<Provider>>()
        providers.filter { it.kind == "stalker" }.forEach { p ->
            val key = portalHostKey(p.url) ?: "singleton:${p.id}"
            byKey.getOrPut(key) { mutableListOf() }.add(p)
        }
        return byKey.values.map { it.toList() }
    }

    /** The host group [requested] belongs to, computed over [providers] (plus [requested] itself when it is not in the list). A non-stalker or unparseable profile is a singleton group of itself. */
    fun groupFor(providers: List<Provider>, requested: Provider): List<Provider> {
        if (requested.kind != "stalker") return listOf(requested)
        val key = portalHostKey(requested.url) ?: return listOf(requested)
        val universe = if (providers.any { it.id == requested.id }) providers else providers + requested
        return universe.filter { it.kind == "stalker" && portalHostKey(it.url) == key }
    }

    /** [group] in LFU order: least-used first, least-recently-used first on ties, stored order preserved beyond that. */
    fun lfuOrder(group: List<Provider>): List<Provider> {
        val usage = store.usage()
        return group.sortedWith(compareBy({ usage[it.id]?.count ?: 0L }, { usage[it.id]?.lastUsedMs ?: 0L }))
    }

    /** The recorded active provider id for [requested]'s host group, or null when none is recorded (or the profile has no host key). */
    fun recordedActiveId(providers: List<Provider>, requested: Provider): String? {
        val key = portalHostKey(requested.url) ?: return null
        return store.activeByHost()[key]
    }

    /** The account an operation for [requested] resolves to: the recorded active if it is still in the group, else the LFU pick. */
    fun activeFor(providers: List<Provider>, requested: Provider): Provider {
        val group = groupFor(providers, requested)
        if (group.size == 1) return group.first()
        val recorded = recordedActiveId(providers, requested)
        return group.firstOrNull { it.id == recorded } ?: lfuOrder(group).first()
    }

    /** Attempt order for one operation: the active account first, then the remaining siblings in LFU order (most-used last). */
    fun failoverOrder(providers: List<Provider>, requested: Provider): List<Provider> {
        val group = groupFor(providers, requested)
        if (group.size == 1) return group
        val active = activeFor(providers, requested)
        return listOf(active) + lfuOrder(group).filter { it.id != active.id }
    }

    /**
     * Cold-start rotation, once per process: re-picks the active
     * account for every multi-account host group by LFU and records
     * the pick. Singletons are untouched.
     */
    fun rotateForColdStart(providers: List<Provider>) {
        synchronized(lock) {
            groups(providers).filter { it.size > 1 }.forEach { group -> markActive(lfuOrder(group).first()) }
        }
    }

    /** Records [provider] as the active account for its host group (explicit selection or failover success). No-op for a URL with no host key, and no write when it is already the recorded active. */
    fun markActive(provider: Provider) {
        val key = portalHostKey(provider.url) ?: return
        synchronized(lock) {
            val current = store.activeByHost()
            if (current[key] == provider.id) return
            store.setActiveByHost(current + (key to provider.id))
        }
    }

    /** Credits one successfully served operation to [provider]: its count increments and its lastUsed refreshes. Failed attempts are never credited. */
    fun noteServed(provider: Provider) {
        synchronized(lock) {
            val current = store.usage()
            val previous = current[provider.id] ?: AccountUsage()
            store.setUsage(current + (provider.id to AccountUsage(previous.count + 1, nowMs())))
        }
    }
}

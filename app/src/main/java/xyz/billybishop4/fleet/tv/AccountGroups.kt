package xyz.billybishop4.fleet.tv

import java.net.URI
import java.util.Locale

/**
 * The group key for a portal profile URL: the hostname exactly as
 * entered, lowercased — what Karan calls the account's "domain".
 * Scheme, port and path are all ignored, so an http entry on :8080
 * and an https entry for the same hostname are one group; subdomains
 * are NEVER aggregated (`z.example` and `tv.example` are different
 * groups, and neither groups with `example`). An IP-literal host keys
 * by the IP string itself. A trailing-dot FQDN (`z.example.`) is the
 * same host in DNS and collapses onto the undotted key. Null when
 * the URL does not parse to a host: such a profile is always a
 * singleton group.
 */
fun portalGroupKey(url: String): String? {
    val uri = runCatching { URI(url.trim()) }.getOrNull() ?: return null
    return uri.host?.lowercase(Locale.ROOT)?.trimEnd('.')?.takeIf { it.isNotBlank() }
}

/**
 * The scope key under which a profile's group-shared data lives
 * (category visibility, local favorites): its hostname group key, or
 * a per-profile singleton scope for a URL with no parseable host, so
 * such a profile keeps exactly its own data.
 */
fun providerGroupKey(provider: Provider): String =
    portalGroupKey(provider.url) ?: "provider:${provider.id}"

/**
 * The profile a shell section (Live TV / VOD) opens: the app's
 * current profile ([currentId] — the last explicitly opened or
 * currently serving profile) when it still exists, else the first
 * stalker profile overall — the bootstrap rule, used when no current
 * profile has been established yet or the recorded one was deleted.
 * Null when there are no stalker profiles at all. There is no
 * user-designated "default" profile anymore; the app manages this
 * state itself.
 */
fun resolveEntryProfile(providers: List<Provider>, currentId: String?): Provider? =
    providers.firstOrNull { it.kind == "stalker" && it.id == currentId }
        ?: providers.firstOrNull { it.kind == "stalker" }

/** Persisted per-profile usage: how many Repository operations the account has served, when it last served one, and when it last failed authorization (0 = not cooling down). */
data class AccountUsage(val count: Long = 0, val lastUsedMs: Long = 0, val lastFailureMs: Long = 0)

/** A MAC address reduced to its hex digits, uppercased, so colon, dash and bare spellings of one address compare equal. */
internal fun normalizedMac(mac: String): String =
    mac.filter { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }.uppercase(Locale.ROOT)

/**
 * The existing profile that duplicates [candidate]: another stalker
 * profile (different id) with the same hostname group key AND the
 * same normalized MAC — scheme and port do not distinguish accounts.
 * Null when the candidate is not a stalker profile, its URL yields
 * no group key, its MAC normalizes to empty, or no other profile
 * matches — same hostname with a different MAC and same MAC on a
 * different hostname are both legitimate, distinct accounts.
 */
internal fun duplicateAccount(providers: List<Provider>, candidate: Provider): Provider? {
    if (candidate.kind != "stalker") return null
    val key = portalGroupKey(candidate.url) ?: return null
    val mac = normalizedMac(candidate.mac)
    if (mac.isEmpty()) return null
    return providers.firstOrNull {
        it.id != candidate.id && it.kind == "stalker" && portalGroupKey(it.url) == key && normalizedMac(it.mac) == mac
    }
}

/** The two persisted non-secret maps behind multi-account grouping: the active provider per host group, and per-provider usage stats. */
interface ActiveAccountStore {
    fun activeByHost(): Map<String, String>
    fun setActiveByHost(value: Map<String, String>)
    fun usage(): Map<String, AccountUsage>
    fun setUsage(value: Map<String, AccountUsage>)
}

/**
 * Multi-account grouping, least-frequently-used (LFU) failover
 * ordering and the per-host active account for Stalker profiles that
 * share one portal host.
 *
 * Failover candidate policy: ascending usage count, ties broken by
 * least-recently-used (smallest lastUsed), remaining ties keep the
 * stored profile order (stable sort) — so the most-used account is
 * deliberately the last resort. Counts are cumulative with no decay.
 * An account whose last authorization failure is less than
 * [COOLDOWN_MS] old sorts after every non-cooling sibling (still in
 * LFU order among the cooling ones): cooldown deprioritizes, it
 * never hard-excludes.
 *
 * Group construction dedupes by normalized MAC within a host group
 * (first in stored order wins), so profiles created before the
 * save-time duplicate validation existed cannot produce an
 * identical-twin failover pass.
 *
 * The active account per host group is sticky: it changes only on
 * an explicit selection ([markActive]) or a failover success —
 * never merely because its usage count rose past a sibling's
 * mid-session — and it persists across process restarts. Startup
 * ([ensureStartupActive]) never re-picks: a recorded active that is
 * still in its group starts active again (even inside its
 * cooldown); only a group with no recorded active, or whose
 * recorded active is gone, bootstraps to its earliest-created
 * profile. Selection among siblings is reactive only and begins
 * when an operation actually hits an auth-class error on the
 * serving account. There is no user-designated default account;
 * the app manages this state itself (spec Amendment 5).
 */
class StalkerAccounts(
    private val store: ActiveAccountStore,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    /** Guards every read-modify-write of the persisted maps, so concurrent Repository operations cannot lose a usage increment or race the active record. */
    private val lock = Any()

    /** Drops later profiles whose normalized MAC repeats an earlier one in the same host group; a profile with an empty normalized MAC is never dropped (twinness cannot be established). */
    private fun dedupeByMac(group: List<Provider>): List<Provider> {
        val seen = HashSet<String>()
        return group.filter { p ->
            val mac = normalizedMac(p.mac)
            mac.isEmpty() || seen.add(mac)
        }
    }

    /** All stalker groups in [providers], in stored order; a profile whose URL yields no host key is its own singleton group. Each group is MAC-deduped. */
    fun groups(providers: List<Provider>): List<List<Provider>> {
        val byKey = linkedMapOf<String, MutableList<Provider>>()
        providers.filter { it.kind == "stalker" }.forEach { p ->
            val key = portalGroupKey(p.url) ?: "singleton:${p.id}"
            byKey.getOrPut(key) { mutableListOf() }.add(p)
        }
        return byKey.values.map { dedupeByMac(it) }
    }

    /** The host group [requested] belongs to, computed over [providers] (plus [requested] itself when it is not in the list), MAC-deduped like [groups]. A non-stalker or unparseable profile is a singleton group of itself. */
    fun groupFor(providers: List<Provider>, requested: Provider): List<Provider> {
        if (requested.kind != "stalker") return listOf(requested)
        val key = portalGroupKey(requested.url) ?: return listOf(requested)
        val universe = if (providers.any { it.id == requested.id }) providers else providers + requested
        return dedupeByMac(universe.filter { it.kind == "stalker" && portalGroupKey(it.url) == key })
    }

    /** True while [provider]'s last authorization failure is less than [COOLDOWN_MS] old. A failure stamped in the future (clock rollback or corrupt prefs) is not a valid stamp and never cools: the stamp must lie in 1..now. */
    private fun isCooling(usage: Map<String, AccountUsage>, provider: Provider, now: Long): Boolean {
        val failed = usage[provider.id]?.lastFailureMs ?: 0L
        return failed in 1..now && now - failed < COOLDOWN_MS
    }

    /** [group] in failover candidate order: non-cooling siblings in LFU order first, then cooling siblings in LFU order. Used only once an operation has failed on the serving account — never to pre-select at startup. */
    fun selectionOrder(group: List<Provider>): List<Provider> {
        val usage = store.usage()
        val now = nowMs()
        val lfu = group.sortedWith(compareBy({ usage[it.id]?.count ?: 0L }, { usage[it.id]?.lastUsedMs ?: 0L }))
        return lfu.filterNot { isCooling(usage, it, now) } + lfu.filter { isCooling(usage, it, now) }
    }

    /** The recorded active provider id for [requested]'s host group, or null when none is recorded (or the profile has no host key). */
    fun recordedActiveId(providers: List<Provider>, requested: Provider): String? {
        val key = portalGroupKey(requested.url) ?: return null
        return store.activeByHost()[key]
    }

    /** The account an operation for [requested] resolves to: the recorded active if it is still in the group, else the bootstrap pick — the group's earliest-created profile (groups preserve stored order). Resolution is never usage-based. */
    fun activeFor(providers: List<Provider>, requested: Provider): Provider {
        val group = groupFor(providers, requested)
        if (group.size == 1) return group.first()
        val recorded = recordedActiveId(providers, requested)
        return group.firstOrNull { it.id == recorded } ?: group.first()
    }

    /** Attempt order for one operation: the active account first, then the remaining siblings in selection order (healthy before cooling, most-used last within each partition). */
    fun failoverOrder(providers: List<Provider>, requested: Provider): List<Provider> {
        val group = groupFor(providers, requested)
        if (group.size == 1) return group
        val active = activeFor(providers, requested)
        return listOf(active) + selectionOrder(group).filter { it.id != active.id }
    }

    /**
     * Startup state resolution, once per process: a multi-account
     * host group whose recorded active account is still a member
     * keeps it — a failover winner or an explicit pick from a
     * previous session is this session's starting account (sticky
     * across restarts). Only a group with no recorded active, or
     * whose recorded active is gone (its profile was deleted),
     * bootstraps: its earliest-created profile is recorded as
     * active. Usage counts and cooldown stamps are NOT consulted,
     * so a recorded active inside its 12h cooldown still starts
     * active; if it is genuinely dead, its first operation's auth
     * error is what begins sibling selection. Nothing here raises a
     * switch event or notice. Singletons are untouched.
     */
    fun ensureStartupActive(providers: List<Provider>) {
        synchronized(lock) {
            val recorded = store.activeByHost()
            groups(providers).filter { it.size > 1 }.forEach { group ->
                val key = portalGroupKey(group.first().url) ?: return@forEach
                if (group.none { it.id == recorded[key] }) markActive(group.first())
            }
        }
    }

    /**
     * One-time upgrade seeding, run by the model only on the first
     * launch of the build that replaced the default-profile
     * designation with managed state: each multi-account group with
     * NO recorded active account is seeded from the legacy rule —
     * the old default provider ([legacyDefaultId], read from the
     * stored preferences of the previous build) when it belongs to
     * the group, else the group's earliest-created profile — so the
     * first launch starts where the previous build would have. A
     * group whose recorded active is still a member is never
     * overwritten; a stale recorded id (profile since deleted)
     * counts as unrecorded.
     */
    fun seedActiveFromLegacyDefault(providers: List<Provider>, legacyDefaultId: String?) {
        synchronized(lock) {
            val recorded = store.activeByHost()
            val legacy = legacyDefaultId?.takeIf { it.isNotBlank() }
            groups(providers).filter { it.size > 1 }.forEach { group ->
                val key = portalGroupKey(group.first().url) ?: return@forEach
                // A recorded id that is no longer a group member is
                // stale, not an active account: it seeds like an
                // unrecorded group (mirrors ensureStartupActive).
                if (group.none { it.id == recorded[key] }) markActive(group.firstOrNull { it.id == legacy } ?: group.first())
            }
        }
    }

    /** Records [provider] as the active account for its host group (explicit selection or failover success). No-op for a URL with no host key, and no write when it is already the recorded active. */
    fun markActive(provider: Provider) {
        val key = portalGroupKey(provider.url) ?: return
        synchronized(lock) {
            val current = store.activeByHost()
            if (current[key] == provider.id) return
            store.setActiveByHost(current + (key to provider.id))
        }
    }

    /** Credits one successfully served operation to [provider]: its count increments, its lastUsed refreshes, and any recorded authorization failure is cleared (the account is no longer cooling). Failed attempts are never credited. */
    fun noteServed(provider: Provider) {
        synchronized(lock) {
            val current = store.usage()
            val previous = current[provider.id] ?: AccountUsage()
            store.setUsage(current + (provider.id to previous.copy(count = previous.count + 1, lastUsedMs = nowMs(), lastFailureMs = 0)))
        }
    }

    /**
     * Save-time counterpart of the duplicate guard, called when an
     * existing profile is saved: if the profile's MAC changed
     * (normalized comparison — the same one [duplicateAccount] uses,
     * so a mere respelling does not count), the profile is
     * effectively a new account, so its usage record — count and
     * failure stamp together — is dropped and it starts fresh in
     * selection ordering with no inherited cooldown. A save that
     * keeps the MAC, a non-stalker profile, or mismatched ids
     * leaves every record untouched.
     */
    fun resetIfMacChanged(previous: Provider, updated: Provider) {
        if (previous.id != updated.id) return
        if (previous.kind != "stalker" || updated.kind != "stalker") return
        if (normalizedMac(previous.mac) == normalizedMac(updated.mac)) return
        synchronized(lock) {
            val current = store.usage()
            if (updated.id in current) store.setUsage(current - updated.id)
        }
    }

    /** Records an authorization failure for [provider], starting its cooldown; creates a zero-count entry when the account has never served. Count and lastUsed are untouched. */
    fun noteAuthFailure(provider: Provider) {
        synchronized(lock) {
            val current = store.usage()
            val previous = current[provider.id] ?: AccountUsage()
            store.setUsage(current + (provider.id to previous.copy(lastFailureMs = nowMs())))
        }
    }

    companion object {
        /** How long a failed account stays deprioritized behind its healthy siblings: 12 hours. */
        const val COOLDOWN_MS: Long = 12L * 60 * 60 * 1000
    }
}

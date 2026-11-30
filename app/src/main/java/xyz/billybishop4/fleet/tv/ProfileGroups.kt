package xyz.billybishop4.fleet.tv

import java.util.Locale

/**
 * One row of the grouped Manage Profiles list: either a portal
 * group header or one account under it. The list the user sees is
 *
 *     Provider or Host
 *     - account 1
 *     - account 2
 *
 * assembled by [assembleProfileList] from the flat profile list.
 */
sealed interface ProfileListRow

/** Header row for one hostname group; [label] is the hostname (or the sole profile's name for a group whose URL yields no host). */
data class ProfileGroupHeader(val groupKey: String, val label: String) : ProfileListRow

/**
 * Account row. [active] marks the account in use for its group;
 * [macHint] disambiguates same-named accounts within a group with
 * the MAC's last octet only — full MACs stay in the edit form;
 * [setupRequired] preserves the non-stalker subtitle behavior.
 */
data class ProfileAccountRow(
    val provider: Provider,
    val active: Boolean,
    val macHint: String?,
    val setupRequired: Boolean,
) : ProfileListRow

/**
 * Groups [providers] under their hostname group key
 * ([providerGroupKey]: URL hostname lowercased, scheme/port/path
 * ignored, subdomains distinct) for the Manage Profiles view.
 *
 * Ordering is deterministic: groups appear in the order of their
 * earliest-created profile (first appearance in [providers], which
 * is Store/creation order) and accounts keep input order within a
 * group — grouping only inserts headers into the existing order.
 *
 * Every profile appears exactly once, whatever its kind. This
 * deliberately does not reuse [StalkerAccounts.groups]: that
 * grouping is stalker-only and MAC-deduped for failover, and a
 * management view must never hide a profile the user may need to
 * edit or delete.
 *
 * Active marking comes from [activeIdByGroup] (the persisted
 * active-account map, group key → profile id): in a multi-account
 * group exactly the recorded account is active, and a group with
 * no record — or a record pointing outside the group — marks none.
 * A singleton group's sole account is always active: it is the
 * only account that can serve its host, and the state layer simply
 * never records singletons.
 */
fun assembleProfileList(
    providers: List<Provider>,
    activeIdByGroup: Map<String, String>,
): List<ProfileListRow> {
    if (providers.isEmpty()) return emptyList()
    val groups = linkedMapOf<String, MutableList<Provider>>()
    providers.forEach { p -> groups.getOrPut(providerGroupKey(p)) { mutableListOf() }.add(p) }
    val out = ArrayList<ProfileListRow>(providers.size + groups.size)
    groups.forEach { (key, members) ->
        out += ProfileGroupHeader(key, portalGroupKey(members.first().url) ?: members.first().name)
        val nameCounts = members.groupingBy { it.name.trim().lowercase(Locale.ROOT) }.eachCount()
        members.forEach { p ->
            val active = if (members.size == 1) true else activeIdByGroup[key] == p.id
            val duplicateName = (nameCounts[p.name.trim().lowercase(Locale.ROOT)] ?: 0) > 1
            out += ProfileAccountRow(
                provider = p,
                active = active,
                macHint = if (duplicateName) macLastOctetHint(p.mac) else null,
                setupRequired = p.kind != "stalker",
            )
        }
    }
    return out
}

/** "MAC ends in XX" for the MAC's last octet (uppercase hex); null when the MAC normalizes to fewer than two hex digits. */
private fun macLastOctetHint(mac: String): String? {
    val hex = normalizedMac(mac)
    return if (hex.length < 2) null else "MAC ends in " + hex.substring(hex.length - 2)
}

package xyz.billybishop4.fleet.tv

/** One parsed import line: a portal address and a MAC, not yet validated or deduplicated — FleetModel runs both through the same checks as a hand-typed profile. */
data class ImportedAccountDraft(val line: Int, val url: String, val mac: String)

/** The parse outcome for one pasted collection: the drafts that carried both halves, and one plain-language problem per rejected line, each prefixed with its line number. */
data class AccountImportParse(val drafts: List<ImportedAccountDraft>, val problems: List<String>)

/** A MAC in any spelling the profile form accepts: colon pairs, dash pairs, or twelve bare hex digits. */
private val macShape = Regex("(?:[0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}|[0-9A-Fa-f]{12}")

/**
 * Parses a pasted collection of accounts, one per line. Each content
 * line must carry exactly a portal address and a MAC, comma- or
 * whitespace-separated, in either order (the MAC-shaped token is the
 * MAC). The address may omit its scheme (http:// is assumed) and may
 * carry a path. Blank lines and lines starting with '#' are skipped
 * and never reported. A line that cannot yield both halves is
 * reported by line number and imports nothing; it never blocks the
 * valid lines around it. Shape only — portal validation and the
 * duplicate guard run afterwards, in FleetModel, so their messages
 * are the same ones the single-add form produces.
 */
fun parseAccountImport(text: String): AccountImportParse {
    val drafts = mutableListOf<ImportedAccountDraft>()
    val problems = mutableListOf<String>()
    text.lines().forEachIndexed { index, raw ->
        val line = index + 1
        val content = raw.trim()
        if (content.isEmpty() || content.startsWith("#")) return@forEachIndexed
        val tokens = content.split(Regex("[,\\s]+")).filter { it.isNotBlank() }
        val macIndex = tokens.indexOfFirst { macShape.matches(it) }
        val mac = tokens.getOrNull(macIndex)
        val url = tokens.getOrNull(if (macIndex == 0) 1 else 0)
        when {
            tokens.size != 2 || mac == null || url == null ->
                problems += "Line $line: expected a portal address and a MAC address."
            else -> drafts += ImportedAccountDraft(line, if ("://" in url) url else "http://$url", mac)
        }
    }
    return AccountImportParse(drafts, problems)
}

/**
 * The deterministic import name for one account: "<hostname> ·
 * <last MAC octet>", so a pasted collection reads predictably in the
 * profile list. When the name is already taken — by an existing
 * profile or an earlier import — " (2)", " (3)", … is appended until
 * it is free. [taken] is mutated with the returned name.
 */
fun importAccountName(url: String, mac: String, taken: MutableSet<String>): String {
    val host = portalGroupKey(url) ?: "Portal"
    val octet = normalizedMac(mac).takeLast(2).ifBlank { "00" }
    val base = "$host · $octet"
    var name = base
    var suffix = 2
    while (!taken.add(name)) { name = "$base (${suffix++})" }
    return name
}

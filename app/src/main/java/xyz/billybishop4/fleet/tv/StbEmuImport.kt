package xyz.billybishop4.fleet.tv

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.zip.ZipInputStream
import org.json.JSONException
import org.json.JSONObject

/**
 * Import profiles from a StbEmu backup, mirroring the exact device
 * identity StbEmu presents (plan: asdf/plans/stbemu-settings-import.md).
 * Pure and JVM-testable like [parseAccountImport]: no Android
 * dependencies, no network, and nothing here logs — a backup is the
 * user's credential file, so its values are only ever carried into
 * [Provider] records the user previewed and confirmed.
 *
 * Schema (StbEmu Pro 1.1.9, read from its backup writer code): a ZIP
 * at the shared-storage root holding settings.json, profiles.json and
 * remote_controls.json at the zip root; profiles.json is
 * `{"metadata":{...},"profiles":[...]}` with Gson field names
 * (portal_url, mac_address, serial_number, device_id, device_id2,
 * device_signature, stb_model like "mag-250", hardware_version,
 * image_version, name, ...). Nulls are omitted; unknown keys are
 * ignored. The 2.x standalone-JSON variant is accepted tolerantly in
 * the same shape (its key parity is unverified).
 */

/** Largest backup text accepted: 2 MB of characters. */
internal const val STBEMU_MAX_TEXT_CHARS = 2_000_000

/** Largest backup file accepted, ZIP or JSON: 4 MB. */
internal const val STBEMU_MAX_FILE_BYTES = 4_000_000

/** Most profiles read from one backup; extras are reported, not read. */
internal const val STBEMU_MAX_PROFILES = 100

/** Most ZIP entries enumerated before the archive is refused. */
internal const val STBEMU_MAX_ZIP_ENTRIES = 16

/** Largest single uncompressed ZIP entry accepted (the profiles payload). */
internal const val STBEMU_MAX_ZIP_ENTRY_BYTES = 2_000_000

/** Largest total uncompressed ZIP content accepted across all entries. */
internal const val STBEMU_MAX_ZIP_TOTAL_BYTES = 4_000_000

/** Longest single mapped field accepted; longer values make the profile unimportable. */
internal const val STBEMU_MAX_FIELD_CHARS = 2_048

/** One profile extracted from a backup: mapped fields only, trimmed, empty = absent. Not yet validated. */
data class StbEmuProfileDraft(
    val name: String,
    val url: String,
    val mac: String,
    val serialNumber: String,
    val deviceId: String,
    val deviceId2: String,
    val signature: String,
    /** Normalized model ("MAG250"), or empty when absent/unrecognized (the default then applies). */
    val stbType: String,
    val hwVersion: String,
    val imageVersion: String,
)

/**
 * The parse outcome for one backup: the drafts that carried a portal
 * address and a MAC, one plain-language problem per profile that
 * cannot be imported, and [fatal] when the file is not a usable
 * backup at all (then drafts/problems are empty).
 */
data class StbEmuImportParse(
    val drafts: List<StbEmuProfileDraft>,
    val problems: List<String>,
    val fatal: String? = null,
)

private const val NOT_A_BACKUP = "That file doesn't look like a StbEmu backup."
private const val TOO_LARGE = "That backup file is too large to import."

/** A display name for preview rows: the profile's own name, capped, or a plain stand-in. */
private fun draftLabel(name: String): String =
    name.trim().take(60).ifBlank { "Unnamed profile" }

/**
 * Canonicalizes a MAC the way bulk import does (dash pairs and bare
 * twelve-hex spellings become colon form, uppercased); anything else
 * passes through trimmed for [validatedPortal] to judge.
 */
private fun canonicalMac(raw: String): String {
    val value = raw.trim().replace('-', ':').uppercase(Locale.ROOT)
    return if (Regex("[0-9A-F]{12}").matches(value)) value.chunked(2).joinToString(":") else value
}

/**
 * Normalizes a StbEmu stb_model ("mag-250") to 777tv's spelling
 * ("MAG250"), validated against the same model regex the profile form
 * uses. Absent or unrecognized yields empty: the default model then
 * applies, and an update keeps the existing profile's model.
 */
private fun normalizedStbType(raw: String): String {
    val value = raw.trim().uppercase(Locale.ROOT).replace("-", "")
    return if (Regex("[A-Z0-9_]{1,32}").matches(value)) value else ""
}

/**
 * Parses backup JSON text (the profiles.json payload, or a standalone
 * 2.x JSON backup) into drafts. Defensive by construction: size and
 * profile-count caps, string values only for mapped fields, unknown
 * keys ignored, empty treated as absent. A profile missing its portal
 * address or MAC is reported as a problem, never guessed; portal
 * validation itself runs later, in [previewStbEmuImport], through the
 * same [validatedPortal] gate as a hand-typed profile.
 */
fun parseStbEmuBackup(text: String): StbEmuImportParse {
    if (text.length > STBEMU_MAX_TEXT_CHARS) return StbEmuImportParse(emptyList(), emptyList(), TOO_LARGE)
    val root = try {
        JSONObject(text.trim().trim('\uFEFF'))
    } catch (_: JSONException) {
        return StbEmuImportParse(emptyList(), emptyList(), NOT_A_BACKUP)
    }
    val profiles = root.optJSONArray("profiles")
        ?: return StbEmuImportParse(emptyList(), emptyList(), NOT_A_BACKUP)
    val drafts = mutableListOf<StbEmuProfileDraft>()
    val problems = mutableListOf<String>()
    val count = minOf(profiles.length(), STBEMU_MAX_PROFILES)
    for (index in 0 until count) {
        val entry = profiles.optJSONObject(index)
        if (entry == null) {
            problems += "Can't import — one entry in the backup is not a profile."
            continue
        }
        // String values only: a number/boolean/object where a mapped
        // field belongs is treated as absent, never coerced.
        fun field(key: String): String = (entry.opt(key) as? String)?.trim().orEmpty()
        // The name is displayed and stored; control characters
        // (including newlines) have no place in it.
        val name = field("name").filter { !it.isISOControl() }.trim()
        val url = field("portal_url")
        val mac = field("mac_address")
        val mapped = listOf(
            name, url, mac, field("serial_number"), field("device_id"),
            field("device_id2"), field("device_signature"), field("stb_model"),
            field("hardware_version"), field("image_version"),
        )
        when {
            mapped.any { it.length > STBEMU_MAX_FIELD_CHARS } ->
                problems += "Can't import — ${draftLabel(name)}: its details are too long to import."
            url.isEmpty() ->
                problems += "Can't import — ${draftLabel(name)}: no portal address in the backup."
            mac.isEmpty() ->
                problems += "Can't import — ${draftLabel(name)}: no MAC address in the backup."
            else -> drafts += StbEmuProfileDraft(
                name = name.take(100),
                url = url,
                mac = canonicalMac(mac),
                serialNumber = field("serial_number"),
                deviceId = field("device_id"),
                deviceId2 = field("device_id2"),
                signature = field("device_signature"),
                stbType = normalizedStbType(field("stb_model")),
                hwVersion = field("hardware_version"),
                // Image version must be numeric to be sent; a
                // non-numeric backup value is dropped, not fatal.
                imageVersion = field("image_version").takeIf { Regex("[0-9]{1,10}").matches(it) }.orEmpty(),
            )
        }
    }
    if (profiles.length() > STBEMU_MAX_PROFILES)
        problems += "Only the first $STBEMU_MAX_PROFILES profiles in the backup were read."
    if (drafts.isEmpty() && problems.isEmpty())
        return StbEmuImportParse(emptyList(), emptyList(),
            "This backup has no profiles with a portal address and MAC address.")
    return StbEmuImportParse(drafts, problems)
}

/**
 * Extracts the profiles.json payload from a 1.1.9 backup ZIP, in
 * memory only: entries are read as bytes and never written anywhere,
 * so entry names are data, never paths. Caps are enforced while
 * reading — declared entry sizes are never trusted — and only the
 * profiles entry is retained; settings and remote-control entries
 * are counted against the total cap and discarded. Returns the
 * payload text, or null with [fatal] naming the plain reason.
 */
internal class StbEmuZipResult(val text: String?, val fatal: String?)

internal fun extractStbEmuProfilesJson(zipBytes: ByteArray): StbEmuZipResult {
    if (zipBytes.size > STBEMU_MAX_FILE_BYTES) return StbEmuZipResult(null, TOO_LARGE)
    var payload: ByteArray? = null
    var total = 0L
    var entries = 0
    try {
        ZipInputStream(ByteArrayInputStream(zipBytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries++
                if (entries > STBEMU_MAX_ZIP_ENTRIES) return StbEmuZipResult(null, TOO_LARGE)
                val wanted = payload == null &&
                    entry.name.substringAfterLast('/') == "profiles.json"
                val kept = if (wanted) ByteArrayOutputStream() else null
                val buffer = ByteArray(8192)
                var entryBytes = 0L
                while (true) {
                    val read = zip.read(buffer)
                    if (read < 0) break
                    entryBytes += read
                    total += read
                    if (entryBytes > STBEMU_MAX_ZIP_ENTRY_BYTES || total > STBEMU_MAX_ZIP_TOTAL_BYTES)
                        return StbEmuZipResult(null, TOO_LARGE)
                    kept?.write(buffer, 0, read)
                }
                if (kept != null) payload = kept.toByteArray()
                zip.closeEntry()
            }
        }
    } catch (_: Exception) {
        return StbEmuZipResult(null, NOT_A_BACKUP)
    }
    val bytes = payload ?: return StbEmuZipResult(null, NOT_A_BACKUP)
    return StbEmuZipResult(String(bytes, Charsets.UTF_8), null)
}

/**
 * Parses an acquired backup file of either variant: ZIP magic means
 * the 1.1.9 archive (profiles.json extracted in memory), anything
 * else is decoded as UTF-8 JSON text (the 2.x standalone variant).
 */
fun parseStbEmuBackupBytes(bytes: ByteArray): StbEmuImportParse {
    if (bytes.size > STBEMU_MAX_FILE_BYTES)
        return StbEmuImportParse(emptyList(), emptyList(), TOO_LARGE)
    val isZip = bytes.size >= 4 &&
        bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte() &&
        bytes[2] == 3.toByte() && bytes[3] == 4.toByte()
    if (!isZip) return parseStbEmuBackup(String(bytes, Charsets.UTF_8))
    val extracted = extractStbEmuProfilesJson(bytes)
    val text = extracted.text
        ?: return StbEmuImportParse(emptyList(), emptyList(), extracted.fatal ?: NOT_A_BACKUP)
    return parseStbEmuBackup(text)
}

/** One preview row: what importing this backup profile will do, in plain language. */
sealed interface StbEmuImportRow {
    val label: String

    /**
     * A profile that does not exist yet; [provider] is ready to save.
     * [draft] is the parsed backup profile it came from, carried so
     * the post-import consistency check can compare what was stored
     * against the backup itself, not just our own intermediate.
     */
    data class New(
        val provider: Provider,
        val draft: StbEmuProfileDraft,
        override val label: String,
    ) : StbEmuImportRow

    /**
     * The same host+MAC already exists: [updated] replaces it in
     * place (same id, so current/active state, favorites, categories
     * and usage are preserved) with the mirrored identity.
     * [identityChanges] flags that a non-blank existing identity will
     * change, so the preview never overwrites silently. [draft] is
     * the parsed backup profile, for the consistency check.
     */
    data class Update(
        val updated: Provider,
        val draft: StbEmuProfileDraft,
        val identityChanges: Boolean,
        override val label: String,
    ) : StbEmuImportRow

    /** A profile that cannot be imported; [label] carries the plain reason. */
    data class Skip(override val label: String) : StbEmuImportRow
}

/** The preview for one backup against the saved profiles: rows in backup order, plus a fatal reason when nothing could be read. */
data class StbEmuImportPreview(val rows: List<StbEmuImportRow>, val fatal: String? = null) {
    val importable: Int get() = rows.count { it !is StbEmuImportRow.Skip }
}

/**
 * Classifies every parsed draft against [existing]: new profile,
 * update-in-place on a host+MAC match ([duplicateAccount] semantics),
 * or can't-import with the plain reason. Every draft passes the
 * [validatedPortal] gate first. A host+MAC repeated inside one backup
 * imports once; the repeat is reported. Nothing is written here —
 * FleetModel applies the preview in one providers write.
 */
fun previewStbEmuImport(
    parse: StbEmuImportParse,
    existing: List<Provider>,
    newId: () -> String,
): StbEmuImportPreview {
    if (parse.fatal != null) return StbEmuImportPreview(emptyList(), parse.fatal)
    val rows = mutableListOf<StbEmuImportRow>()
    val takenNames = existing.mapTo(mutableSetOf()) { it.name }
    val seenInBackup = mutableSetOf<Pair<String?, String>>()
    for (draft in parse.drafts) {
        val candidate = try {
            validatedPortal(
                Provider(
                    id = newId(), name = draft.name, url = draft.url, mac = draft.mac,
                    serialNumber = draft.serialNumber, deviceId = draft.deviceId,
                    deviceId2 = draft.deviceId2, signature = draft.signature,
                    stbType = draft.stbType.ifBlank { "MAG250" },
                    hwVersion = draft.hwVersion, imageVersion = draft.imageVersion,
                )
            )
        } catch (e: Exception) {
            rows += StbEmuImportRow.Skip(
                "Can't import — ${draftLabel(draft.name)}: ${e.message ?: "its details are not valid."}")
            continue
        }
        val host = portalGroupKey(candidate.url)
        val identityKey = host to normalizedMac(candidate.mac)
        if (host != null && !seenInBackup.add(identityKey)) {
            rows += StbEmuImportRow.Skip(
                "Can't import — ${draftLabel(draft.name)}: this account is already in the backup.")
            continue
        }
        val match = duplicateAccount(existing, candidate)
        if (match == null) {
            // A nameless StbEmu profile gets the bulk-import
            // auto-name; a named one keeps its name verbatim.
            val named = if (draft.name.isBlank())
                candidate.copy(name = importAccountName(candidate.url, candidate.mac, takenNames))
            else candidate.also { takenNames += it.name }
            rows += StbEmuImportRow.New(named, draft, "New profile — ${named.name} (${host ?: "portal"})")
        } else {
            val updated = try {
                validatedPortal(
                    match.copy(
                        // Keep the stored name unless blank, and the
                        // stored address: same host by construction,
                        // and the working spelling wins.
                        name = match.name.ifBlank { candidate.name },
                        serialNumber = candidate.serialNumber,
                        deviceId = candidate.deviceId,
                        deviceId2 = candidate.deviceId2,
                        signature = candidate.signature,
                        // An absent/unrecognized backup model must
                        // not reset a model the user set by hand.
                        stbType = draft.stbType.ifBlank { match.stbType },
                        hwVersion = candidate.hwVersion,
                        imageVersion = candidate.imageVersion.ifBlank { match.imageVersion },
                    )
                )
            } catch (e: Exception) {
                rows += StbEmuImportRow.Skip(
                    "Can't import — ${draftLabel(match.name)}: ${e.message ?: "its details are not valid."}")
                continue
            }
            val identityChanges = listOf(
                match.serialNumber to updated.serialNumber,
                match.deviceId to updated.deviceId,
                match.deviceId2 to updated.deviceId2,
                match.signature to updated.signature,
            ).any { (before, after) -> before.isNotBlank() && before != after }
            val note = if (identityChanges) "device identity will change to match StbEmu"
                else "device identity will be copied from StbEmu"
            rows += StbEmuImportRow.Update(updated, draft, identityChanges,
                "Update existing profile — ${updated.name} ($note)")
        }
    }
    parse.problems.forEach { rows += StbEmuImportRow.Skip(it) }
    return StbEmuImportPreview(rows)
}

/**
 * Applies a preview to [existing]: updates replace by id in place,
 * new profiles append in backup order, skips change nothing. An
 * update whose target vanished since the preview is dropped rather
 * than resurrecting a deleted profile.
 */
fun applyStbEmuImport(existing: List<Provider>, preview: StbEmuImportPreview): List<Provider> {
    var result = existing
    for (row in preview.rows) {
        when (row) {
            is StbEmuImportRow.New -> result = result + row.provider
            is StbEmuImportRow.Update ->
                if (result.any { it.id == row.updated.id })
                    result = result.map { if (it.id == row.updated.id) row.updated else it }
            is StbEmuImportRow.Skip -> Unit
        }
    }
    return result
}

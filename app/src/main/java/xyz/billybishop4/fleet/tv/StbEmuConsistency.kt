package xyz.billybishop4.fleet.tv

import java.net.SocketTimeoutException

/**
 * Post-import consistency check for StbEmu backup import (plan:
 * asdf/plans/stbemu-import-consistency-check.md). Pure and
 * JVM-testable: no Android dependencies, no network, and nothing here
 * logs or formats credential values — verdicts name FIELDS only, so a
 * backup's portal/MAC/serial/device values can never leak into the
 * report, a log, or a test failure message.
 *
 * Two automatic layers, both offline:
 * 1. Read-back equality — the profile re-read from storage after the
 *    import write still carries the backup's values, under the same
 *    normalization import applies.
 * 2. Wire-identity equality — the identity parameters 777tv will
 *    actually send in get_profile ([wireIdentity]) equal the
 *    backup's, which is what makes the backend see one device record.
 * The third layer (the portal accepting the identity) is the opt-in
 * Verify action; [stbEmuVerifyOutcomeText] words its verdict.
 */

/**
 * The consistency verdict for one imported profile, as plain field
 * names. [readBackMismatches] are stored-vs-backup differences;
 * [wireMismatches] are presented-vs-backup identity differences;
 * [wireExtras] are identity parameters 777tv will send that the
 * backup does not carry (pre-existing HW Version 2 / PIN on an
 * updated profile) — a note, not a mismatch.
 */
data class StbEmuConsistency(
    val readBackMismatches: List<String>,
    val wireMismatches: List<String>,
    val wireExtras: List<String>,
) {
    /** True when the stored profile and the presented identity both match the backup. */
    val matches: Boolean get() = readBackMismatches.isEmpty() && wireMismatches.isEmpty()
}

/** Backup identity keys and their plain-language names, in report order. */
private val BACKUP_IDENTITY_FIELDS = listOf(
    "sn" to "serial number",
    "device_id" to "device ID",
    "device_id2" to "device ID 2",
    "signature" to "signature",
)

/** Presented-only identity keys (never in a backup) and their plain-language names, matching the profile form's labels. */
private val EXTRA_IDENTITY_FIELDS = listOf(
    "hw_version_2" to "HW Version 2",
    "pin" to "PIN",
)

/**
 * Checks one imported profile: [stored] is the profile read back
 * from storage after the import write, [expected] is the preview
 * row's validated outcome (it encodes import's deliberate fallbacks:
 * an update keeps the stored portal-address spelling and, when the
 * backup has no model, the stored/default STB model), and [draft] is
 * the parsed backup profile — the ground truth both layers compare
 * against, so a mapping bug in preview classification cannot pass by
 * agreeing with itself.
 */
fun checkStbEmuConsistency(
    stored: Provider,
    expected: Provider,
    draft: StbEmuProfileDraft,
): StbEmuConsistency {
    val readBack = mutableListOf<String>()
    // Portal address: the write must have landed exactly as expected,
    // and the host must be the backup's host (an update deliberately
    // keeps the stored spelling — same host, maybe different scheme,
    // port or path — so the backup comparison is by host).
    if (stored.url != expected.url || portalGroupKey(stored.url) != portalGroupKey(draft.url))
        readBack += "portal address"
    if (normalizedMac(stored.mac) != normalizedMac(draft.mac)) readBack += "MAC address"
    if (stored.serialNumber != draft.serialNumber) readBack += "serial number"
    if (stored.deviceId != draft.deviceId) readBack += "device ID"
    if (stored.deviceId2 != draft.deviceId2) readBack += "device ID 2"
    if (stored.signature != draft.signature) readBack += "signature"
    // STB model: against the backup when the backup carries one, and
    // against the expected outcome always (covers the default model
    // on a new profile and the kept model on an update).
    if (stored.stbType != expected.stbType ||
        (draft.stbType.isNotBlank() && stored.stbType != draft.stbType)
    ) readBack += "STB model"

    // Wire identity: what 777tv will present vs what the backup
    // carries, non-blank filtered on both sides exactly as the wire
    // construction filters. A key blank in the backup but presented
    // from storage is a mismatch (import overwrites identity fields
    // unconditionally, so it can only mean the write diverged).
    val backupWire = mapOf(
        "sn" to draft.serialNumber,
        "device_id" to draft.deviceId,
        "device_id2" to draft.deviceId2,
        "signature" to draft.signature,
    ).filterValues { it.isNotBlank() }
    val presentedWire = wireIdentity(stored)
    val wireMismatches = BACKUP_IDENTITY_FIELDS
        .filter { (key, _) -> presentedWire[key] != backupWire[key] }
        .map { (_, label) -> label }
    val wireExtras = EXTRA_IDENTITY_FIELDS
        .filter { (key, _) -> key in presentedWire }
        .map { (_, label) -> label }
    return StbEmuConsistency(readBack, wireMismatches, wireExtras)
}

/** The plain-language verdict line for one checked profile. Field names only, never values. */
fun stbEmuConsistencyVerdict(result: StbEmuConsistency): String {
    val sentences = mutableListOf<String>()
    when {
        result.matches -> sentences += "Identity matches StbEmu backup."
        result.readBackMismatches.isNotEmpty() && result.wireMismatches.isNotEmpty() -> {
            sentences += "Saved profile differs from the backup: ${result.readBackMismatches.joinToString(", ")}."
            sentences += "What 777tv sends differs too: ${result.wireMismatches.joinToString(", ")}."
        }
        result.readBackMismatches.isNotEmpty() ->
            sentences += "Saved profile differs from the backup: ${result.readBackMismatches.joinToString(", ")}."
        else ->
            // Read-back agreed but the presented identity did not: a
            // filtering/blanking bug, worded distinctly so it is not
            // mistaken for a storage problem.
            sentences += "Saved profile matches, but what 777tv sends differs: ${result.wireMismatches.joinToString(", ")}."
    }
    if (result.wireExtras.isNotEmpty())
        sentences += "Also sending ${result.wireExtras.joinToString(", ")} saved earlier."
    return sentences.joinToString(" ")
}

/**
 * The plain-language verdict for the opt-in Verify sign-in: [error]
 * null means the portal accepted the mirrored identity. Auth-class
 * outcomes are reported, never acted on — Verify is a diagnostic,
 * not an operation, so nothing here feeds the failover ladder.
 */
fun stbEmuVerifyOutcomeText(error: Exception?): String = when (error) {
    null -> "Connected — the portal accepted this device identity."
    // Subclass first: a profile rejection is the most specific verdict.
    is PortalProfileRejectedException -> "The portal rejected this account or device."
    is PortalDeniedException -> "The portal denied access for this account or device."
    is PortalAuthFailedException -> "Portal authorization failed — the portal did not accept this sign-in."
    is HttpFailure -> if (error.status == 429)
        "The portal is rate-limiting sign-ins. Wait a bit and try again."
    else "The portal answered with an error. Try again."
    is SocketTimeoutException -> "The portal took too long to answer. Try again."
    // Plain-language messages ("No Stalker API was found…", username
    // and password required, …) pass through — but never the raw
    // portal-reply snippet the invalid-response errors append: the
    // report names fields only, and an echoing portal body could
    // carry imported identity values back into it.
    is UserMessage -> error.message.orEmpty()
        .substringBefore(REPLY_SNIPPET_MARKER).trim()
        .ifBlank { "Couldn't verify this profile. Try again." }
    else -> "Couldn't reach the portal. Check the connection and try again."
}

/** Where one report entry's opt-in Verify stands. */
sealed interface StbEmuVerifyState {
    data object NotRun : StbEmuVerifyState
    data object Running : StbEmuVerifyState
    data class Done(val message: String) : StbEmuVerifyState
}

/** One imported/updated profile's consistency verdict plus its Verify state. */
data class StbEmuReportEntry(
    val profileId: String,
    val name: String,
    val verdict: String,
    val verify: StbEmuVerifyState = StbEmuVerifyState.NotRun,
)

/**
 * The Import Report's consistency section. [id] distinguishes a new
 * import's report from verify-state updates to the same report, so
 * the screen rebuilds rows only for a new report and mutates entry
 * views in place otherwise (D-pad focus is never stolen mid-check).
 */
data class StbEmuImportReport(val id: String, val entries: List<StbEmuReportEntry>)

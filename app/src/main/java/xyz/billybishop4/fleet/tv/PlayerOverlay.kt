package xyz.billybishop4.fleet.tv

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Pure display formatting for the player overlay (Nuvio restyle).
 * Kept out of the views so the formatting is pinned by pure-JVM tests.
 */

/** Wall-clock time of [nowMs], e.g. "11:48 PM". */
internal fun clockText(nowMs: Long): String =
    SimpleDateFormat("h:mm a", Locale.US).format(Date(nowMs))

/**
 * "Ends at h:mm a" for a playback position: now plus the remaining time.
 * Null when the duration is unknown ([durationMs] <= 0) — the line is
 * hidden rather than guessed.
 */
internal fun endsAtText(nowMs: Long, positionMs: Long, durationMs: Long): String? {
    if (durationMs <= 0) return null
    return "Ends at " + clockText(nowMs + (durationMs - positionMs))
}

/** One elapsed/total readout, e.g. "9:14 / 58:17". */
internal fun formatElapsedTotal(positionMs: Long, durationMs: Long): String =
    "${formatOverlayTime(positionMs)} / ${formatOverlayTime(durationMs)}"

private fun formatOverlayTime(ms: Long): String {
    val seconds = ms.coerceAtLeast(0) / 1000
    fun two(value: Long) = if (value < 10) "0$value" else value.toString()
    return if (seconds >= 3600) "${seconds / 3600}:${two(seconds / 60 % 60)}:${two(seconds % 60)}"
    else "${seconds / 60}:${two(seconds % 60)}"
}

/**
 * Episode line under the title, e.g. "S4 E8 • It's Done". Display-only:
 * [Episode.label] keeps its own format for the other surfaces using it.
 * Null for a movie (no episode) so no second line is shown.
 */
internal fun episodeLine(episode: Episode?): String? {
    if (episode == null) return null
    val base = "S${episode.season} E${episode.number}"
    return if (episode.name.isBlank()) base else "$base • ${episode.name}"
}

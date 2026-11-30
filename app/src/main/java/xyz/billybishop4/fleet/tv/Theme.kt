package xyz.billybishop4.fleet.tv

/**
 * Role-based color tokens for the selectable app skins. Views resolve
 * colors through these roles (via the NativeUi getters and helpers), so
 * a skin is only a different set of values — never different layout or
 * behavior. The Default skin pins the exact colors the app shipped
 * with; TiviMate follows the approved 777tv-minimal-ui study (near-black
 * navy, solid white focus pill with dark text, #2F80ED accent).
 */
internal data class AppTheme(
    val background: Int,
    val panel: Int,
    val raised: Int,
    val selectedFill: Int,
    val muted: Int,
    val text: Int,
    val focusFill: Int,
    val focusFillRow: Int,
    val channelFocusFill: Int,
    val pressedFill: Int,
    val focusStroke: Int,
    val focusText: Int,
    val focusMuted: Int,
    val prominentFill: Int,
    val prominentText: Int,
    val seekProgress: Int,
    val focusRing: Int,
) {
    companion object {
        val Default = AppTheme(
            background = 0xFF080808.toInt(),
            panel = 0xFF171717.toInt(),
            raised = 0xFF29292C.toInt(),
            selectedFill = 0xFF29292C.toInt(),
            muted = 0xFFAAAAAF.toInt(),
            text = 0xFFFFFFFF.toInt(),
            focusFill = 0xFF3A3A3D.toInt(),
            focusFillRow = 0xFF29292C.toInt(),
            channelFocusFill = 0xFF39393C.toInt(),
            pressedFill = 0xFF48484A.toInt(),
            focusStroke = 0xFFFFFFFF.toInt(),
            focusText = 0xFFFFFFFF.toInt(),
            focusMuted = 0xFFAAAAAF.toInt(),
            prominentFill = 0xFFF3F3F6.toInt(),
            prominentText = 0xFF080808.toInt(),
            seekProgress = 0xFFFFFFFF.toInt(),
            focusRing = 0xFFFFD600.toInt(),
        )
        val TiviMate = AppTheme(
            background = 0xFF0B0F14.toInt(),
            panel = 0xFF1D232D.toInt(),
            raised = 0xFF252C38.toInt(),
            selectedFill = 0xFF2A303C.toInt(),
            muted = 0xFF98A2B3.toInt(),
            text = 0xFFFFFFFF.toInt(),
            focusFill = 0xFFFFFFFF.toInt(),
            focusFillRow = 0xFFFFFFFF.toInt(),
            channelFocusFill = 0xFFFFFFFF.toInt(),
            pressedFill = 0xFFD9E0E8.toInt(),
            focusStroke = 0xFFFFFFFF.toInt(),
            focusText = 0xFF0B0F14.toInt(),
            focusMuted = 0xFF4A5560.toInt(),
            prominentFill = 0xFF2F80ED.toInt(),
            prominentText = 0xFFFFFFFF.toInt(),
            seekProgress = 0xFF2F80ED.toInt(),
            focusRing = 0xFF2F80ED.toInt(),
        )
    }
}

/** Resolves a stored theme name; anything unknown falls back to Default. */
internal fun appThemeFor(name: String): AppTheme = when (name) {
    "TiviMate" -> AppTheme.TiviMate
    else -> AppTheme.Default
}

/** The process-wide active theme, applied by FleetModel whenever preferences are stored or loaded. */
internal object ThemeState {
    @Volatile var current: AppTheme = AppTheme.Default
}

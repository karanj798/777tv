package xyz.billybishop4.fleet.tv

/**
 * Role-based tokens for the selectable app skins: colors plus the
 * geometry/type scale of the reskin. Views resolve both through
 * these roles (via the NativeUi getters and helpers), so a skin is
 * only a different set of values — never different code paths. The
 * Default skin pins the exact colors AND geometry the app shipped
 * with; TiviMate follows the approved target board
 * (777tv-tivimate-target-skin): near-black navy, capsule white
 * focus pill with dark text and breathing room, separated rounded
 * rows, #2F80ED accent, stepped-up type.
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
    // Shape/type tokens (reskin). Default = today's exact values at
    // the consuming sites, pinned by ThemeTest.
    /** Corner radius of the focused/pressed fill (buttons, rows, channel rows). 999 = capsule. */
    val focusRadiusDp: Int,
    /** Corner radius of resting/selected fills and field inputs. */
    val rowRadiusDp: Int,
    /** Corner radius of poster/card artwork. */
    val cardRadiusDp: Int,
    /** Corner radius of dialog windows and panel surfaces. */
    val panelRadiusDp: Int,
    /** Corner radius of the player icon buttons' focused fill. 999 = capsule. */
    val controlRadiusDp: Int,
    /** Bottom gap under channel rows and category/group buttons. */
    val rowGapDp: Int,
    /** Bottom/side gap under VOD list rows and poster cards. */
    val listGapDp: Int,
    /** Screen heading size (heading()). */
    val screenTitleSp: Float,
    /** Primary text size of channel rows and setting rows. */
    val rowTitleSp: Float,
    /** Primary text size of VOD browse rows. */
    val vodRowTitleSp: Float,
    /** Stroke width of the focused poster ring. */
    val posterRingDp: Int,
    /** Static scale of the focused poster image (a state, never animated). */
    val posterFocusScale: Float,
    /** Focused poster label goes bold white; resting label muted. */
    val posterFocusEmphasis: Boolean,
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
            focusRadiusDp = 16,
            rowRadiusDp = 16,
            cardRadiusDp = 16,
            panelRadiusDp = 16,
            controlRadiusDp = 12,
            rowGapDp = 3,
            listGapDp = 6,
            screenTitleSp = 25f,
            rowTitleSp = 14f,
            vodRowTitleSp = 17f,
            posterRingDp = 2,
            posterFocusScale = 1f,
            posterFocusEmphasis = false,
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
            focusRadiusDp = 999,
            rowRadiusDp = 14,
            cardRadiusDp = 16,
            panelRadiusDp = 18,
            controlRadiusDp = 999,
            rowGapDp = 8,
            listGapDp = 8,
            screenTitleSp = 28f,
            rowTitleSp = 19f,
            vodRowTitleSp = 19f,
            posterRingDp = 4,
            posterFocusScale = 1.06f,
            posterFocusEmphasis = true,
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

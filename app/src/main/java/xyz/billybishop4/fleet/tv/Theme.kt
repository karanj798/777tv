package xyz.billybishop4.fleet.tv

/**
 * Role-based design tokens for the app's single shipped look:
 * colors plus geometry/type scale. Views resolve both through
 * these roles (via the NativeUi getters and helpers), never through
 * hard-coded values at call sites. Every value here pins the exact
 * colors AND geometry the app shipped with before the selectable-
 * skins experiment; that experiment was removed at the owner's
 * request (2026-11-29), and ThemeTest pins these values so the look
 * cannot drift accidentally.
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
    // Shape/type tokens. Values are the shipped geometry at the
    // consuming sites, pinned by ThemeTest.
    /** Corner radius of the focused/pressed fill (buttons, rows, channel rows). */
    val focusRadiusDp: Int,
    /** Corner radius of resting/selected fills and field inputs. */
    val rowRadiusDp: Int,
    /** Corner radius of poster/card artwork. */
    val cardRadiusDp: Int,
    /** Corner radius of dialog windows and panel surfaces. */
    val panelRadiusDp: Int,
    /** Corner radius of the player icon buttons' focused fill. */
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
        )
    }
}

/** The process-wide design tokens: the single shipped look, constant for the process lifetime. */
internal object ThemeState {
    val current: AppTheme = AppTheme.Default
}

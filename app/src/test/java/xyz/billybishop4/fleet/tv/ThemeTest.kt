package xyz.billybishop4.fleet.tv

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * Selectable themes (Default + TiviMate): the persisted preference
 * (default, round-trip, whitelist decode), the token pins for both
 * skins — Default must equal the colors the app shipped with, so it
 * cannot drift accidentally — the name fallback, and the NativeUi
 * getters following ThemeState. Pure values only; no Android runtime.
 */
class ThemeTest {
    @Test fun `default theme is Default`() {
        assertEquals("Default", Preferences().theme)
    }

    @Test fun `tiviMate theme round trips through json`() {
        val stored = Preferences(theme = "TiviMate")
        assertEquals("TiviMate", stored.json().getString("theme"))
        val decoded = Preferences.decode(stored.json())
        assertEquals("TiviMate", decoded.theme)
        assertEquals(stored, decoded)
        val back = Preferences.decode(Preferences(theme = "Default").json())
        assertEquals("Default", back.theme)
    }

    @Test fun `json without the theme key decodes to Default`() {
        val stored = Preferences(theme = "TiviMate").json().apply { remove("theme") }
        assertEquals("Default", Preferences.decode(stored).theme)
        assertEquals("Default", Preferences.decode(JSONObject()).theme)
    }

    @Test fun `unknown theme value decodes to Default`() {
        val stored = Preferences().json().apply { put("theme", "Midnight") }
        assertEquals("Default", Preferences.decode(stored).theme)
    }

    @Test fun `default tokens pin the shipped colors`() {
        val t = AppTheme.Default
        assertEquals(0xFF080808.toInt(), t.background)
        assertEquals(0xFF171717.toInt(), t.panel)
        assertEquals(0xFF29292C.toInt(), t.raised)
        assertEquals(0xFF29292C.toInt(), t.selectedFill)
        assertEquals(0xFFAAAAAF.toInt(), t.muted)
        assertEquals(0xFFFFFFFF.toInt(), t.text)
        assertEquals(0xFF3A3A3D.toInt(), t.focusFill)
        assertEquals(0xFF29292C.toInt(), t.focusFillRow)
        assertEquals(0xFF39393C.toInt(), t.channelFocusFill)
        assertEquals(0xFF48484A.toInt(), t.pressedFill)
        assertEquals(0xFFFFFFFF.toInt(), t.focusStroke)
        assertEquals(0xFFFFFFFF.toInt(), t.focusText)
        assertEquals(0xFFAAAAAF.toInt(), t.focusMuted)
        assertEquals(0xFFF3F3F6.toInt(), t.prominentFill)
        assertEquals(0xFF080808.toInt(), t.prominentText)
        assertEquals(0xFFFFFFFF.toInt(), t.seekProgress)
        assertEquals(0xFFFFD600.toInt(), t.focusRing)
    }

    @Test fun `tiviMate tokens pin the study colors`() {
        val t = AppTheme.TiviMate
        assertEquals(0xFF0B0F14.toInt(), t.background)
        assertEquals(0xFF1D232D.toInt(), t.panel)
        assertEquals(0xFF252C38.toInt(), t.raised)
        assertEquals(0xFF2A303C.toInt(), t.selectedFill)
        assertEquals(0xFF98A2B3.toInt(), t.muted)
        assertEquals(0xFFFFFFFF.toInt(), t.text)
        assertEquals(0xFFFFFFFF.toInt(), t.focusFill)
        assertEquals(0xFFFFFFFF.toInt(), t.focusFillRow)
        assertEquals(0xFFFFFFFF.toInt(), t.channelFocusFill)
        assertEquals(0xFFD9E0E8.toInt(), t.pressedFill)
        assertEquals(0xFFFFFFFF.toInt(), t.focusStroke)
        assertEquals(0xFF0B0F14.toInt(), t.focusText)
        assertEquals(0xFF4A5560.toInt(), t.focusMuted)
        assertEquals(0xFF2F80ED.toInt(), t.prominentFill)
        assertEquals(0xFFFFFFFF.toInt(), t.prominentText)
        assertEquals(0xFF2F80ED.toInt(), t.seekProgress)
        assertEquals(0xFF2F80ED.toInt(), t.focusRing)
    }

    @Test fun `default shape tokens pin the shipped geometry`() {
        val t = AppTheme.Default
        assertEquals(16, t.focusRadiusDp)
        assertEquals(16, t.rowRadiusDp)
        assertEquals(16, t.cardRadiusDp)
        assertEquals(16, t.panelRadiusDp)
        assertEquals(12, t.controlRadiusDp)
        assertEquals(3, t.rowGapDp)
        assertEquals(6, t.listGapDp)
        assertEquals(25f, t.screenTitleSp)
        assertEquals(14f, t.rowTitleSp)
        assertEquals(17f, t.vodRowTitleSp)
        assertEquals(2, t.posterRingDp)
        assertEquals(1f, t.posterFocusScale)
        assertEquals(false, t.posterFocusEmphasis)
    }

    @Test fun `tiviMate shape tokens pin the target board spec`() {
        val t = AppTheme.TiviMate
        assertEquals(999, t.focusRadiusDp)
        assertEquals(14, t.rowRadiusDp)
        assertEquals(16, t.cardRadiusDp)
        assertEquals(18, t.panelRadiusDp)
        assertEquals(999, t.controlRadiusDp)
        assertEquals(8, t.rowGapDp)
        assertEquals(8, t.listGapDp)
        assertEquals(28f, t.screenTitleSp)
        assertEquals(19f, t.rowTitleSp)
        assertEquals(19f, t.vodRowTitleSp)
        assertEquals(4, t.posterRingDp)
        assertEquals(1.06f, t.posterFocusScale)
        assertEquals(true, t.posterFocusEmphasis)
    }

    @Test fun `appThemeFor resolves names and falls back to Default`() {
        assertSame(AppTheme.Default, appThemeFor("Default"))
        assertSame(AppTheme.TiviMate, appThemeFor("TiviMate"))
        assertSame(AppTheme.Default, appThemeFor("Midnight"))
        assertSame(AppTheme.Default, appThemeFor(""))
    }

    @Test fun `theme state flip is reflected by the native ui getters`() {
        val previous = ThemeState.current
        try {
            ThemeState.current = AppTheme.Default
            assertEquals(AppTheme.Default.background, INK)
            assertEquals(AppTheme.Default.panel, PANEL)
            assertEquals(AppTheme.Default.raised, RAISED)
            assertEquals(AppTheme.Default.muted, MUTED)
            ThemeState.current = AppTheme.TiviMate
            assertEquals(AppTheme.TiviMate.background, INK)
            assertEquals(AppTheme.TiviMate.panel, PANEL)
            assertEquals(AppTheme.TiviMate.raised, RAISED)
            assertEquals(AppTheme.TiviMate.muted, MUTED)
        } finally {
            ThemeState.current = previous
        }
    }
}

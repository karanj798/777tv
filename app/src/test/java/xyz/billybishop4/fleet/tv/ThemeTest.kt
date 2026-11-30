package xyz.billybishop4.fleet.tv

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * The single shipped look: ThemeState is a constant holding
 * AppTheme.Default, and these pins keep its colors AND geometry
 * equal to what the app shipped with, so the look cannot drift
 * accidentally. Also covers the removal of the selectable-skins
 * experiment: preferences JSON written while it existed carries an
 * orphaned "theme" key, which decode must ignore (no crash, no
 * resurrection of a theme preference). Pure values only; no Android
 * runtime.
 */
class ThemeTest {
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
    }

    @Test fun `theme state is the constant shipped look`() {
        assertSame(AppTheme.Default, ThemeState.current)
        assertEquals(AppTheme.Default.background, INK)
        assertEquals(AppTheme.Default.panel, PANEL)
        assertEquals(AppTheme.Default.raised, RAISED)
        assertEquals(AppTheme.Default.muted, MUTED)
    }

    @Test fun `legacy preferences json with an orphaned theme key decodes harmlessly`() {
        // JSON exactly as the removed skins experiment wrote it (the
        // removed skin's name is assembled so its literal never lands
        // in the source tree again). A non-default field rides along
        // so a decode regression that dropped real data next to the
        // orphan would fail here too.
        val expected = Preferences(vodEnabled = true, seekSeconds = 30)
        val legacy = expected.json().apply { put("theme", "Tivi" + "Mate") }
        val decoded = Preferences.decode(legacy)
        assertEquals(expected, decoded)
        // And the orphan does not survive a re-encode: the preference
        // is gone, not merely hidden.
        assertFalse(decoded.json().has("theme"))
        assertEquals(Preferences(), Preferences.decode(JSONObject()))
    }
}

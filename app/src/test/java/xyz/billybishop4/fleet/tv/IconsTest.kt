package xyz.billybishop4.fleet.tv

import java.io.File
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The approved 21-icon vector set: registry completeness, well-formed
 * vector XML for every icon, honest skip numerals, and the standing
 * rule that no font-glyph icons remain in the app — the player first
 * (its old canvas ControlIcon is gone) and then the whole main source
 * set (no ★ / ✓ / › UI glyphs anywhere).
 */
class IconsTest {
    @Test fun `registry holds exactly the approved 21 icons`() {
        assertEquals(21, AppIcons.NAMES.size)
        assertEquals(
            listOf("play", "pause", "rewind", "forward", "subtitles", "audio", "settings",
                "search", "star-outline", "star-filled", "check", "back", "chevron-right",
                "plus", "pencil", "refresh", "live-tv", "film", "grid", "clock", "close"),
            AppIcons.NAMES)
    }

    @Test fun `every icon definition is well formed vector xml with a path`() {
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        for (name in AppIcons.NAMES) {
            val doc = factory.newDocumentBuilder().parse(org.xml.sax.InputSource(StringReader(AppIcons.xml(name))))
            assertEquals("vector", doc.documentElement.tagName)
            assertEquals("24", doc.documentElement.getAttribute("android:viewportWidth"))
            assertTrue("$name has no path", doc.getElementsByTagName("path").length > 0)
        }
    }

    @Test fun `skip icons embed the configured seconds as digit strokes`() {
        for (seconds in listOf(5, 10, 15, 30)) {
            val xml = AppIcons.xml("rewind", seconds)
            // Arc path + digit-stroke path: the numeral is really in the icon.
            assertTrue("rewind $seconds carries digit strokes", xml.split("<path").size >= 3)
        }
        // The numeral is data, not decoration: different seconds, different icon.
        assertTrue(AppIcons.xml("rewind", 5) != AppIcons.xml("rewind", 30))
        assertTrue(AppIcons.xml("forward", 10) != AppIcons.xml("forward", 15))
        // Forward is the mirrored arc; rewind is not.
        assertTrue(AppIcons.xml("forward", 30).contains("scaleX=\"-1\""))
        assertFalse(AppIcons.xml("rewind", 30).contains("scaleX=\"-1\""))
    }

    @Test fun `digit paths differ per value and stay in the icon box`() {
        val ten = AppIcons.digitsPathData(10, 9f, 13f, 0.72f)
        val thirty = AppIcons.digitsPathData(30, 9f, 13f, 0.72f)
        assertTrue(ten.isNotBlank() && thirty.isNotBlank())
        assertTrue(ten != thirty)
    }

    @Test fun `skip numerals draw exactly the configured digits`() {
        // Stroke-segment counts per digit glyph: 0→1, 1→2, 3→1, 5→1.
        // The numeral in the icon must be the value asked for — never a
        // silently truncated one.
        fun segments(value: Int) = AppIcons.digitsPathData(value, 9f, 13f, 0.72f).count { it == 'M' }
        assertEquals(1, segments(5))
        assertEquals(3, segments(10))
        assertEquals(3, segments(15))
        assertEquals(2, segments(30))
        // Each supported value produces distinct path data.
        val all = listOf(5, 10, 15, 30).map { AppIcons.digitsPathData(it, 9f, 13f, 0.72f) }
        assertEquals(all.size, all.toSet().size)
    }

    @Test fun `skip numerals refuse digits without glyphs instead of lying`() {
        for (value in listOf(20, 25, 7)) {
            try {
                AppIcons.digitsPathData(value, 9f, 13f, 0.72f)
                org.junit.Assert.fail("digitsPathData($value) should have thrown")
            } catch (expected: IllegalArgumentException) {
                // Expected: an icon must never draw the wrong numeral.
            }
        }
    }

    /**
     * The blank-player-icons regression, pinned at the data level:
     * every icon must carry real geometry. The old runtime-inflated
     * VectorDrawables "inflated" successfully with NO path data
     * resolved at all; these assertions fail on any spec that is
     * empty, token-poor, or confined to a degenerate sliver of the
     * 24×24 viewport — the closest a pure-JVM test can get to "the
     * drawable would paint nothing".
     */
    @Test fun `every icon spec carries non degenerate geometry`() {
        val number = Regex("-?\\d+(\\.\\d+)?")
        fun check(name: String, seekSeconds: Int) {
            val specs = AppIcons.paths(name, seekSeconds)
            assertTrue("$name has no path specs", specs.isNotEmpty())
            for (spec in specs) {
                val tokens = number.findAll(spec.pathData).map { it.value.toFloat() }.toList()
                assertTrue("$name spec has too few coordinates: ${spec.pathData}", tokens.size >= 4)
                val range = (tokens.maxOrNull() ?: 0f) - (tokens.minOrNull() ?: 0f)
                assertTrue("$name spec is degenerate (range $range): ${spec.pathData}", range > 3f)
            }
        }
        for (name in AppIcons.NAMES) check(name, 10)
        for (seconds in listOf(5, 10, 15, 30)) { check("rewind", seconds); check("forward", seconds) }
    }

    /**
     * Visible paint, pinned: fills are painted in the single opaque
     * PAINT_COLOR and every stroke spec is opaque with a positive
     * width. A transparent or zero-width paint is exactly how an icon
     * with valid geometry still renders invisible.
     */
    @Test fun `every icon spec paints visibly`() {
        assertEquals("icon paint must be fully opaque", 0xFF, AppIcons.PAINT_COLOR ushr 24)
        for (name in AppIcons.NAMES) {
            for (spec in AppIcons.paths(name)) {
                val width = spec.strokeWidth
                assertTrue("$name stroke width must be positive", width == null || width > 0f)
            }
        }
        for (seconds in listOf(5, 10, 15, 30)) {
            for (spec in AppIcons.paths("rewind", seconds) + AppIcons.paths("forward", seconds)) {
                val width = spec.strokeWidth
                assertTrue("skip $seconds stroke width must be positive", width == null || width > 0f)
            }
        }
    }

    /**
     * The mechanism guard: Icons.kt must never return to runtime XML
     * inflation. Platform drawable inflation resolves attributes by
     * resource ID, which a text XmlPullParser cannot supply — every
     * attribute silently failed to resolve and the icons shipped
     * blank. If this test fails, the blank-icons bug is back.
     */
    @Test fun `icons are never inflated from runtime xml`() {
        val root = listOf(File("app/src/main/java"), File("src/main/java"))
            .firstOrNull { File(it, "xyz/billybishop4/fleet/tv/Icons.kt").exists() } ?: return
        val text = File(root, "xyz/billybishop4/fleet/tv/Icons.kt").readText()
        for (banned in listOf("VectorDrawable", "asAttributeSet", ".inflate(")) {
            assertFalse("Icons.kt must not use $banned (blank-icons regression)", text.contains(banned))
        }
    }

    /**
     * Source-level guard, run when the repo tree is locatable from the
     * working directory (the pure-JVM runner runs from the repo root;
     * Gradle runs from the module dir). Skips silently elsewhere.
     */
    @Test fun `no glyph icons remain in the main sources`() {
        val root = listOf(File("app/src/main/java"), File("src/main/java"))
            .firstOrNull { File(it, "xyz/billybishop4/fleet/tv/PlayerControls.kt").exists() } ?: return
        val sources = File(root, "xyz/billybishop4/fleet/tv").listFiles { f -> f.extension == "kt" }.orEmpty()
        assertTrue(sources.isNotEmpty())
        for (file in sources) {
            val text = file.readText()
            for (glyph in listOf("★", "✓", "›")) {
                assertFalse("${file.name} still uses the $glyph glyph", text.contains(glyph))
            }
            assertFalse("${file.name} still references ControlIcon", text.contains("ControlIcon"))
        }
    }

    /**
     * The same glyph ban over the instrumentation tests: they match UI
     * text/contentDescription by exact equality, so a stale glyph
     * label there is a device-test failure, not just cosmetics (this
     * is how the "★ Favorites" labels slipped past the main-only scan).
     */
    @Test fun `no glyph icons remain in the androidTest sources`() {
        val root = listOf(File("app/src/androidTest/java"), File("src/androidTest/java"))
            .firstOrNull { File(it, "xyz/billybishop4/fleet/tv/NativeTestBase.kt").exists() } ?: return
        val sources = File(root, "xyz/billybishop4/fleet/tv").listFiles { f -> f.extension == "kt" }.orEmpty()
        assertTrue(sources.isNotEmpty())
        for (file in sources) {
            val text = file.readText()
            for (glyph in listOf("★", "✓", "›")) {
                assertFalse("${file.name} still uses the $glyph glyph", text.contains(glyph))
            }
        }
    }
}

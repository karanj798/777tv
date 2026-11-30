package xyz.billybishop4.fleet.tv

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The player icon drawing contract (Karan's "pixelated af" report,
 * 2026-11-29): player icon paths must be drawn at the exact bounds
 * they are displayed at, with anti-aliased paints — the model
 * NuvioTV's Compose player uses (vector paths drawn at the laid-out
 * size; its bitmap-route SVG painters rasterize at targetSize in px).
 *
 * The pure-JVM harness cannot rasterize, so these are source-level
 * pins on the load-bearing facts, in the style of IconsTest's
 * source guard:
 *  - BOTH player ImageViews hand IconDrawable its display bounds
 *    (FIT_XY), never intrinsic-size bounds plus a scale matrix
 *    (FIT_CENTER) — pinned per host, because deleting one host's
 *    assignment would silently restore ImageView's FIT_CENTER
 *    default;
 *  - the geometry that makes FIT_XY non-distorting stays square:
 *    the buttons' layout sizes and their uniform padding insets;
 *  - IconDrawable's fill and stroke paints are anti-aliased;
 *  - Icons.kt holds no fixed-size bitmap raster that could be
 *    upscaled (no createBitmap / BitmapFactory in the icon path),
 *    and IconDrawable still scales its paths to the current bounds.
 * On-device sharpness itself stays a TV check, as with every icon
 * change on this pipeline.
 */
class IconRasterizationTest {

    private fun sourceRoot(): File? = listOf(File("app/src/main/java"), File("src/main/java"))
        .firstOrNull { File(it, "xyz/billybishop4/fleet/tv/PlayerControls.kt").exists() }

    private fun source(name: String): String? {
        val root = sourceRoot() ?: return null
        return File(root, "xyz/billybishop4/fleet/tv/$name").readText()
    }

    @Test fun `player icon hosts give the drawable its display bounds`() {
        val controls = source("PlayerControls.kt") ?: return
        assertFalse(
            "FIT_CENTER hands IconDrawable its 24dp intrinsic bounds and matrix-scales it",
            controls.contains("ScaleType.FIT_CENTER"))
        // Per host, not just present somewhere: the play button and the
        // row-button builder must EACH assign FIT_XY — dropping one
        // assignment restores ImageView's FIT_CENTER default silently.
        assertEquals(
            "both player icon hosts must assign FIT_XY",
            2, controls.split("ScaleType.FIT_XY").size - 1)
    }

    @Test fun `player icon content rects stay square`() {
        val controls = source("PlayerControls.kt") ?: return
        // FIT_XY is only non-distorting because each host's content
        // rect is square: square layout size + uniform padding inset.
        assertTrue("play button layout size", controls.contains("a.dp(60), a.dp(60)"))
        assertTrue("row button layout size", controls.contains("a.dp(48), a.dp(48)"))
        assertTrue("play button uniform inset", controls.contains("val inset = a.dp(16)"))
        assertTrue("row button uniform inset", controls.contains("val inset = a.dp(9)"))
        // The inset VALUES alone don't keep the rect square — the
        // padding must also be APPLIED uniformly on both hosts.
        assertEquals(
            "both hosts must apply the inset uniformly",
            2, controls.split("setPadding(inset, inset, inset, inset)").size - 1)
    }

    @Test fun `icon paints are anti-aliased`() {
        val icons = source("Icons.kt") ?: return
        // Both IconDrawable paints (fill and stroke) must be built
        // with the anti-alias flag; counted loosely so equivalent
        // formatting survives, strictly enough that dropping the flag
        // from either paint fails.
        assertTrue("fill and stroke paints must both be anti-aliased",
            icons.split("ANTI_ALIAS_FLAG").size - 1 >= 2)
    }

    @Test fun `no fixed-size bitmap raster in the icon path`() {
        val icons = source("Icons.kt") ?: return
        assertFalse("a bitmap cache would be upscaled; paths must draw at bounds",
            icons.contains("createBitmap"))
        assertFalse(icons.contains("BitmapFactory"))
    }

    @Test fun `icon drawable scales paths to its current bounds on draw`() {
        val icons = source("Icons.kt") ?: return
        assertTrue("IconDrawable.draw must scale the 24-unit viewport to its bounds",
            icons.contains("canvas.scale(b.width() / 24f, b.height() / 24f)"))
    }
}

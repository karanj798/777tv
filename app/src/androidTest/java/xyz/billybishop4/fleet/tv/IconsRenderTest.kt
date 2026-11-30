package xyz.billybishop4.fleet.tv

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * On-device proof that the programmatic icons actually render: every
 * approved icon (and the skip icons at each supported seek-seconds
 * value) is drawn to a bitmap and must produce non-transparent
 * pixels — with a white tint, with a black tint, and with no tint at
 * all (the paint color alone). The pure-JVM IconsTest pins the spec
 * data; this test exercises IconDrawable.draw on a real Android
 * runtime, which is the path the app uses. AppIcons.drawable falls
 * back to a transparent ColorDrawable on any construction failure, so
 * a non-IconDrawable result also fails here instead of silently
 * shipping blank buttons. (This is the test whose absence let the
 * old runtime-inflated icons ship blank: it has never run on the
 * build VM, which has no emulator or device.)
 */
class IconsRenderTest : NativeTestBase() {
    private fun renderedPixels(name: String, seekSeconds: Int = 10, tint: Int?): Int = ui {
        val drawable = a.appIcon(name, seekSeconds)
        if (drawable !is IconDrawable) throw AssertionError("$name is not an IconDrawable (got ${drawable.javaClass.simpleName})")
        val size = 96
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, size, size)
        if (tint != null) drawable.setTint(tint)
        drawable.draw(canvas)
        var opaque = 0
        val pixels = IntArray(size * size)
        bitmap.getPixels(pixels, 0, size, 0, 0, size, size)
        for (pixel in pixels) if (Color.alpha(pixel) > 0) opaque++
        opaque
    }

    @Test fun `every approved icon renders visible pixels on device`() {
        for (name in AppIcons.NAMES) {
            assertTrue("$name rendered no visible pixels (white tint)", renderedPixels(name, tint = Color.WHITE) > 0)
            assertTrue("$name rendered no visible pixels (black tint)", renderedPixels(name, tint = Color.BLACK) > 0)
            assertTrue("$name rendered no visible pixels (no tint)", renderedPixels(name, tint = null) > 0)
        }
    }

    @Test fun `skip icons render at every supported seek seconds value`() {
        for (seconds in listOf(5, 10, 15, 30)) {
            assertTrue("rewind $seconds rendered no visible pixels", renderedPixels("rewind", seconds, tint = Color.WHITE) > 0)
            assertTrue("forward $seconds rendered no visible pixels", renderedPixels("forward", seconds, tint = Color.WHITE) > 0)
        }
    }
}

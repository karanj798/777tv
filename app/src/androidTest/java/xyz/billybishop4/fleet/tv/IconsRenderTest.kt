package xyz.billybishop4.fleet.tv

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.VectorDrawable
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * On-device proof that the runtime-inflated vector icons actually
 * render: every approved icon (and the skip icons at each supported
 * seek-seconds value) is drawn to a bitmap and must produce
 * non-transparent pixels. The pure-JVM IconsTest only parses the XML;
 * this test exercises VectorDrawable.inflate on a real Android
 * runtime, which is the path the app uses. AppIcons.drawable falls
 * back to a transparent ColorDrawable on any inflation failure, so a
 * non-VectorDrawable result also fails here instead of silently
 * shipping blank buttons.
 */
class IconsRenderTest : NativeTestBase() {
    private fun renderedPixels(name: String, seekSeconds: Int = 10): Int = ui {
        val drawable = a.appIcon(name, seekSeconds)
        if (drawable !is VectorDrawable) throw AssertionError("$name did not inflate as a VectorDrawable (got ${drawable.javaClass.simpleName})")
        val size = 96
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, size, size)
        drawable.setTint(Color.WHITE)
        drawable.draw(canvas)
        var opaque = 0
        val pixels = IntArray(size * size)
        bitmap.getPixels(pixels, 0, size, 0, 0, size, size)
        for (pixel in pixels) if (Color.alpha(pixel) > 0) opaque++
        opaque
    }

    @Test fun `every approved icon renders visible pixels on device`() {
        for (name in AppIcons.NAMES) {
            assertTrue("$name rendered no visible pixels", renderedPixels(name) > 0)
        }
    }

    @Test fun `skip icons render at every supported seek seconds value`() {
        for (seconds in listOf(5, 10, 15, 30)) {
            assertTrue("rewind $seconds rendered no visible pixels", renderedPixels("rewind", seconds) > 0)
            assertTrue("forward $seconds rendered no visible pixels", renderedPixels("forward", seconds) > 0)
        }
    }
}

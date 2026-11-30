package xyz.billybishop4.fleet.tv

import android.content.Context
import android.graphics.drawable.Drawable
import android.graphics.drawable.VectorDrawable
import android.util.Log
import android.util.Xml
import java.io.StringReader
import org.xmlpull.v1.XmlPullParser

/**
 * The app's icon set: the 21 icons approved with the TiviMate target
 * board, in one consistent minimal style (24×24 viewport, geometric
 * paths in the Material tradition). They are genuine
 * [VectorDrawable]s inflated at runtime from the vector XML below —
 * the manual APK pipeline cannot add compiled resources (no SDK 36 /
 * Gradle on the build VM; the shipped resources.arsc comes from the
 * reference Gradle build), and this XML is exactly what aapt2 would
 * compile, so a future Gradle build can move it to res/drawable
 * verbatim. Crisp at any size; tint per use via the drawable's tint
 * or an ImageView's imageTintList. No font glyphs anywhere.
 */
internal object AppIcons {
    /** The approved set, in board order. */
    val NAMES = listOf(
        "play", "pause", "rewind", "forward", "subtitles", "audio", "settings",
        "search", "star-outline", "star-filled", "check", "back", "chevron-right",
        "plus", "pencil", "refresh", "live-tv", "film", "grid", "clock", "close",
    )

    private const val FILL = "#FFFFFF"

    private fun fillPath(pathData: String, fillType: String? = null) =
        "<path android:fillColor=\"$FILL\"${if (fillType != null) " android:fillType=\"$fillType\"" else ""} android:pathData=\"$pathData\"/>"

    private fun strokePath(pathData: String, width: Float) =
        "<path android:fillColor=\"#00000000\" android:strokeColor=\"$FILL\" android:strokeWidth=\"$width\" android:strokeLineCap=\"round\" android:strokeLineJoin=\"round\" android:pathData=\"$pathData\"/>"

    /**
     * Stroke-digit path data for a number in a 3×5 unit box per digit,
     * laid out left to right from ([x0], [y0]) at [scale]. Pure string
     * work so the skip icons can carry the configured seek seconds
     * (5/10/15/30) instead of a fixed label.
     */
    internal fun digitsPathData(value: Int, x0: Float, y0: Float, scale: Float): String {
        val digits = mapOf(
            '0' to listOf(listOf(0.4f to 0.4f, 2.6f to 0.4f, 2.6f to 4.6f, 0.4f to 4.6f, 0.4f to 0.4f)),
            '1' to listOf(listOf(0.5f to 1.2f, 1.8f to 0.2f, 1.8f to 4.8f), listOf(0.3f to 4.8f, 2.7f to 4.8f)),
            '3' to listOf(listOf(0.3f to 0.3f, 2.7f to 0.3f, 1.4f to 2.2f, 2.7f to 2.4f, 2.7f to 4.7f, 0.3f to 4.7f)),
            '5' to listOf(listOf(2.7f to 0.3f, 0.4f to 0.3f, 0.4f to 2.1f, 2.6f to 2.1f, 2.6f to 4.7f, 0.4f to 4.7f)),
        )
        fun fmt(v: Float) = if (v == v.toLong().toFloat()) v.toLong().toString() else "%.2f".format(java.util.Locale.US, v).trimEnd('0').trimEnd('.')
        val out = StringBuilder()
        value.toString().forEachIndexed { index, ch ->
            // A numeral must never silently lose a digit: only values
            // whose digits all have glyphs may be drawn (the seek
            // preference whitelists 5/10/15/30; anything else is a bug).
            val glyph = requireNotNull(digits[ch]) { "no skip-icon digit glyph for '$ch' in $value" }
            val dx = x0 + index * 3.7f * scale
            for (line in glyph) {
                line.forEachIndexed { i, (px, py) ->
                    out.append(if (i == 0) "M" else "L").append(fmt(dx + px * scale)).append(',').append(fmt(y0 + py * scale)).append(' ')
                }
            }
        }
        return out.toString().trim()
    }

    /** Full vector XML for [name]; the skip icons embed [seekSeconds] as their numeral. */
    internal fun xml(name: String, seekSeconds: Int = 10): String {
        val body = when (name) {
            "play" -> fillPath("M8,5 L19,12 L8,19 Z")
            "pause" -> fillPath("M6,5 h4 v14 h-4 z M14,5 h4 v14 h-4 z")
            "rewind", "forward" -> {
                val arc = fillPath("M12,5 V1 L7,6 l5,5 V7 c3.31,0 6,2.69 6,6 s-2.69,6 -6,6 -6,-2.69 -6,-6 H4 c0,4.42 3.58,8 8,8 s8,-3.58 8,-8 -3.58,-8 -8,-8 z")
                val mirrored = if (name == "forward") "<group android:pivotX=\"12\" android:scaleX=\"-1\">$arc</group>" else arc
                val text = seekSeconds.toString()
                val width = text.length * 3.7f * 0.72f
                mirrored + strokePath(digitsPathData(seekSeconds, 12f - width / 2f + 0.35f, 13.1f, 0.72f), 1.05f)
            }
            "subtitles" -> strokePath("M5,6 h14 a2,2 0 0,1 2,2 v8 a2,2 0 0,1 -2,2 H5 a2,2 0 0,1 -2,-2 V8 a2,2 0 0,1 2,-2 z", 1.6f) +
                strokePath("M9.9,10.6 A2.6,2.6 0 1,0 9.9,13.4 M16.3,10.6 A2.6,2.6 0 1,0 16.3,13.4", 1.5f)
            "audio" -> fillPath("M3,9 v6 h4 l5,5 V4 L7,9 H3 z M16.5,12 c0,-1.77 -1.02,-3.29 -2.5,-4.03 v8.05 c1.48,-0.73 2.5,-2.25 2.5,-4.02 z M14,3.23 v2.06 c2.89,0.86 5,3.54 5,6.71 s-2.11,5.85 -5,6.71 v2.06 c4.01,-0.91 7,-4.49 7,-8.77 s-2.99,-7.86 -7,-8.77 z")
            "settings" -> strokePath("M12,12 m-7.2,0 a7.2,7.2 0 1,1 14.4,0 a7.2,7.2 0 1,1 -14.4,0", 2.1f) +
                strokePath("M12,1.4 L12,4.2 M12,19.8 L12,22.6 M19.8,12 L22.6,12 M1.4,12 L4.2,12 M19.5,4.5 L17.5,6.5 M6.5,17.5 L4.5,19.5 M4.5,4.5 L6.5,6.5 M17.5,17.5 L19.5,19.5", 2.1f) +
                fillPath("M12,12 m-2.6,0 a2.6,2.6 0 1,1 5.2,0 a2.6,2.6 0 1,1 -5.2,0")
            "search" -> strokePath("M4,10.5 a6.5,6.5 0 1,1 13,0 a6.5,6.5 0 1,1 -13,0 M15.8,15.8 L21,21", 2f)
            "star-filled" -> fillPath("M12,17.27 L18.18,21 l-1.64,-7.03 L22,9.24 l-7.19,-0.61 L12,2 L9.19,8.63 L2,9.24 l5.46,4.73 L5.82,21 z")
            "star-outline" -> strokePath("M12,17.27 L18.18,21 l-1.64,-7.03 L22,9.24 l-7.19,-0.61 L12,2 L9.19,8.63 L2,9.24 l5.46,4.73 L5.82,21 z", 1.5f)
            "check" -> fillPath("M9,16.17 L4.83,12 l-1.42,1.41 L9,19 L21,7 l-1.41,-1.41 z")
            "back" -> fillPath("M20,11 H7.83 l5.59,-5.59 L12,4 l-8,8 8,8 1.41,-1.41 L7.83,13 H20 v-2 z")
            "chevron-right" -> fillPath("M10,6 L8.59,7.41 L13.17,12 l-4.58,4.59 L10,18 l6,-6 z")
            "plus" -> fillPath("M19,13 h-6 v6 h-2 v-6 H5 v-2 h6 V5 h2 v6 h6 v2 z")
            "pencil" -> fillPath("M3,17.25 V21 h3.75 L17.81,9.94 l-3.75,-3.75 L3,17.25 z M20.71,7.04 c0.39,-0.39 0.39,-1.02 0,-1.41 l-2.34,-2.34 a1,1 0 0,0 -1.41,0 l-1.83,1.83 3.75,3.75 1.83,-1.83 a1,1 0 0,0 0,-1.41 z")
            "refresh" -> fillPath("M17.65,6.35 C16.2,4.9 14.21,4 12,4 c-4.42,0 -7.99,3.58 -7.99,8 s3.57,8 7.99,8 c3.73,0 6.84,-2.55 7.73,-6 h-2.08 c-0.82,2.33 -3.04,4 -5.65,4 c-3.31,0 -6,-2.69 -6,-6 s2.69,-6 6,-6 c1.66,0 3.14,0.69 4.22,1.78 L13,11 h7 V4 l-2.35,2.35 z")
            "live-tv" -> fillPath("M21,3 H3 c-1.1,0 -2,0.9 -2,2 v12 c0,1.1 0.9,2 2,2 h5 v2 h8 v-2 h5 c1.1,0 2,-0.9 2,-2 V5 c0,-1.1 -0.9,-2 -2,-2 z M10,16.5 v-7 l6,3.5 l-6,3.5 z", fillType = "evenOdd")
            "film" -> fillPath("M18,4 l2,4 h-3 l-2,-4 h-2 l2,4 h-3 l-2,-4 H8 l2,4 H7 L5,4 H4 c-1.1,0 -1.99,0.9 -1.99,2 L2,18 c0,1.1 0.9,2 2,2 h16 c1.1,0 2,-0.9 2,-2 V4 z")
            "grid" -> fillPath("M4,4 h7 v7 h-7 z M13,4 h7 v7 h-7 z M4,13 h7 v7 h-7 z M13,13 h7 v7 h-7 z")
            "clock" -> fillPath("M12,2 a10,10 0 1,1 0,20 a10,10 0 1,1 0,-20 z M12,4.5 a7.5,7.5 0 1,1 0,15 a7.5,7.5 0 1,1 0,-15 z M12.5,7 H11 v6 l5.25,3.15 0.75,-1.23 l-4.5,-2.67 z", fillType = "evenOdd")
            "close" -> fillPath("M19,6.41 L17.59,5 L12,10.59 L6.41,5 L5,6.41 L10.59,12 L5,17.59 L6.41,19 L12,13.41 L17.59,19 L19,17.59 L13.41,12 z")
            else -> fillPath("M4,4 h16 v16 h-16 z")
        }
        return "<vector xmlns:android=\"http://schemas.android.com/apk/res/android\" android:width=\"24dp\" android:height=\"24dp\" " +
            "android:viewportWidth=\"24\" android:viewportHeight=\"24\">$body</vector>"
    }

    /** Inflates [name] as a fresh VectorDrawable (drawables are stateful; never share one between views). */
    fun drawable(context: Context, name: String, seekSeconds: Int = 10): Drawable {
        return try {
            val parser = Xml.newPullParser().apply {
                setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, true)
                setInput(StringReader(xml(name, seekSeconds)))
            }
            var type = parser.eventType
            while (type != XmlPullParser.START_TAG && type != XmlPullParser.END_DOCUMENT) type = parser.next()
            VectorDrawable().apply { inflate(context.resources, parser, Xml.asAttributeSet(parser), context.theme) }
        } catch (e: Exception) {
            // An icon must never take down a screen; the definitions are
            // pinned by IconsTest, so this is a last-resort guard only.
            Log.e("AppIcons", "icon inflation failed: $name", e)
            android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT)
        }
    }
}

/** A fresh vector icon for [name], ready to tint and place. */
internal fun Context.appIcon(name: String, seekSeconds: Int = 10): Drawable = AppIcons.drawable(this, name, seekSeconds)

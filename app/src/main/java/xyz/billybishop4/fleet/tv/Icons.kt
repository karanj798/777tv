package xyz.billybishop4.fleet.tv

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.util.Log
import androidx.core.graphics.PathParser

/**
 * The app's icon set: the approved 21 icons, in one consistent
 * minimal style (24×24 viewport, geometric paths in the Material
 * tradition).
 *
 * Icons are drawn programmatically by [IconDrawable]: the path data
 * below is parsed once with [PathParser] and painted directly. They
 * are deliberately NOT platform vector drawables inflated from text
 * XML — platform drawable inflation resolves attributes by resource
 * ID, which a generic text XmlPullParser cannot supply, so every
 * attribute (viewport, pathData, colors) silently failed to resolve
 * and the icons rendered blank on device while "inflating"
 * successfully. [xml] still derives the equivalent vector XML from
 * the same specs, so a future Gradle build can move the set to
 * res/drawable verbatim. Crisp at any size; tint per use via the
 * drawable's tint. No font glyphs anywhere.
 */
internal object AppIcons {
    /** The approved set, in board order. */
    val NAMES = listOf(
        "play", "pause", "rewind", "forward", "subtitles", "audio", "settings",
        "search", "star-outline", "star-filled", "check", "back", "chevron-right",
        "plus", "pencil", "refresh", "live-tv", "film", "grid", "clock", "close",
    )

    /** The one paint color every icon path uses (fills and strokes alike). */
    const val PAINT_COLOR: Int = Color.WHITE

    private const val FILL = "#FFFFFF"

    /**
     * One path of an icon: [pathData] in the 24×24 viewport, painted
     * filled when [strokeWidth] is null and stroked (round caps/joins)
     * when it is set. [evenOdd] selects the even-odd fill rule;
     * [mirrorX] flips the path horizontally about the viewport centre
     * (the forward skip arc).
     */
    internal data class IconPath(
        val pathData: String,
        val strokeWidth: Float? = null,
        val evenOdd: Boolean = false,
        val mirrorX: Boolean = false,
    )

    private fun fill(pathData: String, evenOdd: Boolean = false, mirrorX: Boolean = false) =
        IconPath(pathData, evenOdd = evenOdd, mirrorX = mirrorX)

    private fun stroke(pathData: String, width: Float) = IconPath(pathData, strokeWidth = width)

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

    /** The path specs of [name]; the skip icons embed [seekSeconds] as their numeral. */
    internal fun paths(name: String, seekSeconds: Int = 10): List<IconPath> = when (name) {
        "play" -> listOf(fill("M8,5 L19,12 L8,19 Z"))
        "pause" -> listOf(fill("M6,5 h4 v14 h-4 z M14,5 h4 v14 h-4 z"))
        "rewind", "forward" -> {
            val arc = fill(
                "M12,5 V1 L7,6 l5,5 V7 c3.31,0 6,2.69 6,6 s-2.69,6 -6,6 -6,-2.69 -6,-6 H4 c0,4.42 3.58,8 8,8 s8,-3.58 8,-8 -3.58,-8 -8,-8 z",
                mirrorX = name == "forward")
            val text = seekSeconds.toString()
            val width = text.length * 3.7f * 0.72f
            listOf(arc, stroke(digitsPathData(seekSeconds, 12f - width / 2f + 0.35f, 13.1f, 0.72f), 1.05f))
        }
        "subtitles" -> listOf(
            stroke("M5,6 h14 a2,2 0 0,1 2,2 v8 a2,2 0 0,1 -2,2 H5 a2,2 0 0,1 -2,-2 V8 a2,2 0 0,1 2,-2 z", 1.6f),
            stroke("M11.2,10.6 A2.6,2.6 0 1,0 11.2,13.4 M17.6,10.6 A2.6,2.6 0 1,0 17.6,13.4", 1.5f))
        "audio" -> listOf(fill("M3,9 v6 h4 l5,5 V4 L7,9 H3 z M16.5,12 c0,-1.77 -1.02,-3.29 -2.5,-4.03 v8.05 c1.48,-0.73 2.5,-2.25 2.5,-4.02 z M14,3.23 v2.06 c2.89,0.86 5,3.54 5,6.71 s-2.11,5.85 -5,6.71 v2.06 c4.01,-0.91 7,-4.49 7,-8.77 s-2.99,-7.86 -7,-8.77 z"))
        "settings" -> listOf(
            stroke("M12,12 m-7.2,0 a7.2,7.2 0 1,1 14.4,0 a7.2,7.2 0 1,1 -14.4,0", 2.1f),
            stroke("M12,1.4 L12,4.2 M12,19.8 L12,22.6 M19.8,12 L22.6,12 M1.4,12 L4.2,12 M19.5,4.5 L17.5,6.5 M6.5,17.5 L4.5,19.5 M4.5,4.5 L6.5,6.5 M17.5,17.5 L19.5,19.5", 2.1f),
            fill("M12,12 m-2.6,0 a2.6,2.6 0 1,1 5.2,0 a2.6,2.6 0 1,1 -5.2,0"))
        "search" -> listOf(stroke("M4,10.5 a6.5,6.5 0 1,1 13,0 a6.5,6.5 0 1,1 -13,0 M15.8,15.8 L21,21", 2f))
        "star-filled" -> listOf(fill("M12,17.27 L18.18,21 l-1.64,-7.03 L22,9.24 l-7.19,-0.61 L12,2 L9.19,8.63 L2,9.24 l5.46,4.73 L5.82,21 z"))
        "star-outline" -> listOf(stroke("M12,17.27 L18.18,21 l-1.64,-7.03 L22,9.24 l-7.19,-0.61 L12,2 L9.19,8.63 L2,9.24 l5.46,4.73 L5.82,21 z", 1.5f))
        "check" -> listOf(fill("M9,16.17 L4.83,12 l-1.42,1.41 L9,19 L21,7 l-1.41,-1.41 z"))
        "back" -> listOf(fill("M20,11 H7.83 l5.59,-5.59 L12,4 l-8,8 8,8 1.41,-1.41 L7.83,13 H20 v-2 z"))
        "chevron-right" -> listOf(fill("M10,6 L8.59,7.41 L13.17,12 l-4.58,4.59 L10,18 l6,-6 z"))
        "plus" -> listOf(fill("M19,13 h-6 v6 h-2 v-6 H5 v-2 h6 V5 h2 v6 h6 v2 z"))
        "pencil" -> listOf(fill("M3,17.25 V21 h3.75 L17.81,9.94 l-3.75,-3.75 L3,17.25 z M20.71,7.04 c0.39,-0.39 0.39,-1.02 0,-1.41 l-2.34,-2.34 a1,1 0 0,0 -1.41,0 l-1.83,1.83 3.75,3.75 1.83,-1.83 a1,1 0 0,0 0,-1.41 z"))
        "refresh" -> listOf(fill("M17.65,6.35 C16.2,4.9 14.21,4 12,4 c-4.42,0 -7.99,3.58 -7.99,8 s3.57,8 7.99,8 c3.73,0 6.84,-2.55 7.73,-6 h-2.08 c-0.82,2.33 -3.04,4 -5.65,4 c-3.31,0 -6,-2.69 -6,-6 s2.69,-6 6,-6 c1.66,0 3.14,0.69 4.22,1.78 L13,11 h7 V4 l-2.35,2.35 z"))
        "live-tv" -> listOf(fill("M21,3 H3 c-1.1,0 -2,0.9 -2,2 v12 c0,1.1 0.9,2 2,2 h5 v2 h8 v-2 h5 c1.1,0 2,-0.9 2,-2 V5 c0,-1.1 -0.9,-2 -2,-2 z M10,16.5 v-7 l6,3.5 l-6,3.5 z", evenOdd = true))
        "film" -> listOf(fill("M18,4 l2,4 h-3 l-2,-4 h-2 l2,4 h-3 l-2,-4 H8 l2,4 H7 L5,4 H4 c-1.1,0 -1.99,0.9 -1.99,2 L2,18 c0,1.1 0.9,2 2,2 h16 c1.1,0 2,-0.9 2,-2 V4 z"))
        "grid" -> listOf(fill("M4,4 h7 v7 h-7 z M13,4 h7 v7 h-7 z M4,13 h7 v7 h-7 z M13,13 h7 v7 h-7 z"))
        "clock" -> listOf(fill("M12,2 a10,10 0 1,1 0,20 a10,10 0 1,1 0,-20 z M12,4.5 a7.5,7.5 0 1,1 0,15 a7.5,7.5 0 1,1 0,-15 z M12.5,7 H11 v6 l5.25,3.15 0.75,-1.23 l-4.5,-2.67 z", evenOdd = true))
        "close" -> listOf(fill("M19,6.41 L17.59,5 L12,10.59 L6.41,5 L5,6.41 L10.59,12 L5,17.59 L6.41,19 L12,13.41 L17.59,19 L19,17.59 L13.41,12 z"))
        else -> listOf(fill("M4,4 h16 v16 h-16 z"))
    }

    private fun fmtFloat(v: Float) = if (v == v.toLong().toFloat()) v.toLong().toString() else v.toString()

    /**
     * The vector XML equivalent of [paths], derived from the specs:
     * kept so the definitions stay aapt2-ready (a future Gradle build
     * can move them to res/drawable verbatim) and so the XML contract
     * stays testable. The app itself never inflates this at runtime.
     */
    internal fun xml(name: String, seekSeconds: Int = 10): String {
        val body = paths(name, seekSeconds).joinToString("") { spec ->
            val element = if (spec.strokeWidth != null)
                "<path android:fillColor=\"#00000000\" android:strokeColor=\"$FILL\" android:strokeWidth=\"${fmtFloat(spec.strokeWidth)}\" android:strokeLineCap=\"round\" android:strokeLineJoin=\"round\" android:pathData=\"${spec.pathData}\"/>"
            else
                "<path android:fillColor=\"$FILL\"${if (spec.evenOdd) " android:fillType=\"evenOdd\"" else ""} android:pathData=\"${spec.pathData}\"/>"
            if (spec.mirrorX) "<group android:pivotX=\"12\" android:scaleX=\"-1\">$element</group>" else element
        }
        return "<vector xmlns:android=\"http://schemas.android.com/apk/res/android\" android:width=\"24dp\" android:height=\"24dp\" " +
            "android:viewportWidth=\"24\" android:viewportHeight=\"24\">$body</vector>"
    }

    /** Parsed geometry cache, shared read-only across drawables (paths are never mutated after parsing). */
    private val parsedCache = HashMap<String, List<IconDrawable.ParsedIconPath>>()

    private fun parsed(name: String, seekSeconds: Int): List<IconDrawable.ParsedIconPath> = synchronized(parsedCache) {
        parsedCache.getOrPut("$name:$seekSeconds") {
            paths(name, seekSeconds).map { spec ->
                val path = PathParser.createPathFromPathData(spec.pathData)
                if (spec.evenOdd) path.fillType = Path.FillType.EVEN_ODD
                if (spec.mirrorX) path.transform(Matrix().apply { setScale(-1f, 1f, 12f, 0f) })
                IconDrawable.ParsedIconPath(path, spec.strokeWidth)
            }
        }
    }

    /** A fresh drawable for [name] (drawables are stateful; never share one between views). */
    fun drawable(context: Context, name: String, seekSeconds: Int = 10): Drawable {
        return try {
            val sizePx = (24f * context.resources.displayMetrics.density + 0.5f).toInt()
            IconDrawable(parsed(name, seekSeconds), sizePx)
        } catch (e: Exception) {
            // An icon must never take down a screen; the definitions are
            // pinned by IconsTest, so this is a last-resort guard only.
            Log.e("AppIcons", "icon construction failed: $name", e)
            android.graphics.drawable.ColorDrawable(Color.TRANSPARENT)
        }
    }
}

/**
 * A [Drawable] that paints [AppIcons] path geometry directly: parsed
 * [Path]s scaled from the 24×24 viewport into the drawable's bounds
 * on every draw. Tint follows the platform vector drawable's SRC_IN
 * semantics —
 * when a tint (or stateful tint list) is set, every path is painted
 * in the tint color resolved for the current state; without one, in
 * [AppIcons.PAINT_COLOR]. Alpha and color filter are honored.
 *
 * Invariant: instances are never shared between views (appIcon()
 * returns a fresh one per call site) and the class does not
 * implement mutate()/ConstantState — tint and alpha are per-instance
 * state, so a shared instance would cross-tint. Keep it that way.
 */
internal class IconDrawable(
    private val paths: List<ParsedIconPath>,
    private val intrinsicSizePx: Int,
) : Drawable() {
    /** One parsed path: [strokeWidth] null paints filled, set paints stroked. */
    internal class ParsedIconPath(val path: Path, val strokeWidth: Float?)

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private var tintList: ColorStateList? = null
    private var drawableAlpha = 255
    private var filter: ColorFilter? = null

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0 || paths.isEmpty()) return
        val base = tintList?.getColorForState(state, tintList!!.defaultColor) ?: AppIcons.PAINT_COLOR
        val color = Color.argb(
            (Color.alpha(base) * drawableAlpha + 127) / 255,
            Color.red(base), Color.green(base), Color.blue(base))
        fillPaint.color = color; fillPaint.colorFilter = filter
        strokePaint.color = color; strokePaint.colorFilter = filter
        val save = canvas.save()
        canvas.translate(b.left.toFloat(), b.top.toFloat())
        canvas.scale(b.width() / 24f, b.height() / 24f)
        for (parsed in paths) {
            val width = parsed.strokeWidth
            if (width == null) canvas.drawPath(parsed.path, fillPaint)
            else { strokePaint.strokeWidth = width; canvas.drawPath(parsed.path, strokePaint) }
        }
        canvas.restoreToCount(save)
    }

    override fun setTintList(tint: ColorStateList?) {
        if (tintList != tint) { tintList = tint; invalidateSelf() }
    }

    override fun setTint(tintColor: Int) = setTintList(ColorStateList.valueOf(tintColor))

    override fun isStateful(): Boolean = (tintList?.isStateful() == true) || super.isStateful()

    override fun onStateChange(state: IntArray): Boolean {
        if (tintList?.isStateful() == true) { invalidateSelf(); return true }
        return false
    }

    override fun setAlpha(alpha: Int) {
        if (drawableAlpha != alpha) { drawableAlpha = alpha; invalidateSelf() }
    }

    override fun getAlpha(): Int = drawableAlpha

    override fun setColorFilter(colorFilter: ColorFilter?) {
        if (filter != colorFilter) { filter = colorFilter; invalidateSelf() }
    }

    override fun getColorFilter(): ColorFilter? = filter

    @Deprecated("Drawable opacity is derived from the painted paths")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    override fun getIntrinsicWidth(): Int = intrinsicSizePx
    override fun getIntrinsicHeight(): Int = intrinsicSizePx
}

/** A fresh programmatic icon for [name], ready to tint and place. */
internal fun Context.appIcon(name: String, seekSeconds: Int = 10): Drawable = AppIcons.drawable(this, name, seekSeconds)

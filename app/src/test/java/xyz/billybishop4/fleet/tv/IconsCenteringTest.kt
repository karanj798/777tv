package xyz.billybishop4.fleet.tv

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Text-in-badge centering, pinned at the path-data level.
 *
 * The CC badge shipped with its letters drawn 1.3 viewport units left
 * of the badge's center (rect center (12, 12) vs letters center
 * (10.71, 12)) — visible on TV as "the CC is not in the box". These
 * tests compute real bounding boxes from the path specs (arcs sampled
 * via the SVG endpoint→center conversion) and assert the letterforms
 * sit centered in their badge, for the CC icon and for the skip
 * icons' numerals — the app's only text-bearing icons.
 */
class IconsCenteringTest {

    /** Axis-aligned bounding box of a path, in viewport units. */
    private data class Box(val minX: Float, val minY: Float, val maxX: Float, val maxY: Float) {
        val centerX get() = (minX + maxX) / 2f
        val centerY get() = (minY + maxY) / 2f
    }

    /**
     * Minimal path-data interpreter covering the commands the icon
     * specs use (M/L/H/V/A/Z, absolute and relative). Curves are
     * sampled densely enough that the box is accurate to ~0.001.
     */
    private fun pathBox(pathData: String): Box {
        val tokens = Regex("[A-Za-z]|-?\\d+(\\.\\d+)?").findAll(pathData).map { it.value }.toList()
        var minX = Float.POSITIVE_INFINITY; var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY; var maxY = Float.NEGATIVE_INFINITY
        fun add(x: Float, y: Float) {
            minX = min(minX, x); minY = min(minY, y); maxX = max(maxX, x); maxY = max(maxY, y)
        }
        var i = 0
        var cmd = ' '
        var cx = 0f; var cy = 0f; var sx = 0f; var sy = 0f
        fun num(): Float = tokens[i++].toFloat()
        while (i < tokens.size) {
            if (tokens[i].length == 1 && tokens[i][0].isLetter()) {
                cmd = tokens[i++][0]
                if (cmd == 'Z' || cmd == 'z') { add(sx, sy); cx = sx; cy = sy; continue }
            }
            val rel = cmd.isLowerCase()
            when (cmd.uppercaseChar()) {
                'M' -> {
                    var x = num(); var y = num()
                    if (rel) { x += cx; y += cy }
                    cx = x; cy = y; sx = x; sy = y; add(x, y)
                    cmd = if (rel) 'l' else 'L'
                }
                'L' -> {
                    var x = num(); var y = num()
                    if (rel) { x += cx; y += cy }
                    cx = x; cy = y; add(x, y)
                }
                'H' -> {
                    var x = num(); if (rel) x += cx
                    cx = x; add(cx, cy)
                }
                'V' -> {
                    var y = num(); if (rel) y += cy
                    cy = y; add(cx, cy)
                }
                'A' -> {
                    val rx0 = num(); val ry0 = num(); num() // rotation: 0 in every spec
                    val large = num() != 0f; val sweep = num() != 0f
                    var x = num(); var y = num()
                    if (rel) { x += cx; y += cy }
                    arcPoints(cx, cy, rx0, ry0, large, sweep, x, y).forEach { (px, py) -> add(px, py) }
                    cx = x; cy = y
                }
                else -> throw IllegalArgumentException("unsupported path command $cmd in $pathData")
            }
        }
        return Box(minX, minY, maxX, maxY)
    }

    /** Sampled points of an SVG arc (spec F.6.5 endpoint→center), circular case. */
    private fun arcPoints(
        x1: Float, y1: Float, rx0: Float, ry0: Float,
        large: Boolean, sweep: Boolean, x2: Float, y2: Float,
    ): List<Pair<Float, Float>> {
        var rx = rx0; var ry = ry0
        val dx = (x1 - x2) / 2f; val dy = (y1 - y2) / 2f
        val lambda = dx * dx / (rx * rx) + dy * dy / (ry * ry)
        if (lambda > 1f) { val s = sqrt(lambda); rx *= s; ry *= s }
        val num = rx * rx * ry * ry - rx * rx * dy * dy - ry * ry * dx * dx
        val den = rx * rx * dy * dy + ry * ry * dx * dx
        var co = sqrt(max(0f, num / den))
        if (large == sweep) co = -co
        val cxp = co * rx * dy / ry; val cyp = -co * ry * dx / rx
        val cx = cxp + (x1 + x2) / 2f; val cy = cyp + (y1 + y2) / 2f
        fun angle(ux: Float, uy: Float, vx: Float, vy: Float): Float {
            val dot = (ux * vx + uy * vy) / (hypot(ux, uy) * hypot(vx, vy))
            var a = acos(dot.coerceIn(-1f, 1f))
            if (ux * vy - uy * vx < 0f) a = -a
            return a
        }
        val th1 = angle(1f, 0f, (dx - cxp) / rx, (dy - cyp) / ry)
        var dth = angle((dx - cxp) / rx, (dy - cyp) / ry, (-dx - cxp) / rx, (-dy - cyp) / ry)
        val twoPi = (2 * Math.PI).toFloat()
        dth %= twoPi
        if (!sweep && dth > 0f) dth -= twoPi
        if (sweep && dth < 0f) dth += twoPi
        val steps = 720
        return (0..steps).map { k ->
            val t = th1 + dth * k / steps
            (cx + rx * kotlin.math.cos(t)) to (cy + ry * kotlin.math.sin(t))
        }
    }

    @Test fun `cc letters are centered inside the badge rect`() {
        val specs = AppIcons.paths("subtitles")
        val rect = pathBox(specs[0].pathData)
        val letters = pathBox(specs[1].pathData)
        assertTrue(
            "CC letters off-center horizontally: letters center x=${letters.centerX}, rect center x=${rect.centerX}",
            abs(letters.centerX - rect.centerX) <= 0.25f)
        assertTrue(
            "CC letters off-center vertically: letters center y=${letters.centerY}, rect center y=${rect.centerY}",
            abs(letters.centerY - rect.centerY) <= 0.25f)
    }

    @Test fun `skip numerals are centered on the icon axis`() {
        val centersY = mutableListOf<Float>()
        for (name in listOf("rewind", "forward")) {
            for (seconds in listOf(5, 10, 15, 30)) {
                val digits = AppIcons.paths(name, seconds).single { it.strokeWidth != null }
                val box = pathBox(digits.pathData)
                assertTrue(
                    "$name $seconds numeral off-axis: center x=${box.centerX}",
                    abs(box.centerX - 12f) <= 0.25f)
                centersY += box.centerY
            }
        }
        // One placement for every value: the numerals share the
        // low-center design placement inside the circular arrow, so
        // their vertical centers must agree — a drift in any single
        // value is the same class of offset bug as the CC letters.
        val spread = (centersY.maxOrNull() ?: 0f) - (centersY.minOrNull() ?: 0f)
        assertTrue("skip numeral vertical placement drifts across values: $centersY", spread <= 0.25f)
    }
}

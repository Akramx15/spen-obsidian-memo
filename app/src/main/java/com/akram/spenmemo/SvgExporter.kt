package com.akram.spenmemo

import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Pure-Kotlin vector SVG & Obsidian Markdown exporter.
 * Produces crisp, slim, theme-safe SVGs on a deep OLED card background (#0D0D10) so white
 * and bright S Pen strokes remain 100% legible in both Obsidian Dark and Light modes while
 * keeping file size compact for fast mobile loading.
 */
object SvgExporter {

    private const val CANVAS_BG_HEX = "#0D0D10"
    private const val CANVAS_BORDER_HEX = "#26262E"
    private const val PADDING_PX = 36f
    private const val MIN_CANVAS_SIZE = 120f
    internal const val MIN_POINT_DISTANCE_PX = 1.2f

    fun toSvg(strokes: List<CapturedStroke>): String {
        val nonEmpty = strokes.filter { it.points.isNotEmpty() }
        if (nonEmpty.isEmpty()) {
            return """
                <?xml version="1.0" encoding="UTF-8"?>
                <svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 200 120" width="200" height="120">
                  <rect width="100%" height="100%" rx="14" fill="$CANVAS_BG_HEX" stroke="$CANVAS_BORDER_HEX" stroke-width="1"/>
                </svg>
            """.trimIndent()
        }

        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        var maxBrush = 4f

        for (stroke in nonEmpty) {
            maxBrush = max(maxBrush, stroke.brushSizePx)
            for (pt in stroke.points) {
                if (pt.x < minX) minX = pt.x
                if (pt.y < minY) minY = pt.y
                if (pt.x > maxX) maxX = pt.x
                if (pt.y > maxY) maxY = pt.y
            }
        }

        val pad = PADDING_PX + maxBrush
        val offsetX = minX - pad
        val offsetY = minY - pad
        val width = max(MIN_CANVAS_SIZE, (maxX - minX) + pad * 2f)
        val height = max(MIN_CANVAS_SIZE, (maxY - minY) + pad * 2f)

        val sb = StringBuilder(nonEmpty.size * 192)
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        sb.append(
            String.format(
                Locale.US,
                "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 %.1f %.1f\" width=\"%.1f\" height=\"%.1f\">\n",
                width, height, width, height
            )
        )
        sb.append(
            String.format(
                Locale.US,
                "  <rect x=\"0.5\" y=\"0.5\" width=\"%.1f\" height=\"%.1f\" rx=\"14\" fill=\"%s\" stroke=\"%s\" stroke-width=\"1\"/>\n",
                width - 1f, height - 1f, CANVAS_BG_HEX, CANVAS_BORDER_HEX
            )
        )

        // Render highlighters beneath pen strokes for natural layering.
        val ordered = nonEmpty.sortedBy { if (it.toolKind == ToolKind.HIGHLIGHTER) 0 else 1 }

        for (stroke in ordered) {
            val hexColor = colorToHexRgb(stroke.colorArgb)
            val opacity = stroke.opacity.coerceIn(0.05f, 1.0f)
            val opacityAttr = if (opacity < 0.995f) {
                String.format(Locale.US, " stroke-opacity=\"%.2f\"", opacity)
            } else {
                ""
            }
            val pts = thinPoints(stroke.points, MIN_POINT_DISTANCE_PX)

            if (pts.size == 1) {
                val p = pts[0]
                val r = max(1.2f, effectiveWidth(stroke.brushSizePx, p.pressure, stroke.toolKind) / 2f)
                val fillOpacityAttr = if (opacity < 0.995f) {
                    String.format(Locale.US, " fill-opacity=\"%.2f\"", opacity)
                } else {
                    ""
                }
                sb.append(
                    String.format(
                        Locale.US,
                        "  <circle cx=\"%.1f\" cy=\"%.1f\" r=\"%.1f\" fill=\"%s\"%s/>\n",
                        p.x - offsetX, p.y - offsetY, r, hexColor, fillOpacityAttr
                    )
                )
                continue
            }

            if (stroke.toolKind == ToolKind.HIGHLIGHTER || !hasMeaningfulPressureVariance(pts)) {
                val avgPressure = pts.map { sanitizePressure(it.pressure) }.average().toFloat()
                val sw = effectiveWidth(stroke.brushSizePx, avgPressure, stroke.toolKind)
                val d = buildSmoothPath(pts, offsetX, offsetY)
                sb.append(
                    String.format(
                        Locale.US,
                        "  <path d=\"%s\" fill=\"none\" stroke=\"%s\" stroke-width=\"%.1f\"%s stroke-linecap=\"round\" stroke-linejoin=\"round\"/>\n",
                        d, hexColor, sw, opacityAttr
                    )
                )
            } else {
                // Pressure-sensitive pen: group consecutive points into quantized width buckets
                // so S Pen pressure dynamics stay crisp without blowing up SVG node count.
                sb.append(
                    String.format(
                        Locale.US,
                        "  <g fill=\"none\" stroke=\"%s\"%s stroke-linecap=\"round\" stroke-linejoin=\"round\">\n",
                        hexColor, opacityAttr
                    )
                )
                appendPressureSegments(sb, stroke, pts, offsetX, offsetY)
                sb.append("  </g>\n")
            }
        }

        sb.append("</svg>\n")
        return sb.toString()
    }

    /**
     * Skips redundant points closer than [minDistPx] to the previously retained point
     * while always preserving the start and end points of the stroke.
     */
    internal fun thinPoints(
        points: List<CapturedPoint>,
        minDistPx: Float = MIN_POINT_DISTANCE_PX
    ): List<CapturedPoint> {
        if (points.size <= 2) return points
        val minDistSq = minDistPx * minDistPx
        val result = ArrayList<CapturedPoint>(points.size / 2 + 2)
        var lastKept = points[0]
        result.add(lastKept)

        for (i in 1 until points.lastIndex) {
            val pt = points[i]
            val dx = pt.x - lastKept.x
            val dy = pt.y - lastKept.y
            if (dx * dx + dy * dy >= minDistSq) {
                result.add(pt)
                lastKept = pt
            }
        }

        val endPt = points.last()
        result.add(endPt)
        return result
    }

    fun toCompanionMarkdown(
        createdIso: String,
        svgFileName: String?,
        quickText: String
    ): String {
        val sb = StringBuilder()
        sb.append("---\n")
        sb.append("created: ").append(createdIso).append('\n')
        sb.append("source: spen-memo\n")
        sb.append("tags: [spen, quick-note]\n")
        sb.append("---\n\n")

        if (!svgFileName.isNullOrBlank()) {
            sb.append("![[").append(svgFileName).append("]]\n")
        }

        val trimmedText = quickText.trim()
        if (trimmedText.isNotEmpty()) {
            if (!svgFileName.isNullOrBlank()) {
                sb.append('\n')
            }
            sb.append(trimmedText).append('\n')
        }
        return sb.toString()
    }

    private fun appendPressureSegments(
        sb: StringBuilder,
        stroke: CapturedStroke,
        pts: List<CapturedPoint>,
        offsetX: Float,
        offsetY: Float
    ) {
        var segStart = 0
        var currentWidth = quantizeWidth(effectiveWidth(stroke.brushSizePx, pts[0].pressure, stroke.toolKind))

        for (i in 1 until pts.size) {
            val w = quantizeWidth(effectiveWidth(stroke.brushSizePx, pts[i].pressure, stroke.toolKind))
            val isLast = i == pts.lastIndex
            if (abs(w - currentWidth) >= 0.8f || isLast) {
                val slice = pts.subList(segStart, i + 1)
                if (slice.size >= 2) {
                    val d = buildSmoothPath(slice, offsetX, offsetY)
                    sb.append(
                        String.format(
                            Locale.US,
                            "    <path d=\"%s\" stroke-width=\"%.1f\"/>\n",
                            d, currentWidth
                        )
                    )
                }
                segStart = i
                currentWidth = w
            }
        }
    }

    private fun buildSmoothPath(
        pts: List<CapturedPoint>,
        offsetX: Float,
        offsetY: Float
    ): String {
        val sb = StringBuilder(pts.size * 14)
        val x0 = pts[0].x - offsetX
        val y0 = pts[0].y - offsetY
        sb.append(String.format(Locale.US, "M%.1f %.1f", x0, y0))

        if (pts.size == 2) {
            val x1 = pts[1].x - offsetX
            val y1 = pts[1].y - offsetY
            sb.append(String.format(Locale.US, " L%.1f %.1f", x1, y1))
            return sb.toString()
        }

        for (i in 1 until pts.size - 1) {
            val cx = pts[i].x - offsetX
            val cy = pts[i].y - offsetY
            val nx = pts[i + 1].x - offsetX
            val ny = pts[i + 1].y - offsetY
            val mx = (cx + nx) * 0.5f
            val my = (cy + ny) * 0.5f
            sb.append(String.format(Locale.US, " Q%.1f %.1f %.1f %.1f", cx, cy, mx, my))
        }

        val last = pts.last()
        sb.append(String.format(Locale.US, " L%.1f %.1f", last.x - offsetX, last.y - offsetY))
        return sb.toString()
    }

    private fun hasMeaningfulPressureVariance(pts: List<CapturedPoint>): Boolean {
        if (pts.size < 3) return false
        var minP = Float.POSITIVE_INFINITY
        var maxP = Float.NEGATIVE_INFINITY
        for (p in pts) {
            val sp = sanitizePressure(p.pressure)
            minP = min(minP, sp)
            maxP = max(maxP, sp)
        }
        return (maxP - minP) >= 0.08f
    }

    private fun sanitizePressure(pressure: Float): Float =
        if (pressure.isNaN() || pressure <= 0f) 0.5f else pressure.coerceIn(0.05f, 1.0f)

    private fun effectiveWidth(brushSizePx: Float, pressure: Float, toolKind: ToolKind): Float {
        val base = max(1.5f, brushSizePx)
        return when (toolKind) {
            ToolKind.HIGHLIGHTER -> base
            ToolKind.PEN -> base * (0.45f + 0.85f * sanitizePressure(pressure))
        }
    }

    private fun quantizeWidth(width: Float): Float =
        (Math.round(width * 2f) / 2f).coerceAtLeast(1.0f)

    fun colorToHexRgb(argb: Int): String =
        String.format(Locale.US, "#%06X", argb and 0x00FFFFFF)
}

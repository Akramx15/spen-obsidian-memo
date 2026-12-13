package com.akram.spenmemo

import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToLong

/**
 * Pure-Kotlin Obsidian Excalidraw v2 (.excalidraw.md) exporter.
 * Emits uncompressed `excalidraw-plugin: parsed` JSON with all required Excalidraw v2
 * base element properties, relative freedraw `points`, real S Pen `pressures`, and
 * `simulatePressure: false`.
 */
object ExcalidrawExporter {

    private const val EXCALIDRAW_SOURCE =
        "https://github.com/zsviczian/obsidian-excalidraw-plugin/releases/tag/2.0.0"

    fun toExcalidrawMarkdown(
        strokes: List<CapturedStroke>,
        quickText: String,
        createdIso: String,
        updatedEpochMillis: Long = System.currentTimeMillis()
    ): String {
        val json = toExcalidrawJson(strokes, quickText, updatedEpochMillis)
        val trimmedText = quickText.trim()

        val sb = StringBuilder(json.length + 512)
        sb.append("---\n\n")
        sb.append("excalidraw-plugin: parsed\n")
        sb.append("created: ").append(createdIso).append('\n')
        sb.append("source: spen-memo\n")
        sb.append("tags: [excalidraw, spen, quick-note]\n\n")
        sb.append("---\n")
        sb.append("==⚠  Switch to EXCALIDRAW VIEW in the MORE OPTIONS menu of this document. ⚠==\n\n")
        sb.append("# Excalidraw Data\n\n")
        sb.append("## Text Elements\n")
        if (trimmedText.isNotEmpty()) {
            val textId = stableId("text", 0, trimmedText.hashCode())
            sb.append(trimmedText).append(" ^").append(textId).append("\n\n")
        } else {
            sb.append('\n')
        }
        sb.append("%%\n")
        sb.append("## Drawing\n")
        sb.append("```json\n")
        sb.append(json).append('\n')
        sb.append("```\n")
        sb.append("%%\n")
        return sb.toString()
    }

    fun toExcalidrawJson(
        strokes: List<CapturedStroke>,
        quickText: String = "",
        updatedEpochMillis: Long = System.currentTimeMillis()
    ): String {
        val nonEmpty = strokes.filter { it.points.isNotEmpty() }

        // Normalize canvas origin nicely near (40, 40) so drawings open centered in Obsidian Excalidraw.
        var globalMinX = Float.POSITIVE_INFINITY
        var globalMinY = Float.POSITIVE_INFINITY
        var globalMaxY = 40f
        for (s in nonEmpty) {
            for (p in s.points) {
                if (p.x < globalMinX) globalMinX = p.x
                if (p.y < globalMinY) globalMinY = p.y
                if (p.y > globalMaxY) globalMaxY = p.y
            }
        }
        val shiftX = if (globalMinX.isFinite()) globalMinX - 40f else 0f
        val shiftY = if (globalMinY.isFinite()) globalMinY - 40f else 0f

        val elements = mutableListOf<String>()

        // Highlighters first, then pen strokes.
        val ordered = nonEmpty.sortedBy { if (it.toolKind == ToolKind.HIGHLIGHTER) 0 else 1 }
        ordered.forEachIndexed { idx, stroke ->
            elements.add(buildFreedrawElementJson(stroke, idx, shiftX, shiftY, updatedEpochMillis))
        }

        val trimmedText = quickText.trim()
        if (trimmedText.isNotEmpty()) {
            val textY = if (nonEmpty.isEmpty()) 40f else (globalMaxY - shiftY) + 48f
            elements.add(buildTextElementJson(trimmedText, 40f, textY, updatedEpochMillis))
        }

        val sb = StringBuilder(elements.size * 512 + 256)
        sb.append("{\n")
        sb.append("  \"type\": \"excalidraw\",\n")
        sb.append("  \"version\": 2,\n")
        sb.append("  \"source\": \"").append(EXCALIDRAW_SOURCE).append("\",\n")
        sb.append("  \"elements\": [\n")
        elements.forEachIndexed { i, el ->
            sb.append(el)
            if (i < elements.lastIndex) sb.append(',')
            sb.append('\n')
        }
        sb.append("  ],\n")
        sb.append("  \"appState\": {\n")
        sb.append("    \"gridSize\": null,\n")
        sb.append("    \"viewBackgroundColor\": \"#000000\"\n")
        sb.append("  },\n")
        sb.append("  \"files\": {}\n")
        sb.append("}")
        return sb.toString()
    }

    private fun buildFreedrawElementJson(
        stroke: CapturedStroke,
        index: Int,
        shiftX: Float,
        shiftY: Float,
        updatedEpochMillis: Long
    ): String {
        val rawPts = stroke.points
        // Ensure at least 2 points for Excalidraw freedraw rendering of single-tap dots.
        val pts = if (rawPts.size == 1) {
            val p = rawPts[0]
            listOf(p, p.copy(x = p.x + 0.5f, y = p.y + 0.5f))
        } else {
            rawPts
        }

        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY
        for (p in pts) {
            if (p.x < minX) minX = p.x
            if (p.y < minY) minY = p.y
            if (p.x > maxX) maxX = p.x
            if (p.y > maxY) maxY = p.y
        }

        val originX = minX
        val originY = minY
        val elemX = originX - shiftX
        val elemY = originY - shiftY
        val width = max(0.5f, maxX - minX)
        val height = max(0.5f, maxY - minY)

        val id = stableId("spen", index, stroke.id.hashCode())
        val seed = positiveHash(id, 1009)
        val versionNonce = positiveHash(id, 7919)
        val colorHex = SvgExporter.colorToHexRgb(stroke.colorArgb)
        val opacityInt = (stroke.opacity.coerceIn(0.05f, 1.0f) * 100f).roundToLong().coerceIn(5, 100)
        // Map pixel brush sizes nicely to Excalidraw strokeWidth scale.
        val excalidrawStrokeWidth = when (stroke.toolKind) {
            ToolKind.HIGHLIGHTER -> (stroke.brushSizePx / 3.5f).coerceIn(3f, 12f)
            ToolKind.PEN -> (stroke.brushSizePx / 2.2f).coerceIn(1f, 8f)
        }

        val pointsJson = pts.joinToString(prefix = "[", postfix = "]") { p ->
            String.format(Locale.US, "[%.2f,%.2f]", p.x - originX, p.y - originY)
        }
        val pressuresJson = pts.joinToString(prefix = "[", postfix = "]") { p ->
            val clamped = if (p.pressure.isNaN() || p.pressure <= 0f) 0.5f else p.pressure.coerceIn(0.05f, 1.0f)
            String.format(Locale.US, "%.4f", clamped)
        }

        return buildString {
            append("    {\n")
            append("      \"id\": \"").append(id).append("\",\n")
            append("      \"type\": \"freedraw\",\n")
            append(String.format(Locale.US, "      \"x\": %.2f,\n", elemX))
            append(String.format(Locale.US, "      \"y\": %.2f,\n", elemY))
            append(String.format(Locale.US, "      \"width\": %.2f,\n", width))
            append(String.format(Locale.US, "      \"height\": %.2f,\n", height))
            append("      \"angle\": 0,\n")
            append("      \"strokeColor\": \"").append(colorHex).append("\",\n")
            append("      \"backgroundColor\": \"transparent\",\n")
            append("      \"fillStyle\": \"solid\",\n")
            append(String.format(Locale.US, "      \"strokeWidth\": %.2f,\n", excalidrawStrokeWidth))
            append("      \"strokeStyle\": \"solid\",\n")
            append("      \"roughness\": 0,\n")
            append("      \"opacity\": ").append(opacityInt).append(",\n")
            append("      \"groupIds\": [],\n")
            append("      \"frameId\": null,\n")
            append("      \"roundness\": null,\n")
            append("      \"seed\": ").append(seed).append(",\n")
            append("      \"version\": 1,\n")
            append("      \"versionNonce\": ").append(versionNonce).append(",\n")
            append("      \"isDeleted\": false,\n")
            append("      \"boundElements\": null,\n")
            append("      \"updated\": ").append(updatedEpochMillis).append(",\n")
            append("      \"link\": null,\n")
            append("      \"locked\": false,\n")
            append("      \"points\": ").append(pointsJson).append(",\n")
            append("      \"pressures\": ").append(pressuresJson).append(",\n")
            append("      \"simulatePressure\": false,\n")
            append("      \"lastCommittedPoint\": null\n")
            append("    }")
        }
    }

    private fun buildTextElementJson(
        text: String,
        x: Float,
        y: Float,
        updatedEpochMillis: Long
    ): String {
        val id = stableId("text", 0, text.hashCode())
        val seed = positiveHash(id, 2027)
        val versionNonce = positiveHash(id, 4999)
        val lines = text.lines()
        val longest = lines.maxOfOrNull { it.length } ?: 1
        val width = max(120f, longest * 11f)
        val height = max(28f, lines.size * 26f)
        val escaped = escapeJson(text)

        return buildString {
            append("    {\n")
            append("      \"id\": \"").append(id).append("\",\n")
            append("      \"type\": \"text\",\n")
            append(String.format(Locale.US, "      \"x\": %.2f,\n", x))
            append(String.format(Locale.US, "      \"y\": %.2f,\n", y))
            append(String.format(Locale.US, "      \"width\": %.2f,\n", width))
            append(String.format(Locale.US, "      \"height\": %.2f,\n", height))
            append("      \"angle\": 0,\n")
            append("      \"strokeColor\": \"#FFFFFF\",\n")
            append("      \"backgroundColor\": \"transparent\",\n")
            append("      \"fillStyle\": \"solid\",\n")
            append("      \"strokeWidth\": 1,\n")
            append("      \"strokeStyle\": \"solid\",\n")
            append("      \"roughness\": 0,\n")
            append("      \"opacity\": 100,\n")
            append("      \"groupIds\": [],\n")
            append("      \"frameId\": null,\n")
            append("      \"roundness\": null,\n")
            append("      \"seed\": ").append(seed).append(",\n")
            append("      \"version\": 1,\n")
            append("      \"versionNonce\": ").append(versionNonce).append(",\n")
            append("      \"isDeleted\": false,\n")
            append("      \"boundElements\": null,\n")
            append("      \"updated\": ").append(updatedEpochMillis).append(",\n")
            append("      \"link\": null,\n")
            append("      \"locked\": false,\n")
            append("      \"text\": \"").append(escaped).append("\",\n")
            append("      \"rawText\": \"").append(escaped).append("\",\n")
            append("      \"fontSize\": 20,\n")
            append("      \"fontFamily\": 1,\n")
            append("      \"textAlign\": \"left\",\n")
            append("      \"verticalAlign\": \"top\",\n")
            append("      \"containerId\": null,\n")
            append("      \"originalText\": \"").append(escaped).append("\",\n")
            append("      \"lineHeight\": 1.25\n")
            append("    }")
        }
    }

    private fun stableId(prefix: String, index: Int, salt: Int): String {
        val h = abs(salt.toLong() * 31L + index * 17L)
        return "${prefix}_${index}_${h.toString(36)}"
    }

    private fun positiveHash(input: String, mult: Int): Int =
        abs(input.hashCode() * mult) and 0x7FFFFFFF

    private fun escapeJson(value: String): String {
        val sb = StringBuilder(value.length + 16)
        for (ch in value) {
            when (ch) {
                '\\' -> sb.append("\\\\")
                '"' -> sb.append("\\\"")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (ch.code < 0x20) {
                    sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                } else {
                    sb.append(ch)
                }
            }
        }
        return sb.toString()
    }
}

package com.akram.spenmemo

enum class ToolKind {
    PEN,
    HIGHLIGHTER
}

enum class ExportFormat(val prefValue: String) {
    SVG_MARKDOWN("svg_markdown"),
    EXCALIDRAW("excalidraw"),
    BOTH("both");

    companion object {
        fun fromPref(value: String?): ExportFormat =
            entries.firstOrNull { it.prefValue == value } ?: SVG_MARKDOWN
    }
}

data class CapturedPoint(
    val x: Float,
    val y: Float,
    val pressure: Float,
    val timeMillis: Long = 0L
)

data class CapturedStroke(
    val id: String,
    val points: List<CapturedPoint>,
    val colorArgb: Int,
    val brushSizePx: Float,
    val toolKind: ToolKind = ToolKind.PEN,
    val opacity: Float = if (toolKind == ToolKind.HIGHLIGHTER) 0.38f else 1.0f
)

data class ExportResult(
    val writtenFiles: List<String>,
    val usedSaf: Boolean,
    val baseName: String = ""
)

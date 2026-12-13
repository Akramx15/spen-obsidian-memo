package com.akram.spenmemo

import android.content.Context
import android.net.Uri
import android.os.Environment
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Write-only Obsidian Vault exporter.
 * SECURITY INVARIANT: Only creates directories and writes/updates the current session's
 * note files. Never enumerates, lists, reads, or returns existing vault notes.
 */
object VaultWriter {

    private const val MAX_TITLE_WORDS = 5
    private const val MAX_TITLE_CHARS = 40
    private val ALL_NOTE_EXTENSIONS = listOf(".md", ".svg", ".excalidraw.md")
    private val FORBIDDEN_FILENAME_CHARS_REGEX =
        Regex("[/\\\\:*?\"<>|#\\[\\]^\\u0000-\\u001F\\u007F]")
    private val MULTI_WHITESPACE_REGEX = Regex("\\s+")

    private val dateOnlyFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val isoFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)

    /**
     * Generates a clean, human-friendly Obsidian filename without ugly `_HHmmss` suffixes:
     * - Text note: `YYYY-MM-DD - <sanitized title>` (with ` (2)`, ` (3)` on collision).
     * - Pure ink note: `YYYY-MM-DD - Memo 1`, `YYYY-MM-DD - Memo 2`, ... (next available number).
     */
    fun generateBaseName(
        quickText: String,
        now: Date = Date(),
        targetDir: File? = null
    ): String {
        val existsCheck: (String) -> Boolean = if (targetDir == null) {
            { false }
        } else {
            { candidate -> ALL_NOTE_EXTENSIONS.any { ext -> File(targetDir, "$candidate$ext").exists() } }
        }
        return generateBaseName(quickText = quickText, now = now, exists = existsCheck)
    }

    internal fun generateBaseName(
        quickText: String,
        now: Date = Date(),
        exists: (String) -> Boolean
    ): String {
        val datePrefix = synchronized(dateOnlyFormat) { dateOnlyFormat.format(now) }
        val cleanTitle = deriveCleanTitle(quickText)

        if (cleanTitle.isNotEmpty()) {
            val base = "$datePrefix - $cleanTitle"
            if (!exists(base)) return base
            var counter = 2
            while (true) {
                val candidate = "$base ($counter)"
                if (!exists(candidate)) return candidate
                counter++
            }
        }

        var seq = 1
        while (true) {
            val candidate = "$datePrefix - Memo $seq"
            if (!exists(candidate)) return candidate
            seq++
        }
    }

    internal fun deriveCleanTitle(quickText: String): String {
        for (rawLine in quickText.lineSequence()) {
            val cleaned = rawLine
                .replace(FORBIDDEN_FILENAME_CHARS_REGEX, " ")
                .replace(MULTI_WHITESPACE_REGEX, " ")
                .trim { it.isWhitespace() || it == '.' || it == '-' }
            if (cleaned.isEmpty()) continue

            val words = cleaned.split(' ').filter { it.isNotEmpty() }.take(MAX_TITLE_WORDS)
            val joined = words.joinToString(" ")
            val truncated = if (joined.length <= MAX_TITLE_CHARS) {
                joined
            } else {
                val hardCut = joined.substring(0, MAX_TITLE_CHARS)
                val lastSpace = hardCut.lastIndexOf(' ')
                if (lastSpace >= 12) hardCut.substring(0, lastSpace) else hardCut
            }.trim { it.isWhitespace() || it == '.' || it == '-' }

            if (truncated.isNotEmpty()) {
                return truncated
            }
        }
        return ""
    }

    fun exportMemo(
        context: Context,
        prefs: MemoPrefs,
        strokes: List<CapturedStroke>,
        quickText: String,
        formatOverride: ExportFormat? = null,
        @Suppress("UNUSED_PARAMETER") prefix: String = "SPen",
        now: Date = Date(),
        existingBaseName: String? = null
    ): ExportResult {
        val hasStrokes = strokes.any { it.points.isNotEmpty() }
        val hasText = quickText.isNotBlank()
        if (!hasStrokes && !hasText) {
            throw IllegalArgumentException("Nothing to export: both strokes and text are empty")
        }

        val format = formatOverride ?: prefs.exportFormat
        val createdIso = synchronized(isoFormat) { isoFormat.format(now) }
        val isUpdatingSession = !existingBaseName.isNullOrBlank()

        // Prefer direct filesystem access when MANAGE_EXTERNAL_STORAGE is granted.
        if (Environment.isExternalStorageManager()) {
            val targetDir = File(prefs.resolvedTargetDirPath())
            return writeToDirectory(
                targetDir = targetDir,
                format = format,
                strokes = strokes,
                quickText = quickText,
                createdIso = createdIso,
                updatedEpochMillis = now.time,
                now = now,
                existingBaseName = existingBaseName
            )
        }

        // Fallback to user-selected SAF tree URI if configured.
        val safUriStr = prefs.safTreeUri
            ?: throw IOException("Storage access not granted (enable All Files Access or pick a SAF folder)")
        val treeUri = Uri.parse(safUriStr)
        val rootDoc = DocumentFile.fromTreeUri(context, treeUri)
            ?: throw IOException("Invalid SAF tree URI: $safUriStr")
        if (!rootDoc.canWrite()) {
            throw IOException("SAF directory is not writable")
        }

        val targetDoc = resolveSafSubfolder(rootDoc, prefs.subfolder)
        val resolvedBaseName = if (isUpdatingSession) {
            existingBaseName!!.trim()
        } else {
            generateBaseName(
                quickText = quickText,
                now = now,
                exists = { candidate ->
                    ALL_NOTE_EXTENSIONS.any { ext -> targetDoc.findFile("$candidate$ext") != null }
                }
            )
        }

        val payloads = buildPayloads(
            baseName = resolvedBaseName,
            format = format,
            strokes = strokes,
            quickText = quickText,
            createdIso = createdIso,
            updatedEpochMillis = now.time
        )
        val written = mutableListOf<String>()
        for ((fileName, mimeAndContent) in payloads) {
            val doc = if (isUpdatingSession) {
                targetDoc.findFile(fileName) ?: targetDoc.createFile(mimeAndContent.first, fileName)
            } else {
                targetDoc.createFile(mimeAndContent.first, fileName)
            } ?: throw IOException("Failed to create SAF file: $fileName")

            context.contentResolver.openOutputStream(doc.uri, "wt")?.use { stream ->
                stream.write(mimeAndContent.second.toByteArray(Charsets.UTF_8))
                stream.flush()
            } ?: throw IOException("Unable to open SAF output stream for: $fileName")
            written.add(doc.uri.toString())
        }
        return ExportResult(
            writtenFiles = written,
            usedSaf = true,
            baseName = resolvedBaseName
        )
    }

    internal fun writeToDirectory(
        targetDir: File,
        format: ExportFormat,
        strokes: List<CapturedStroke>,
        quickText: String,
        createdIso: String,
        updatedEpochMillis: Long,
        now: Date = Date(updatedEpochMillis),
        existingBaseName: String? = null
    ): ExportResult {
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            throw IOException("Failed to create target directory: ${targetDir.absolutePath}")
        }

        val resolvedBaseName = if (!existingBaseName.isNullOrBlank()) {
            existingBaseName.trim()
        } else {
            generateBaseName(
                quickText = quickText,
                now = now,
                targetDir = targetDir
            )
        }

        val payloads = buildPayloads(
            baseName = resolvedBaseName,
            format = format,
            strokes = strokes,
            quickText = quickText,
            createdIso = createdIso,
            updatedEpochMillis = updatedEpochMillis
        )

        val written = mutableListOf<String>()
        for ((fileName, mimeAndContent) in payloads) {
            val outFile = File(targetDir, fileName)
            outFile.writeText(mimeAndContent.second, Charsets.UTF_8)
            written.add(outFile.absolutePath)
        }
        return ExportResult(
            writtenFiles = written,
            usedSaf = false,
            baseName = resolvedBaseName
        )
    }

    internal fun buildPayloads(
        baseName: String,
        format: ExportFormat,
        strokes: List<CapturedStroke>,
        quickText: String,
        createdIso: String,
        updatedEpochMillis: Long
    ): LinkedHashMap<String, Pair<String, String>> {
        val hasStrokes = strokes.any { it.points.isNotEmpty() }
        val payloads = linkedMapOf<String, Pair<String, String>>()

        if (format == ExportFormat.SVG_MARKDOWN || format == ExportFormat.BOTH) {
            val svgName = if (hasStrokes) "$baseName.svg" else null
            if (svgName != null) {
                payloads[svgName] = "image/svg+xml" to SvgExporter.toSvg(strokes)
            }
            val mdName = "$baseName.md"
            payloads[mdName] = "text/markdown" to SvgExporter.toCompanionMarkdown(
                createdIso = createdIso,
                svgFileName = svgName,
                quickText = quickText
            )
        }

        if (format == ExportFormat.EXCALIDRAW || format == ExportFormat.BOTH) {
            val excalName = "$baseName.excalidraw.md"
            payloads[excalName] = "text/markdown" to ExcalidrawExporter.toExcalidrawMarkdown(
                strokes = strokes,
                quickText = quickText,
                createdIso = createdIso,
                updatedEpochMillis = updatedEpochMillis
            )
        }

        return payloads
    }

    private fun resolveSafSubfolder(root: DocumentFile, subfolder: String): DocumentFile {
        val parts = subfolder.split('/').map { it.trim() }.filter { it.isNotEmpty() }
        var current = root
        for (part in parts) {
            val existing = current.findFile(part)
            current = if (existing != null && existing.isDirectory) {
                existing
            } else {
                current.createDirectory(part)
                    ?: throw IOException("Failed to create SAF subfolder: $part")
            }
        }
        return current
    }
}

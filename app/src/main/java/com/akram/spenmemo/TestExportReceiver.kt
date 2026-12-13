package com.akram.spenmemo

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Diagnostic write-only broadcast receiver for verifying end-to-end Obsidian Vault export
 * (`am broadcast --user 0 -a com.akram.spenmemo.ACTION_TEST_EXPORT -p com.akram.spenmemo`).
 * Never reads or enumerates existing vault files.
 */
class TestExportReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_TEST_EXPORT) return

        val prefs = MemoPrefs(context)
        val formatOverride = when (intent.getStringExtra(EXTRA_FORMAT)?.lowercase()) {
            "svg", "svg_markdown" -> ExportFormat.SVG_MARKDOWN
            "excalidraw" -> ExportFormat.EXCALIDRAW
            "both" -> ExportFormat.BOTH
            else -> null
        }
        val prefix = intent.getStringExtra(EXTRA_PREFIX)?.takeIf { it.isNotBlank() } ?: "SPen_Test"
        val text = intent.getStringExtra(EXTRA_TEXT) ?: "S Pen synthetic export verification"
        val existingBaseName = intent.getStringExtra(EXTRA_EXISTING_BASE_NAME)?.takeIf { it.isNotBlank() }

        val syntheticStrokes = listOf(
            CapturedStroke(
                id = "test_stroke_1",
                points = listOf(
                    CapturedPoint(40f, 80f, 0.25f, 0L),
                    CapturedPoint(95f, 62f, 0.65f, 16L),
                    CapturedPoint(160f, 92f, 0.85f, 32L),
                    CapturedPoint(230f, 68f, 0.45f, 48L)
                ),
                colorArgb = 0xFFFFFFFF.toInt(),
                brushSizePx = 6f,
                toolKind = ToolKind.PEN
            ),
            CapturedStroke(
                id = "test_stroke_2",
                points = listOf(
                    CapturedPoint(45f, 125f, 0.50f, 64L),
                    CapturedPoint(210f, 125f, 0.50f, 80L)
                ),
                colorArgb = 0xFFFFD54F.toInt(),
                brushSizePx = 18f,
                toolKind = ToolKind.HIGHLIGHTER
            )
        )

        try {
            val result = VaultWriter.exportMemo(
                context = context,
                prefs = prefs,
                strokes = syntheticStrokes,
                quickText = text,
                formatOverride = formatOverride,
                prefix = prefix,
                existingBaseName = existingBaseName
            )
            val summary = "OK:base=${result.baseName}:" + result.writtenFiles.joinToString("|")
            Log.i(TAG, "ACTION_TEST_EXPORT $summary")
            resultCode = 0
            resultData = summary
        } catch (e: Exception) {
            val err = "ERR:${e.javaClass.simpleName}:${e.message}"
            Log.e(TAG, "ACTION_TEST_EXPORT $err", e)
            resultCode = 1
            resultData = err
        }
    }

    companion object {
        const val TAG = "SpenMemo"
        const val ACTION_TEST_EXPORT = "com.akram.spenmemo.ACTION_TEST_EXPORT"
        const val EXTRA_FORMAT = "format"
        const val EXTRA_PREFIX = "prefix"
        const val EXTRA_TEXT = "text"
        const val EXTRA_EXISTING_BASE_NAME = "existing_base_name"
    }
}

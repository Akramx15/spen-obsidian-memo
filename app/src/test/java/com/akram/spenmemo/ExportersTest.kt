package com.akram.spenmemo

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.xml.sax.InputSource
import java.io.File
import java.io.StringReader
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

class ExportersTest {

    private val fixedDate: Date =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).parse("2026-12-14T01:08:12")!!

    private fun sampleStrokes(): List<CapturedStroke> = listOf(
        CapturedStroke(
            id = "stroke-pen-1",
            points = listOf(
                CapturedPoint(100f, 200f, 0.20f, 0L),
                CapturedPoint(120f, 215f, 0.55f, 8L),
                CapturedPoint(150f, 205f, 0.90f, 16L),
                CapturedPoint(190f, 230f, 0.35f, 24L)
            ),
            colorArgb = 0xFFFFFFFF.toInt(),
            brushSizePx = 7f,
            toolKind = ToolKind.PEN
        ),
        CapturedStroke(
            id = "stroke-dot-arabic",
            points = listOf(
                CapturedPoint(210f, 195f, 0.60f, 32L)
            ),
            colorArgb = 0xFF4DD0E1.toInt(),
            brushSizePx = 6f,
            toolKind = ToolKind.PEN
        ),
        CapturedStroke(
            id = "stroke-hi-1",
            points = listOf(
                CapturedPoint(95f, 220f, 0.50f, 40L),
                CapturedPoint(200f, 220f, 0.50f, 56L)
            ),
            colorArgb = 0xFFFFD54F.toInt(),
            brushSizePx = 22f,
            toolKind = ToolKind.HIGHLIGHTER
        )
    )

    @Test
    fun svgExporter_producesValidXmlWithViewBoxAndStrokes() {
        val svg = SvgExporter.toSvg(sampleStrokes())

        // Strict XML parsing check via standard JAXP DOM parser
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }
        val doc = factory.newDocumentBuilder().parse(InputSource(StringReader(svg)))
        val root = doc.documentElement

        assertEquals("svg", root.localName)
        assertEquals("http://www.w3.org/2000/svg", root.namespaceURI)
        assertTrue("viewBox must be present", root.getAttribute("viewBox").startsWith("0 0 "))
        assertTrue("Dark background rect must exist for Light/Dark readability", doc.getElementsByTagName("rect").length >= 1)
        assertTrue("At least one path must be rendered", doc.getElementsByTagName("path").length >= 2)
        assertEquals("Single-point dot must render as circle", 1, doc.getElementsByTagName("circle").length)
        assertTrue("White stroke hex present", svg.contains("#FFFFFF"))
        assertTrue("Yellow highlighter hex present", svg.contains("#FFD54F"))
    }

    @Test
    fun svgExporter_thinsDensePointsAndUsesCompactOneDecimalCoordinates() {
        // Simulate a dense 120Hz S Pen stroke with 300 sub-pixel points (0.3px spacing).
        val densePoints = (0 until 300).map { i ->
            CapturedPoint(
                x = 50.1234f + i * 0.3f,
                y = 100.5678f + (i % 3) * 0.1f,
                pressure = 0.5f,
                timeMillis = i * 4L
            )
        }
        val thinned = SvgExporter.thinPoints(densePoints, SvgExporter.MIN_POINT_DISTANCE_PX)

        assertTrue("Dense points must be thinned dramatically (was ${densePoints.size}, got ${thinned.size})", thinned.size < densePoints.size / 3)
        assertEquals("Start point must be preserved exactly", densePoints.first(), thinned.first())
        assertEquals("End point must be preserved exactly", densePoints.last(), thinned.last())

        val svg = SvgExporter.toSvg(
            listOf(
                CapturedStroke(
                    id = "dense-stroke",
                    points = densePoints,
                    colorArgb = 0xFFFFFFFF.toInt(),
                    brushSizePx = 6f,
                    toolKind = ToolKind.PEN
                )
            )
        )

        // Parse as strict XML and inspect path `d` attribute for 1-decimal rounding.
        val factory = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        val doc = factory.newDocumentBuilder().parse(InputSource(StringReader(svg)))
        val paths = doc.getElementsByTagName("path")
        assertEquals(1, paths.length)

        val dAttr = paths.item(0).attributes.getNamedItem("d").nodeValue
        val twoDecimalRegex = Regex("\\.\\d{2,}")
        assertFalse("Path coordinates must be rounded to 1 decimal place: $dAttr", twoDecimalRegex.containsMatchIn(dAttr))
        assertTrue("Compact SVG should stay well under 4 KB for a single dense stroke", svg.length < 4096)
    }

    @Test
    fun companionMarkdown_hasFrontmatterSvgEmbedAndArabicText() {
        val md = SvgExporter.toCompanionMarkdown(
            createdIso = "2026-12-14T01:08:12",
            svgFileName = "2026-12-14 - ملاحظة سريعة.svg",
            quickText = "ملاحظة سريعة من القلم #افكار"
        )
        assertTrue(md.startsWith("---\n"))
        assertTrue(md.contains("created: 2026-12-14T01:08:12"))
        assertTrue(md.contains("source: spen-memo"))
        assertTrue(md.contains("tags: [spen, quick-note]"))
        assertTrue(md.contains("![[2026-12-14 - ملاحظة سريعة.svg]]"))
        assertTrue(md.contains("ملاحظة سريعة من القلم #افكار"))
    }

    @Test
    fun excalidrawExporter_producesValidObsidianExcalidrawV2Schema() {
        val md = ExcalidrawExporter.toExcalidrawMarkdown(
            strokes = sampleStrokes(),
            quickText = "فكرة سريعة\nLine 2",
            createdIso = "2026-12-13T23:45:00",
            updatedEpochMillis = 1797205500000L
        )

        assertTrue("Must declare excalidraw-plugin: parsed", md.contains("excalidraw-plugin: parsed"))
        assertTrue("Must include Drawing heading", md.contains("## Drawing"))

        val jsonStart = md.indexOf("```json\n")
        assertTrue("Must contain uncompressed json fence", jsonStart >= 0)
        val jsonEnd = md.indexOf("\n```", jsonStart + 8)
        assertTrue("Must close json fence", jsonEnd > jsonStart)

        val jsonText = md.substring(jsonStart + 8, jsonEnd)
        val root = JSONObject(jsonText)

        assertEquals("excalidraw", root.getString("type"))
        assertEquals(2, root.getInt("version"))
        assertNotNull(root.getJSONObject("appState"))
        assertNotNull(root.getJSONObject("files"))

        val elements = root.getJSONArray("elements")
        assertEquals("3 freedraw strokes + 1 text element", 4, elements.length())

        val requiredFreedrawKeys = listOf(
            "id", "type", "x", "y", "width", "height", "angle",
            "strokeColor", "backgroundColor", "fillStyle", "strokeWidth",
            "strokeStyle", "roughness", "opacity", "groupIds", "frameId",
            "roundness", "seed", "version", "versionNonce", "isDeleted",
            "boundElements", "updated", "link", "locked",
            "points", "pressures", "simulatePressure", "lastCommittedPoint"
        )

        var freedrawCount = 0
        var textCount = 0
        for (i in 0 until elements.length()) {
            val el = elements.getJSONObject(i)
            when (el.getString("type")) {
                "freedraw" -> {
                    freedrawCount++
                    for (key in requiredFreedrawKeys) {
                        assertTrue("Missing required Excalidraw v2 key '$key'", el.has(key))
                    }
                    assertFalse("simulatePressure must be false for real S Pen pressures", el.getBoolean("simulatePressure"))
                    assertTrue("lastCommittedPoint must be null", el.isNull("lastCommittedPoint"))
                    val pts = el.getJSONArray("points")
                    val pressures = el.getJSONArray("pressures")
                    assertEquals("points and pressures length must match", pts.length(), pressures.length())
                    assertTrue("freedraw must have >= 2 points", pts.length() >= 2)
                    for (j in 0 until pressures.length()) {
                        val p = pressures.getDouble(j)
                        assertTrue("pressure in (0, 1]", p in 0.05..1.0)
                    }
                }
                "text" -> {
                    textCount++
                    assertTrue(el.getString("text").contains("فكرة سريعة"))
                }
            }
        }
        assertEquals(3, freedrawCount)
        assertEquals(1, textCount)
    }

    @Test
    fun vaultWriter_cleanArabicAndEnglishFilenamesWithSanitizationAndCollisions() {
        val tempDir = Files.createTempDirectory("spenmemo_naming_test").toFile()
        try {
            // 1. Arabic title derived cleanly without ugly _HHmmss suffix
            val arabicName = VaultWriter.generateBaseName(
                quickText = "\n  فكرة جديدة للتطبيق السريع جداً اليوم\nسطر ثاني",
                now = fixedDate,
                targetDir = tempDir
            )
            assertEquals("2026-12-14 - فكرة جديدة للتطبيق السريع جداً", arabicName)
            assertFalse("Must never contain _HHmmss suffix", arabicName.contains("_010812"))

            // 2. English title sanitizes forbidden chars (/\:*?"<>|#[]^ and control chars) while keeping hyphens
            val englishName = VaultWriter.generateBaseName(
                quickText = "# Release-v1.2: Fix / Clean *File* ? <Name> [Draft]^1|\u0007\nBody",
                now = fixedDate,
                targetDir = tempDir
            )
            assertEquals("2026-12-14 - Release-v1.2 Fix Clean File Name", englishName)
            assertFalse("No forbidden filename characters allowed", Regex("[/\\\\:*?\"<>|#\\[\\]^]").containsMatchIn(englishName))

            // 3. Long title respects max 40 char title limit
            val longName = VaultWriter.generateBaseName(
                quickText = "SupercalifragilisticexpialidociousImplementationDetail ExtraWords",
                now = fixedDate,
                targetDir = tempDir
            )
            val titlePart = longName.removePrefix("2026-12-14 - ")
            assertTrue("Derived title must be <= 40 chars (was ${titlePart.length})", titlePart.length <= 40)

            // 4. Collision numbering appends " (2)", " (3)" for distinct sessions with the same title
            val first = VaultWriter.writeToDirectory(
                targetDir = tempDir,
                format = ExportFormat.SVG_MARKDOWN,
                strokes = emptyList(),
                quickText = "فكرة جديدة للتطبيق",
                createdIso = "2026-12-14T01:08:12",
                updatedEpochMillis = fixedDate.time,
                now = fixedDate
            )
            assertEquals("2026-12-14 - فكرة جديدة للتطبيق", first.baseName)

            val second = VaultWriter.writeToDirectory(
                targetDir = tempDir,
                format = ExportFormat.SVG_MARKDOWN,
                strokes = emptyList(),
                quickText = "فكرة جديدة للتطبيق",
                createdIso = "2026-12-14T01:09:00",
                updatedEpochMillis = fixedDate.time + 48_000L,
                now = fixedDate
            )
            assertEquals("2026-12-14 - فكرة جديدة للتطبيق (2)", second.baseName)

            val third = VaultWriter.writeToDirectory(
                targetDir = tempDir,
                format = ExportFormat.SVG_MARKDOWN,
                strokes = emptyList(),
                quickText = "فكرة جديدة للتطبيق",
                createdIso = "2026-12-14T01:10:00",
                updatedEpochMillis = fixedDate.time + 108_000L,
                now = fixedDate
            )
            assertEquals("2026-12-14 - فكرة جديدة للتطبيق (3)", third.baseName)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun vaultWriter_pureInkUsesSequentialMemoNumbering() {
        val tempDir = Files.createTempDirectory("spenmemo_ink_seq_test").toFile()
        try {
            val memo1 = VaultWriter.writeToDirectory(
                targetDir = tempDir,
                format = ExportFormat.SVG_MARKDOWN,
                strokes = sampleStrokes(),
                quickText = "",
                createdIso = "2026-12-14T01:08:12",
                updatedEpochMillis = fixedDate.time,
                now = fixedDate
            )
            assertEquals("2026-12-14 - Memo 1", memo1.baseName)

            val memo2 = VaultWriter.writeToDirectory(
                targetDir = tempDir,
                format = ExportFormat.SVG_MARKDOWN,
                strokes = sampleStrokes(),
                quickText = "   ",
                createdIso = "2026-12-14T01:09:00",
                updatedEpochMillis = fixedDate.time + 48_000L,
                now = fixedDate
            )
            assertEquals("2026-12-14 - Memo 2", memo2.baseName)

            // Forbidden-chars-only text falls back cleanly to sequential Memo N
            val memo3 = VaultWriter.writeToDirectory(
                targetDir = tempDir,
                format = ExportFormat.SVG_MARKDOWN,
                strokes = sampleStrokes(),
                quickText = "### / ***",
                createdIso = "2026-12-14T01:10:00",
                updatedEpochMillis = fixedDate.time + 108_000L,
                now = fixedDate
            )
            assertEquals("2026-12-14 - Memo 3", memo3.baseName)
            assertFalse("No _HHmmss timestamp in pure ink filenames", memo1.baseName.contains("_"))
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun vaultWriter_sessionSaveUpdatesSameFilesWithoutDuplicates() {
        val tempDir = Files.createTempDirectory("spenmemo_vault_test").toFile()
        try {
            val first = VaultWriter.writeToDirectory(
                targetDir = tempDir,
                format = ExportFormat.SVG_MARKDOWN,
                strokes = sampleStrokes(),
                quickText = "First draft\nSTALE_BODY_MARKER",
                createdIso = "2026-12-14T00:30:00",
                updatedEpochMillis = fixedDate.time,
                now = fixedDate,
                existingBaseName = null
            )
            assertEquals("2026-12-14 - First draft", first.baseName)
            assertEquals(2, tempDir.listFiles()?.size)

            // Repeated save in the same session must overwrite the exact same files (no duplicates).
            val second = VaultWriter.writeToDirectory(
                targetDir = tempDir,
                format = ExportFormat.SVG_MARKDOWN,
                strokes = sampleStrokes(),
                quickText = "Updated second draft",
                createdIso = "2026-12-14T00:30:00",
                updatedEpochMillis = fixedDate.time + 60_000L,
                now = fixedDate,
                existingBaseName = first.baseName
            )
            assertEquals(first.baseName, second.baseName)
            assertEquals(2, tempDir.listFiles()?.size)
            val mdContent = File(tempDir, "${first.baseName}.md").readText(Charsets.UTF_8)
            assertTrue("SVG embed must match session baseName", mdContent.contains("![[2026-12-14 - First draft.svg]]"))
            assertTrue("Updated text must overwrite original file", mdContent.contains("Updated second draft"))
            assertFalse("Stale draft body must be replaced", mdContent.contains("STALE_BODY_MARKER"))

            // Brand-new session with same title must NOT overwrite and must create " (2)".
            val freshSession = VaultWriter.writeToDirectory(
                targetDir = tempDir,
                format = ExportFormat.SVG_MARKDOWN,
                strokes = emptyList(),
                quickText = "First draft",
                createdIso = "2026-12-14T00:31:00",
                updatedEpochMillis = fixedDate.time + 61_000L,
                now = fixedDate,
                existingBaseName = null
            )
            assertEquals("2026-12-14 - First draft (2)", freshSession.baseName)
            assertEquals(3, tempDir.listFiles()?.size)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun memoLaunchRouting_distinguishesLockscreenButtonFromSpenDetach() {
        val systemUiQuickAffordanceFlags = 0x18880000 // NEW_TASK | MULTIPLE_TASK | NEW_DOCUMENT

        // 1. SystemUI Lockscreen Note-taking button sets EXTRA_USE_STYLUS_MODE=true + NEW_DOCUMENT -> Text Mode
        assertFalse(
            MemoActivity.resolveOpenInInkMode(
                flags = systemUiQuickAffordanceFlags,
                fromSpenDetach = false,
                useStylusMode = true,
                testDraw = false
            )
        )

        // 2. S Pen detach daemon sets EXTRA_FROM_SPEN_DETACH=true -> Ink Mode (even if NEW_DOCUMENT were set)
        assertTrue(
            MemoActivity.resolveOpenInInkMode(
                flags = systemUiQuickAffordanceFlags,
                fromSpenDetach = true,
                useStylusMode = true,
                testDraw = false
            )
        )

        // 3. Direct stylus intent without NEW_DOCUMENT -> Ink Mode
        assertTrue(
            MemoActivity.resolveOpenInInkMode(
                flags = 0x10000000,
                fromSpenDetach = false,
                useStylusMode = true,
                testDraw = false
            )
        )

        // 4. Direct non-stylus intent -> Text Mode
        assertFalse(
            MemoActivity.resolveOpenInInkMode(
                flags = 0x10000000,
                fromSpenDetach = false,
                useStylusMode = false,
                testDraw = false
            )
        )

        // 5. Diagnostic test draw -> Ink Mode
        assertTrue(
            MemoActivity.resolveOpenInInkMode(
                flags = systemUiQuickAffordanceFlags,
                fromSpenDetach = false,
                useStylusMode = false,
                testDraw = true
            )
        )
    }
}

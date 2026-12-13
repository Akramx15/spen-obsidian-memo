package com.akram.spenmemo

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.ink.authoring.InProgressStrokeId
import androidx.ink.authoring.InProgressStrokesFinishedListener
import androidx.ink.authoring.InProgressStrokesView
import androidx.ink.brush.Brush
import androidx.ink.brush.InputToolType
import androidx.ink.brush.StockBrushes
import androidx.ink.rendering.android.canvas.CanvasStrokeRenderer
import androidx.ink.strokes.MutableStrokeInputBatch
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import androidx.input.motionprediction.MotionEventPredictor
import java.util.Date
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sin

/**
 * Lockscreen-safe quick S Pen ink & Markdown capture Activity (`ACTION_CREATE_NOTE`).
 *
 * SECURITY INVARIANT:
 * This Activity NEVER reads, browses, queries, or displays existing notes from the vault.
 * It is strictly a fresh write-only capture canvas safe to open over a locked device.
 */
class MemoActivity : AppCompatActivity(), InProgressStrokesFinishedListener {

    private enum class ActiveTool { PEN, HIGHLIGHTER, ERASER }

    private enum class BrushSizePreset(val label: String, val penPx: Float, val highlighterPx: Float) {
        SMALL("S", 4.5f, 18f),
        MEDIUM("M", 7.5f, 28f),
        LARGE("L", 13.0f, 40f)
    }

    private enum class EraserSizePreset(val label: String, val radiusDp: Float) {
        SMALL("S", 14f),
        MEDIUM("M", 26f),
        LARGE("L", 44f);

        companion object {
            fun fromPref(value: String?): EraserSizePreset =
                entries.firstOrNull { it.label.equals(value, ignoreCase = true) } ?: MEDIUM
        }
    }

    private enum class TextSizePreset(val label: String, val sp: Float) {
        SMALL("S", 16f),
        MEDIUM("M", 19f),
        LARGE("L", 23f);

        fun next(): TextSizePreset = when (this) {
            SMALL -> MEDIUM
            MEDIUM -> LARGE
            LARGE -> SMALL
        }

        companion object {
            fun fromPref(value: String?): TextSizePreset =
                entries.firstOrNull { it.label.equals(value, ignoreCase = true) } ?: MEDIUM
        }
    }

    private lateinit var prefs: MemoPrefs
    private lateinit var memoRoot: View
    private lateinit var dryInkView: DryInkView
    private lateinit var inProgressStrokesView: InProgressStrokesView
    private lateinit var inkTouchHost: View
    private lateinit var quickTextContainer: LinearLayout
    private lateinit var etQuickText: EditText
    private lateinit var floatingToolbarContainer: View
    private lateinit var tvStatusPill: TextView

    // Ink bar + collapsible popups
    private lateinit var inkBarRow: View
    private lateinit var textBarRow: View
    private lateinit var penOptionsPopup: View
    private lateinit var eraserOptionsPopup: View
    private lateinit var btnPenOptions: View
    private lateinit var viewActiveColorDot: View
    private lateinit var tvPenLabel: TextView
    private lateinit var btnToolEraser: TextView
    private lateinit var btnUndo: TextView
    private lateinit var btnSwitchToText: TextView
    private lateinit var btnSaveInk: TextView

    // Eraser popup controls
    private lateinit var btnEraserSmall: View
    private lateinit var btnEraserMedium: View
    private lateinit var btnEraserLarge: View
    private lateinit var dotEraserSmall: View
    private lateinit var dotEraserMedium: View
    private lateinit var dotEraserLarge: View
    private lateinit var tvEraserSmall: TextView
    private lateinit var tvEraserMedium: TextView
    private lateinit var tvEraserLarge: TextView

    // Popup controls
    private lateinit var btnPopupPen: TextView
    private lateinit var btnPopupHighlighter: TextView
    private lateinit var btnSizeSmall: TextView
    private lateinit var btnSizeMedium: TextView
    private lateinit var btnSizeLarge: TextView
    private lateinit var btnRedo: TextView
    private lateinit var btnClearInk: TextView
    private lateinit var colorSwatches: List<Pair<View, Int>>

    // Text bar controls
    private lateinit var btnTextSize: TextView
    private lateinit var btnSwitchToInk: TextView
    private lateinit var btnClearText: TextView
    private lateinit var btnSaveText: TextView

    private lateinit var motionEventPredictor: MotionEventPredictor

    private var activeTool = ActiveTool.PEN
    private var lastInkTool = ActiveTool.PEN
    private var activeColor = COLOR_WHITE
    private var activeBrushSize = BrushSizePreset.MEDIUM
    private var activeEraserSize = EraserSizePreset.MEDIUM
    private var activeTextSize = TextSizePreset.MEDIUM
    private var isTextMode = false
    private var isPenPopupOpen = false
    private var isEraserPopupOpen = false
    private var pendingShowIme = false

    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var activeStrokeId: InProgressStrokeId? = null
    private var isErasingGesture = false
    private var lastEraseX = 0f
    private var lastEraseY = 0f
    private val inFlightToolKinds = mutableMapOf<InProgressStrokeId, ToolKind>()

    // Session-scoped note identity so repeated Save presses update the SAME file cleanly.
    private var sessionBaseName: String? = null
    private var sessionCreatedDate: Date? = null
    private var isDirty = false
    private var isClosingOnPenInsert = false

    private val hidePillRunnable = Runnable { tvStatusPill.visibility = View.GONE }
    private val imeFallbackRunnable = Runnable {
        if (isTextMode && hasWindowFocus()) {
            showImeNow()
        }
    }

    private val memoBroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_PEN_INSERTED -> handlePenInserted()
                ACTION_TEST_DRAW_PREVIEW -> scheduleDiagnosticTestDraw()
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        // Lockscreen & Screen-Off wake flags before super/setContentView.
        setShowWhenLocked(true)
        setTurnScreenOn(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_memo)

        // Pure AMOLED dark system bars.
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        prefs = MemoPrefs(this)
        activeTextSize = TextSizePreset.fromPref(prefs.textFontSizePreset)
        activeEraserSize = EraserSizePreset.fromPref(prefs.eraserSizePreset)

        bindViews()
        setupInsets()
        setupInkEngine()
        setupToolbar()
        applyTextSize(activeTextSize, announce = false)

        // Smart Launch Mode:
        // - S Pen detach (`EXTRA_FROM_SPEN_DETACH == true`) or `EXTRA_TEST_DRAW` -> Ink Drawing Mode
        // - SystemUI Lockscreen Note-taking shortcut (`FLAG_ACTIVITY_NEW_DOCUMENT` / `0x18880000`,
        //   which AOSP NoteTaskController always pairs with `EXTRA_USE_STYLUS_MODE=true`) -> Text Mode + IME
        // - Otherwise fallback to `EXTRA_USE_STYLUS_MODE`
        val openInInk = shouldOpenInInkMode(intent)
        val testDraw = intent?.getBooleanExtra(EXTRA_TEST_DRAW, false) == true
        setTextMode(!openInInk)
        updateToolbarUi()

        if (testDraw) {
            scheduleDiagnosticTestDraw()
        }

        // Keep receiver registered across onCreate..onDestroy so auto-save on S Pen dock
        // and diagnostic draw preview work reliably even over lockscreen.
        val filter = IntentFilter().apply {
            addAction(ACTION_PEN_INSERTED)
            addAction(ACTION_TEST_DRAW_PREVIEW)
        }
        ContextCompat.registerReceiver(this, memoBroadcastReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val openInInk = shouldOpenInInkMode(intent)
        val testDraw = intent.getBooleanExtra(EXTRA_TEST_DRAW, false)
        setTextMode(!openInInk)
        if (testDraw) {
            scheduleDiagnosticTestDraw()
        }
    }

    private fun shouldOpenInInkMode(intent: Intent?): Boolean {
        if (intent == null) return false
        val testDraw = intent.getBooleanExtra(EXTRA_TEST_DRAW, false)
        val fromSpenDetach = intent.getBooleanExtra(EXTRA_FROM_SPEN_DETACH, false)
        val useStylusMode = intent.getBooleanExtra(Intent.EXTRA_USE_STYLUS_MODE, false)
        val openInInk = resolveOpenInInkMode(
            flags = intent.flags,
            fromSpenDetach = fromSpenDetach,
            useStylusMode = useStylusMode,
            testDraw = testDraw
        )
        Log.i(
            TAG,
            "Launch routing: flags=0x${Integer.toHexString(intent.flags)} fromSpenDetach=$fromSpenDetach useStylusMode=$useStylusMode testDraw=$testDraw -> openInInk=$openInInk"
        )
        return openInInk
    }

    override fun onResume() {
        super.onResume()
        isForegroundActive.set(true)
        if (isTextMode && pendingShowIme) {
            etQuickText.removeCallbacks(imeFallbackRunnable)
            etQuickText.postDelayed(imeFallbackRunnable, 140L)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && isTextMode && pendingShowIme) {
            pendingShowIme = false
            etQuickText.post { showImeNow() }
        }
    }

    override fun onPause() {
        isForegroundActive.set(false)
        dryInkView.clearOverlays()
        super.onPause()
    }

    override fun onDestroy() {
        isForegroundActive.set(false)
        tvStatusPill.removeCallbacks(hidePillRunnable)
        etQuickText.removeCallbacks(imeFallbackRunnable)
        try {
            unregisterReceiver(memoBroadcastReceiver)
        } catch (_: IllegalArgumentException) {
        }
        inProgressStrokesView.removeFinishedStrokesListener(this)
        super.onDestroy()
    }

    private fun bindViews() {
        memoRoot = findViewById(R.id.memoRoot)
        dryInkView = findViewById(R.id.dryInkView)
        inProgressStrokesView = findViewById(R.id.inProgressStrokesView)
        inkTouchHost = findViewById(R.id.inkTouchHost)
        quickTextContainer = findViewById(R.id.quickTextContainer)
        etQuickText = findViewById(R.id.etQuickText)
        floatingToolbarContainer = findViewById(R.id.floatingToolbarContainer)
        tvStatusPill = findViewById(R.id.tvStatusPill)

        inkBarRow = findViewById(R.id.inkBarRow)
        textBarRow = findViewById(R.id.textBarRow)
        penOptionsPopup = findViewById(R.id.penOptionsPopup)
        eraserOptionsPopup = findViewById(R.id.eraserOptionsPopup)

        btnPenOptions = findViewById(R.id.btnPenOptions)
        viewActiveColorDot = findViewById(R.id.viewActiveColorDot)
        tvPenLabel = findViewById(R.id.tvPenLabel)
        btnToolEraser = findViewById(R.id.btnToolEraser)
        btnUndo = findViewById(R.id.btnUndo)
        btnSwitchToText = findViewById(R.id.btnSwitchToText)
        btnSaveInk = findViewById(R.id.btnSaveInk)

        btnEraserSmall = findViewById(R.id.btnEraserSmall)
        btnEraserMedium = findViewById(R.id.btnEraserMedium)
        btnEraserLarge = findViewById(R.id.btnEraserLarge)
        dotEraserSmall = findViewById(R.id.dotEraserSmall)
        dotEraserMedium = findViewById(R.id.dotEraserMedium)
        dotEraserLarge = findViewById(R.id.dotEraserLarge)
        tvEraserSmall = findViewById(R.id.tvEraserSmall)
        tvEraserMedium = findViewById(R.id.tvEraserMedium)
        tvEraserLarge = findViewById(R.id.tvEraserLarge)

        btnPopupPen = findViewById(R.id.btnPopupPen)
        btnPopupHighlighter = findViewById(R.id.btnPopupHighlighter)
        btnSizeSmall = findViewById(R.id.btnSizeSmall)
        btnSizeMedium = findViewById(R.id.btnSizeMedium)
        btnSizeLarge = findViewById(R.id.btnSizeLarge)
        btnRedo = findViewById(R.id.btnRedo)
        btnClearInk = findViewById(R.id.btnClearInk)

        colorSwatches = listOf(
            findViewById<View>(R.id.swatchWhite) to COLOR_WHITE,
            findViewById<View>(R.id.swatchYellow) to COLOR_YELLOW,
            findViewById<View>(R.id.swatchCyan) to COLOR_CYAN,
            findViewById<View>(R.id.swatchRed) to COLOR_RED,
            findViewById<View>(R.id.swatchGreen) to COLOR_GREEN
        )

        btnTextSize = findViewById(R.id.btnTextSize)
        btnSwitchToInk = findViewById(R.id.btnSwitchToInk)
        btnClearText = findViewById(R.id.btnClearText)
        btnSaveText = findViewById(R.id.btnSaveText)
    }

    private fun setupInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(memoRoot) { _, insets ->
            val sysBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            val bottomInset = maxOf(sysBars.bottom, ime.bottom)
            val d = resources.displayMetrics.density

            // Floating bottom pill rides above navigation bar (Ink Mode) or IME keyboard (Text Mode).
            floatingToolbarContainer.setPadding(
                (12 * d).toInt(),
                0,
                (12 * d).toInt(),
                bottomInset + (10 * d).toInt()
            )

            // Reserve clearance above bottom pill + IME so long notes always scroll cleanly above keyboard.
            val toolbarClearancePx = (72 * d).toInt()
            quickTextContainer.setPadding(
                sysBars.left + (20 * d).toInt(),
                sysBars.top + (16 * d).toInt(),
                sysBars.right + (20 * d).toInt(),
                bottomInset + toolbarClearancePx
            )
            insets
        }
        ViewCompat.requestApplyInsets(memoRoot)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupInkEngine() {
        // Force CanvasPathRenderer for wet ink too so wet and dry layers match 100% on Adreno/Android 17.
        inProgressStrokesView.rendererFactory = { CanvasStrokeRenderer.create(true) }
        inProgressStrokesView.addFinishedStrokesListener(this)
        inProgressStrokesView.eagerInit()
        motionEventPredictor = MotionEventPredictor.newInstance(inkTouchHost)

        dryInkView.onContentChanged = {
            isDirty = hasMemoContent()
            updateUndoRedoUi()
        }

        etQuickText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                isDirty = hasMemoContent()
            }
        })

        inkTouchHost.setOnTouchListener { view, event ->
            handleCanvasMotionEvent(view, event)
        }

        inkTouchHost.setOnHoverListener { _, event ->
            handleCanvasHoverEvent(event)
        }
    }

    private fun setupToolbar() {
        // Main Ink Bar
        btnPenOptions.setOnClickListener {
            if (activeTool == ActiveTool.ERASER) {
                activeTool = lastInkTool
                setPenPopupOpen(false)
                setEraserPopupOpen(false)
            } else {
                setPenPopupOpen(!isPenPopupOpen)
            }
            updateToolbarUi()
        }

        btnToolEraser.setOnClickListener {
            if (activeTool != ActiveTool.ERASER) {
                activeTool = ActiveTool.ERASER
                setPenPopupOpen(false)
                setEraserPopupOpen(false)
            } else {
                val nextOpen = !isEraserPopupOpen
                setEraserPopupOpen(nextOpen)
                if (nextOpen) {
                    dryInkView.showCenteredEraserPreview(eraserRadiusPx(), activeEraserSize.label, 900L)
                }
            }
            updateToolbarUi()
        }

        // Eraser Size Popup
        btnEraserSmall.setOnClickListener { selectEraserSize(EraserSizePreset.SMALL) }
        btnEraserMedium.setOnClickListener { selectEraserSize(EraserSizePreset.MEDIUM) }
        btnEraserLarge.setOnClickListener { selectEraserSize(EraserSizePreset.LARGE) }

        btnUndo.setOnClickListener { dryInkView.undo() }
        btnSwitchToText.setOnClickListener { setTextMode(true) }
        btnSaveInk.setOnClickListener { saveMemo(closeAfter = false, silentEmpty = false) }

        // Pen Options Popup
        btnPopupPen.setOnClickListener {
            activeTool = ActiveTool.PEN
            lastInkTool = ActiveTool.PEN
            updateToolbarUi()
        }

        btnPopupHighlighter.setOnClickListener {
            activeTool = ActiveTool.HIGHLIGHTER
            lastInkTool = ActiveTool.HIGHLIGHTER
            updateToolbarUi()
        }

        for ((swatchView, color) in colorSwatches) {
            swatchView.setOnClickListener {
                activeColor = color
                if (activeTool == ActiveTool.ERASER) {
                    activeTool = lastInkTool
                }
                setPenPopupOpen(false)
                updateToolbarUi()
            }
        }

        btnSizeSmall.setOnClickListener { selectBrushSize(BrushSizePreset.SMALL) }
        btnSizeMedium.setOnClickListener { selectBrushSize(BrushSizePreset.MEDIUM) }
        btnSizeLarge.setOnClickListener { selectBrushSize(BrushSizePreset.LARGE) }

        btnRedo.setOnClickListener { dryInkView.redo() }
        btnClearInk.setOnClickListener {
            inProgressStrokesView.cancelUnfinishedStrokes()
            inFlightToolKinds.clear()
            dryInkView.clearCanvas()
            setPenPopupOpen(false)
            resetSessionIfEmpty()
            showStatusPill("Cleared")
        }

        // Text Mode Bar
        btnTextSize.setOnClickListener {
            val next = activeTextSize.next()
            applyTextSize(next, announce = true)
        }

        btnSwitchToInk.setOnClickListener { setTextMode(false) }

        btnClearText.setOnClickListener {
            if (etQuickText.text.isNotEmpty()) {
                etQuickText.setText("")
            }
            resetSessionIfEmpty()
            showStatusPill("Cleared")
        }

        btnSaveText.setOnClickListener { saveMemo(closeAfter = false, silentEmpty = false) }
    }

    private fun selectBrushSize(preset: BrushSizePreset) {
        activeBrushSize = preset
        updateToolbarUi()
        showStatusPill("Brush: ${preset.label}")
    }

    private fun selectEraserSize(preset: EraserSizePreset) {
        activeEraserSize = preset
        prefs.eraserSizePreset = preset.label
        updateToolbarUi()
        dryInkView.showCenteredEraserPreview(eraserRadiusPx(), preset.label, 900L)
        showStatusPill("Eraser: ${preset.label}")
    }

    private fun applyTextSize(preset: TextSizePreset, announce: Boolean) {
        activeTextSize = preset
        prefs.textFontSizePreset = preset.label
        etQuickText.setTextSize(TypedValue.COMPLEX_UNIT_SP, preset.sp)
        btnTextSize.text = "A ${preset.label}"
        if (announce) {
            showStatusPill("Font: ${preset.label} (${preset.sp.toInt()}sp)")
        }
    }

    private fun setPenPopupOpen(open: Boolean) {
        isPenPopupOpen = open && !isTextMode
        penOptionsPopup.visibility = if (isPenPopupOpen) View.VISIBLE else View.GONE
        if (isPenPopupOpen) {
            isEraserPopupOpen = false
            eraserOptionsPopup.visibility = View.GONE
        }
    }

    private fun setEraserPopupOpen(open: Boolean) {
        isEraserPopupOpen = open && !isTextMode
        eraserOptionsPopup.visibility = if (isEraserPopupOpen) View.VISIBLE else View.GONE
        if (isEraserPopupOpen) {
            isPenPopupOpen = false
            penOptionsPopup.visibility = View.GONE
        }
    }

    private fun setTextMode(enabled: Boolean) {
        isTextMode = enabled
        setPenPopupOpen(false)
        setEraserPopupOpen(false)
        if (enabled) {
            dryInkView.clearOverlays()
        }
        quickTextContainer.visibility = if (enabled) View.VISIBLE else View.GONE
        inkBarRow.visibility = if (enabled) View.GONE else View.VISIBLE
        textBarRow.visibility = if (enabled) View.VISIBLE else View.GONE

        if (enabled) {
            inProgressStrokesView.cancelUnfinishedStrokes()
            inFlightToolKinds.clear()
            pendingShowIme = true
            etQuickText.isFocusableInTouchMode = true
            etQuickText.requestFocus()
            etQuickText.setSelection(etQuickText.text?.length ?: 0)
            etQuickText.post { showImeNow() }
            etQuickText.removeCallbacks(imeFallbackRunnable)
            etQuickText.postDelayed(imeFallbackRunnable, 180L)
        } else {
            pendingShowIme = false
            etQuickText.removeCallbacks(imeFallbackRunnable)
            hideImeNow()
            etQuickText.clearFocus()
        }
        Log.i(TAG, "Mode switched: isTextMode=$isTextMode")
    }

    private fun showImeNow() {
        if (!isTextMode) return
        etQuickText.requestFocus()
        WindowInsetsControllerCompat(window, etQuickText).show(WindowInsetsCompat.Type.ime())
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.showSoftInput(etQuickText, InputMethodManager.SHOW_IMPLICIT)
    }

    private fun hideImeNow() {
        WindowInsetsControllerCompat(window, etQuickText).hide(WindowInsetsCompat.Type.ime())
        val imm = getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(etQuickText.windowToken, 0)
    }

    private fun resetSessionIfEmpty() {
        if (!hasMemoContent()) {
            sessionBaseName = null
            sessionCreatedDate = null
            isDirty = false
        }
    }

    private fun handleCanvasHoverEvent(event: MotionEvent): Boolean {
        if (isTextMode) {
            dryInkView.hideHoverCursor()
            return false
        }

        when (event.actionMasked) {
            MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                val toolType = event.getToolType(0)
                if (toolType != MotionEvent.TOOL_TYPE_STYLUS && toolType != MotionEvent.TOOL_TYPE_ERASER) {
                    dryInkView.hideHoverCursor()
                    return false
                }
                val hoveringAsEraser = shouldErase(event, toolType)
                val radiusPx = if (hoveringAsEraser) eraserRadiusPx() else brushHoverRadiusPx()
                dryInkView.updateHoverCursor(
                    x = event.x,
                    y = event.y,
                    isEraser = hoveringAsEraser,
                    radiusPx = radiusPx,
                    colorArgb = activeColor,
                    isHighlighter = activeTool == ActiveTool.HIGHLIGHTER
                )
                return true
            }

            MotionEvent.ACTION_HOVER_EXIT -> {
                dryInkView.hideHoverCursor()
                return true
            }
        }
        return false
    }

    private fun handleCanvasMotionEvent(view: View, event: MotionEvent): Boolean {
        if (isTextMode) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (isPenPopupOpen) {
                    setPenPopupOpen(false)
                }
                if (isEraserPopupOpen) {
                    setEraserPopupOpen(false)
                }
                dryInkView.hideHoverCursor()
                dryInkView.hideCenteredEraserPreview()

                val pointerIndex = event.actionIndex
                val toolType = event.getToolType(pointerIndex)
                if (!isAllowedInputTool(toolType)) {
                    // Strict palm rejection: ignore non-stylus touch when finger drawing is OFF.
                    return false
                }

                // Request unbuffered 120Hz stylus dispatch for minimum end-to-end latency.
                view.requestUnbufferedDispatch(event)
                activePointerId = event.getPointerId(pointerIndex)

                val useEraser = shouldErase(event, toolType)
                if (useEraser) {
                    isErasingGesture = true
                    val x = event.getX(pointerIndex)
                    val y = event.getY(pointerIndex)
                    lastEraseX = x
                    lastEraseY = y
                    val radius = eraserRadiusPx()
                    dryInkView.beginEraseGesture(radius)
                    dryInkView.eraseAlongSegment(x, y, x, y, radius)
                    return true
                }

                isErasingGesture = false
                motionEventPredictor.record(event)
                val toolKind = if (activeTool == ActiveTool.HIGHLIGHTER) ToolKind.HIGHLIGHTER else ToolKind.PEN
                val brush = buildCurrentBrush(toolKind)
                val strokeId = inProgressStrokesView.startStroke(event, activePointerId, brush)
                activeStrokeId = strokeId
                inFlightToolKinds[strokeId] = toolKind
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) return false
                val pointerIndex = event.findPointerIndex(activePointerId)
                if (pointerIndex < 0) return false
                val toolType = event.getToolType(pointerIndex)

                // Support pressing S Pen side button mid-gesture to switch cleanly to eraser.
                if (!isErasingGesture && shouldErase(event, toolType)) {
                    activeStrokeId?.let { id ->
                        inProgressStrokesView.cancelStroke(id, event)
                        inFlightToolKinds.remove(id)
                    }
                    activeStrokeId = null
                    isErasingGesture = true
                    lastEraseX = event.getX(pointerIndex)
                    lastEraseY = event.getY(pointerIndex)
                    dryInkView.beginEraseGesture(eraserRadiusPx())
                }

                if (isErasingGesture) {
                    val radius = eraserRadiusPx()
                    for (h in 0 until event.historySize) {
                        val hx = event.getHistoricalX(pointerIndex, h)
                        val hy = event.getHistoricalY(pointerIndex, h)
                        dryInkView.eraseAlongSegment(lastEraseX, lastEraseY, hx, hy, radius)
                        lastEraseX = hx
                        lastEraseY = hy
                    }
                    val cx = event.getX(pointerIndex)
                    val cy = event.getY(pointerIndex)
                    dryInkView.eraseAlongSegment(lastEraseX, lastEraseY, cx, cy, radius)
                    lastEraseX = cx
                    lastEraseY = cy
                    return true
                }

                val strokeId = activeStrokeId ?: return false
                motionEventPredictor.record(event)
                val predicted = motionEventPredictor.predict()
                try {
                    inProgressStrokesView.addToStroke(event, activePointerId, strokeId, predicted)
                } finally {
                    predicted?.recycle()
                }
                return true
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                if (activePointerId == MotionEvent.INVALID_POINTER_ID) return false
                val liftedId = event.getPointerId(event.actionIndex)
                if (liftedId != activePointerId) return true

                if (isErasingGesture) {
                    dryInkView.endEraseGesture()
                } else {
                    activeStrokeId?.let { id ->
                        motionEventPredictor.record(event)
                        inProgressStrokesView.finishStroke(event, activePointerId, id)
                    }
                }
                resetActivePointer()
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                if (isErasingGesture) {
                    dryInkView.endEraseGesture()
                } else {
                    activeStrokeId?.let { id ->
                        inProgressStrokesView.cancelStroke(id, event)
                        inFlightToolKinds.remove(id)
                    }
                }
                resetActivePointer()
                return true
            }
        }
        return false
    }

    private fun resetActivePointer() {
        activePointerId = MotionEvent.INVALID_POINTER_ID
        activeStrokeId = null
        isErasingGesture = false
    }

    private fun isAllowedInputTool(toolType: Int): Boolean {
        if (toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER) {
            return true
        }
        // Strict palm rejection: only allow finger when explicitly enabled in Settings.
        return prefs.allowFingerDrawing && toolType == MotionEvent.TOOL_TYPE_FINGER
    }

    private fun shouldErase(event: MotionEvent, toolType: Int): Boolean {
        if (activeTool == ActiveTool.ERASER) return true
        if (toolType == MotionEvent.TOOL_TYPE_ERASER) return true
        return (event.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0
    }

    private fun eraserRadiusPx(): Float =
        activeEraserSize.radiusDp * resources.displayMetrics.density

    private fun brushHoverRadiusPx(): Float {
        val density = resources.displayMetrics.density
        val scale = (density / 2.5f).coerceAtLeast(1f)
        return if (activeTool == ActiveTool.HIGHLIGHTER) {
            (activeBrushSize.highlighterPx * scale * 0.5f).coerceAtLeast(5f * density)
        } else {
            (activeBrushSize.penPx * scale * 0.5f).coerceAtLeast(2.5f * density)
        }
    }

    private fun buildCurrentBrush(toolKind: ToolKind, colorOverride: Int = activeColor): Brush {
        val density = resources.displayMetrics.density
        return when (toolKind) {
            ToolKind.HIGHLIGHTER -> {
                val translucentColor = (colorOverride and 0x00FFFFFF) or (0x66 shl 24)
                Brush.createWithColorIntArgb(
                    family = StockBrushes.highlighter(),
                    colorIntArgb = translucentColor,
                    size = activeBrushSize.highlighterPx * (density / 2.5f).coerceAtLeast(1f),
                    epsilon = 0.1f
                )
            }
            ToolKind.PEN -> {
                Brush.createWithColorIntArgb(
                    family = StockBrushes.pressurePen(),
                    colorIntArgb = colorOverride,
                    size = activeBrushSize.penPx * (density / 2.5f).coerceAtLeast(1f),
                    epsilon = 0.1f
                )
            }
        }
    }

    override fun onStrokesFinished(strokes: Map<InProgressStrokeId, Stroke>) {
        if (strokes.isEmpty()) return
        val converted = ArrayList<MemoStroke>(strokes.size)
        for ((id, inkStroke) in strokes) {
            val kind = inFlightToolKinds.remove(id) ?: ToolKind.PEN
            converted.add(DryInkView.fromInkStroke(inkStroke, kind))
        }
        dryInkView.addFinishedStrokes(converted)
        val finishedIds = strokes.keys.toSet()
        // Wait until DryInkView actually draws the committed strokes before clearing wet layer.
        dryInkView.runAfterNextDraw {
            inProgressStrokesView.removeFinishedStrokes(finishedIds)
        }
    }

    /**
     * Diagnostic hook (`ACTION_TEST_DRAW_PREVIEW` / `EXTRA_TEST_DRAW`) that feeds real synthetic
     * stylus inputs through `InProgressStrokesView -> onStrokesFinished -> DryInkView.onDraw`
     * so QA can pixel-verify dry ink visibility via `screencap`.
     */
    private fun scheduleDiagnosticTestDraw() {
        dryInkView.post {
            if (isTextMode) setTextMode(false)
            val w = dryInkView.width.takeIf { it > 100 }?.toFloat() ?: resources.displayMetrics.widthPixels.toFloat()
            val h = dryInkView.height.takeIf { it > 100 }?.toFloat() ?: resources.displayMetrics.heightPixels.toFloat()

            try {
                injectSyntheticStroke(
                    brush = buildCurrentBrush(ToolKind.PEN, COLOR_WHITE),
                    toolKind = ToolKind.PEN,
                    startX = w * 0.18f,
                    endX = w * 0.82f,
                    baseY = h * 0.36f,
                    amplitudeY = h * 0.05f
                )
                injectSyntheticStroke(
                    brush = buildCurrentBrush(ToolKind.PEN, COLOR_CYAN),
                    toolKind = ToolKind.PEN,
                    startX = w * 0.22f,
                    endX = w * 0.78f,
                    baseY = h * 0.48f,
                    amplitudeY = -h * 0.04f
                )
                inProgressStrokesView.flush(500, TimeUnit.MILLISECONDS, false)
                dryInkView.invalidate()
                Log.i(TAG, "ACTION_TEST_DRAW_PREVIEW complete: dryStrokes=${dryInkView.strokeCount}")
            } catch (e: Exception) {
                Log.e(TAG, "ACTION_TEST_DRAW_PREVIEW failed", e)
            }
        }
    }

    private fun injectSyntheticStroke(
        brush: Brush,
        toolKind: ToolKind,
        startX: Float,
        endX: Float,
        baseY: Float,
        amplitudeY: Float
    ) {
        val steps = 28
        val startInput = StrokeInput.create(
            x = startX,
            y = baseY,
            elapsedTimeMillis = 0L,
            toolType = InputToolType.STYLUS,
            pressure = 0.65f
        )
        val strokeId = inProgressStrokesView.startStroke(startInput, brush)
        inFlightToolKinds[strokeId] = toolKind

        val batch = MutableStrokeInputBatch()
        for (i in 1 until steps) {
            val t = i.toFloat() / steps.toFloat()
            val x = startX + (endX - startX) * t
            val y = baseY + sin(t * Math.PI * 2.0).toFloat() * amplitudeY
            batch.add(
                type = InputToolType.STYLUS,
                x = x,
                y = y,
                elapsedTimeMillis = i * 8L,
                pressure = (0.45f + 0.45f * sin(t * Math.PI).toFloat()).coerceIn(0.2f, 0.95f)
            )
        }
        inProgressStrokesView.addToStroke(batch, strokeId)

        val endInput = StrokeInput.create(
            x = endX,
            y = baseY,
            elapsedTimeMillis = steps * 8L,
            toolType = InputToolType.STYLUS,
            pressure = 0.55f
        )
        inProgressStrokesView.finishStroke(endInput, strokeId)
    }

    private fun handlePenInserted() {
        if (isClosingOnPenInsert) return
        isClosingOnPenInsert = true
        Log.i(TAG, "ACTION_PEN_INSERTED received (autoSave=${prefs.autoSaveOnPenInsert}, dirty=$isDirty)")

        // Flush any still-wet ink strokes before inspecting/saving.
        try {
            inProgressStrokesView.flush(200, TimeUnit.MILLISECONDS, false)
        } catch (e: Exception) {
            Log.w(TAG, "flush() warning on pen insert: ${e.message}")
        }

        if (prefs.autoSaveOnPenInsert && isDirty && hasMemoContent()) {
            saveMemo(closeAfter = true, silentEmpty = true)
        } else {
            finishAndRemoveTask()
        }
    }

    private fun hasMemoContent(): Boolean =
        dryInkView.hasStrokes || etQuickText.text.toString().isNotBlank()

    private fun saveMemo(closeAfter: Boolean, silentEmpty: Boolean) {
        try {
            inProgressStrokesView.flush(200, TimeUnit.MILLISECONDS, false)
        } catch (_: Exception) {
        }

        val capturedStrokes = dryInkView.snapshotCapturedStrokes()
        val quickText = etQuickText.text.toString()

        if (capturedStrokes.isEmpty() && quickText.isBlank()) {
            if (!silentEmpty) {
                showStatusPill(getString(R.string.nothing_to_save))
            }
            if (closeAfter) finishAndRemoveTask()
            return
        }

        try {
            val createdAt = sessionCreatedDate ?: Date().also { sessionCreatedDate = it }
            val result = VaultWriter.exportMemo(
                context = this,
                prefs = prefs,
                strokes = capturedStrokes,
                quickText = quickText,
                now = createdAt,
                existingBaseName = sessionBaseName
            )
            sessionBaseName = result.baseName
            isDirty = false
            Log.i(
                TAG,
                "Saved memo (base=${result.baseName}, files=${result.writtenFiles.size}, saf=${result.usedSaf}): ${result.writtenFiles}"
            )
            if (closeAfter) {
                Toast.makeText(this, R.string.saved_toast, Toast.LENGTH_SHORT).show()
                finishAndRemoveTask()
            } else {
                showStatusPill("${getString(R.string.saved_toast)} ✓")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save memo", e)
            val msg = "${getString(R.string.save_failed)}: ${e.message}"
            showStatusPill(msg)
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            if (closeAfter) {
                isClosingOnPenInsert = false
            }
        }
    }

    private fun showStatusPill(message: String) {
        tvStatusPill.removeCallbacks(hidePillRunnable)
        tvStatusPill.text = message
        tvStatusPill.visibility = View.VISIBLE
        tvStatusPill.postDelayed(hidePillRunnable, 2200L)
    }

    private fun updateToolbarUi() {
        val d = resources.displayMetrics.density

        // Ink Bar: Pen/Color chip
        val isInkToolActive = activeTool != ActiveTool.ERASER
        btnPenOptions.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 17f * d
            setColor(if (isInkToolActive) Color.parseColor("#2A2A36") else Color.parseColor("#1E1E27"))
            if (isInkToolActive) {
                setStroke((1.5f * d).toInt(), activeColor)
            }
        }
        viewActiveColorDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(activeColor)
            setStroke((1f * d).toInt(), Color.parseColor("#66FFFFFF"))
        }
        tvPenLabel.text = if (lastInkTool == ActiveTool.HIGHLIGHTER) "Hi" else "Pen"
        tvPenLabel.setTextColor(if (isInkToolActive) Color.WHITE else Color.parseColor("#9E9EA8"))

        styleToolChip(btnToolEraser, activeTool == ActiveTool.ERASER, COLOR_RED, d)
        styleToolChip(btnSaveInk, true, COLOR_GREEN, d)
        styleToolChip(btnSaveText, true, COLOR_GREEN, d)

        // Text Mode size chip
        btnTextSize.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 17f * d
            setColor(Color.parseColor("#262632"))
            setStroke((1f * d).toInt(), Color.parseColor("#33FFFFFF"))
        }

        // Pen Popup: Tool + Brush Size + Colors
        styleToolChip(btnPopupPen, lastInkTool == ActiveTool.PEN && activeTool != ActiveTool.ERASER, COLOR_CYAN, d)
        styleToolChip(
            btnPopupHighlighter,
            lastInkTool == ActiveTool.HIGHLIGHTER && activeTool != ActiveTool.ERASER,
            COLOR_YELLOW,
            d
        )

        styleSizePill(btnSizeSmall, activeBrushSize == BrushSizePreset.SMALL, d)
        styleSizePill(btnSizeMedium, activeBrushSize == BrushSizePreset.MEDIUM, d)
        styleSizePill(btnSizeLarge, activeBrushSize == BrushSizePreset.LARGE, d)

        styleEraserSizeChip(btnEraserSmall, dotEraserSmall, tvEraserSmall, activeEraserSize == EraserSizePreset.SMALL, d)
        styleEraserSizeChip(btnEraserMedium, dotEraserMedium, tvEraserMedium, activeEraserSize == EraserSizePreset.MEDIUM, d)
        styleEraserSizeChip(btnEraserLarge, dotEraserLarge, tvEraserLarge, activeEraserSize == EraserSizePreset.LARGE, d)

        for ((view, color) in colorSwatches) {
            val selected = color == activeColor && activeTool != ActiveTool.ERASER
            view.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
                if (selected) {
                    setStroke((2.5f * d).toInt(), COLOR_CYAN)
                } else {
                    setStroke((1f * d).toInt(), Color.parseColor("#55FFFFFF"))
                }
            }
            val scale = if (selected) 1.15f else 0.92f
            view.scaleX = scale
            view.scaleY = scale
        }

        updateUndoRedoUi()
    }

    private fun styleToolChip(view: TextView, selected: Boolean, accentColor: Int, density: Float) {
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 17f * density
            if (selected) {
                setColor(accentColor)
            } else {
                setColor(Color.parseColor("#22222C"))
            }
        }
        view.setTextColor(if (selected) Color.BLACK else Color.parseColor("#C8C8D2"))
    }

    private fun styleSizePill(view: TextView, selected: Boolean, density: Float) {
        view.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            if (selected) {
                setColor(COLOR_CYAN)
            } else {
                setColor(Color.parseColor("#262632"))
                setStroke((1f * density).toInt(), Color.parseColor("#33FFFFFF"))
            }
        }
        view.setTextColor(if (selected) Color.BLACK else Color.parseColor("#C8C8D2"))
    }

    private fun styleEraserSizeChip(
        container: View,
        dot: View,
        label: TextView,
        selected: Boolean,
        density: Float
    ) {
        container.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 17f * density
            if (selected) {
                setColor(Color.argb(0x38, 0xFF, 0xD5, 0x4F))
                setStroke((1.5f * density).toInt(), COLOR_YELLOW)
            } else {
                setColor(Color.parseColor("#262632"))
                setStroke((1f * density).toInt(), Color.parseColor("#33FFFFFF"))
            }
        }
        dot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            if (selected) {
                setColor(Color.argb(0x40, 0xFF, 0xD5, 0x4F))
                setStroke((1.5f * density).toInt(), COLOR_YELLOW)
            } else {
                setColor(Color.TRANSPARENT)
                setStroke((1.5f * density).toInt(), Color.parseColor("#9E9EA8"))
            }
        }
        label.setTextColor(if (selected) COLOR_YELLOW else Color.parseColor("#C8C8D2"))
    }

    private fun updateUndoRedoUi() {
        btnUndo.alpha = if (dryInkView.canUndo) 1.0f else 0.35f
        btnRedo.alpha = if (dryInkView.canRedo) 1.0f else 0.35f
        btnUndo.isEnabled = dryInkView.canUndo
        btnRedo.isEnabled = dryInkView.canRedo
    }

    companion object {
        const val TAG = "SpenMemo"
        const val ACTION_PEN_INSERTED = "com.akram.spenmemo.ACTION_PEN_INSERTED"
        const val ACTION_TEST_DRAW_PREVIEW = "com.akram.spenmemo.ACTION_TEST_DRAW_PREVIEW"
        const val EXTRA_TEST_DRAW = "com.akram.spenmemo.EXTRA_TEST_DRAW"
        const val EXTRA_FROM_SPEN_DETACH = "com.akram.spenmemo.EXTRA_FROM_SPEN_DETACH"

        /**
         * Foreground guard checked by [com.akram.spenmemo.spen.SpenBleService] so holding the
         * S Pen side button to erase ink never triggers BLE media/system actions.
         */
        val isForegroundActive = AtomicBoolean(false)

        internal fun resolveOpenInInkMode(
            flags: Int,
            fromSpenDetach: Boolean,
            useStylusMode: Boolean,
            testDraw: Boolean
        ): Boolean = when {
            testDraw || fromSpenDetach -> true
            (flags and Intent.FLAG_ACTIVITY_NEW_DOCUMENT) != 0 -> false
            else -> useStylusMode
        }

        private const val COLOR_WHITE = 0xFFFFFFFF.toInt()
        private const val COLOR_YELLOW = 0xFFFFD54F.toInt()
        private const val COLOR_CYAN = 0xFF4DD0E1.toInt()
        private const val COLOR_RED = 0xFFEF5350.toInt()
        private const val COLOR_GREEN = 0xFF81C784.toInt()
    }
}

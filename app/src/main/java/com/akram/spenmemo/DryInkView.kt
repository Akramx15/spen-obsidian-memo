package com.akram.spenmemo

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.util.Log
import android.view.View
import androidx.ink.geometry.AffineTransform
import androidx.ink.geometry.Intersection.intersects
import androidx.ink.geometry.MutableParallelogram
import androidx.ink.geometry.MutableSegment
import androidx.ink.geometry.MutableVec
import androidx.ink.rendering.android.canvas.CanvasStrokeRenderer
import androidx.ink.strokes.Stroke
import androidx.ink.strokes.StrokeInput
import java.util.UUID
import kotlin.math.hypot
import kotlin.math.max

data class MemoStroke(
    val inkStroke: Stroke,
    val captured: CapturedStroke
)

/**
 * Dry-ink rendering surface backed by Jetpack Ink CanvasPathRenderer (`forcePathRendering = true`)
 * with deterministic Canvas Path fallback, ink-geometry intersection eraser, and full Undo/Redo.
 *
 * NOTE: `forcePathRendering = true` is REQUIRED on Android 16/17 + Adreno 740 HWUI Vulkan where
 * `Canvas.drawMesh()` (`forcePathRendering = false`) can render completely blank dry strokes.
 */
class DryInkView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private sealed interface HistoryAction {
        data class Add(val strokes: List<MemoStroke>) : HistoryAction
        data class Remove(val indexed: List<Pair<Int, MemoStroke>>) : HistoryAction
        data class Clear(val previous: List<MemoStroke>) : HistoryAction
    }

    // Force path rendering (`CanvasPathRenderer`) so strokes render via standard HWUI drawPath().
    private val strokeRenderer: CanvasStrokeRenderer = CanvasStrokeRenderer.create(true)
    private val identityMatrix = Matrix()

    private val strokes = mutableListOf<MemoStroke>()
    private val undoStack = ArrayDeque<HistoryAction>()
    private val redoStack = ArrayDeque<HistoryAction>()
    private val afterNextDrawCallbacks = mutableListOf<Runnable>()

    // Fallback Paint & Path for single-point taps or any stroke without renderable outlines.
    private val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fallbackDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val fallbackPath = Path()

    private val density = resources.displayMetrics.density

    // Active eraser swipe batch so one drag = one Undo step.
    private val pendingErased = mutableListOf<Pair<Int, MemoStroke>>()
    private var eraserCursorX = -1f
    private var eraserCursorY = -1f
    private var eraserCursorRadius = 26f * density
    private var isDragErasingCursorVisible = false
    private var lastLoggedStrokeCount = -1

    // S Pen hover indicator state (eraser circle or subtle pen/highlighter dot).
    private var isHoverCursorVisible = false
    private var hoverX = -1f
    private var hoverY = -1f
    private var hoverIsEraser = false
    private var hoverRadiusPx = 6f * density
    private var hoverColorArgb = Color.WHITE
    private var hoverIsHighlighter = false

    // Centered transient eraser size preview ring (~900ms when changing S/M/L).
    private var isCenteredPreviewVisible = false
    private var centeredPreviewRadiusPx = 26f * density
    private var centeredPreviewLabel = "M"
    private val hideCenteredPreviewRunnable = Runnable {
        if (isCenteredPreviewVisible) {
            isCenteredPreviewVisible = false
            invalidate()
        }
    }

    private val eraserFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(0x28, 0xFF, 0xD5, 0x4F) // #28FFD54F
        style = Paint.Style.FILL
    }

    private val eraserRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFD54F.toInt() // Bright #FFFFD54F 2.5dp ring
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
    }

    private val eraserInnerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(0xCC, 0xFF, 0xFF, 0xFF) // Crisp inner white highlight
        style = Paint.Style.STROKE
        strokeWidth = 1.0f * density
    }

    private val hoverBrushFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val hoverBrushRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.4f * density
    }

    private val previewLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xEEFFD54F.toInt()
        textAlign = Paint.Align.CENTER
        textSize = 13f * density
        isFakeBoldText = true
    }

    // Reusable geometry objects to avoid allocations during 120Hz eraser drags.
    private val scratchStart = MutableVec()
    private val scratchEnd = MutableVec()
    private val scratchSegment = MutableSegment(scratchStart, scratchEnd)
    private val scratchCapsule = MutableParallelogram()

    var onContentChanged: (() -> Unit)? = null

    val hasStrokes: Boolean
        get() = strokes.isNotEmpty()

    val strokeCount: Int
        get() = strokes.size

    val canUndo: Boolean
        get() = undoStack.isNotEmpty()

    val canRedo: Boolean
        get() = redoStack.isNotEmpty()

    fun addFinishedStrokes(newStrokes: List<MemoStroke>) {
        if (newStrokes.isEmpty()) return
        strokes.addAll(newStrokes)
        undoStack.addLast(HistoryAction.Add(newStrokes))
        redoStack.clear()
        invalidate()
        onContentChanged?.invoke()
    }

    /**
     * Runs [action] immediately after the next `onDraw()` pass completes so wet-to-dry handoff
     * never leaves a blank frame or removes wet strokes before dry strokes are drawn.
     */
    fun runAfterNextDraw(action: Runnable) {
        if (!isAttachedToWindow || visibility != VISIBLE) {
            action.run()
            return
        }
        afterNextDrawCallbacks.add(action)
        invalidate()
    }

    fun beginEraseGesture(radiusPx: Float) {
        pendingErased.clear()
        eraserCursorRadius = radiusPx
        hideCenteredEraserPreview()
    }

    fun eraseAlongSegment(x0: Float, y0: Float, x1: Float, y1: Float, radiusPx: Float): Boolean {
        eraserCursorX = x1
        eraserCursorY = y1
        eraserCursorRadius = radiusPx
        isDragErasingCursorVisible = true

        val dist = hypot(x1 - x0, y1 - y0)
        val eraserShape = if (dist < 0.5f) {
            scratchStart.x = x1
            scratchStart.y = y1
            scratchCapsule.populateFromCenterAndDimensions(
                scratchStart,
                radiusPx * 2f,
                radiusPx * 2f
            )
        } else {
            scratchStart.x = x0
            scratchStart.y = y0
            scratchEnd.x = x1
            scratchEnd.y = y1
            scratchCapsule.populateFromSegmentAndPadding(scratchSegment, radiusPx)
        }

        var erasedAny = false
        for (i in strokes.lastIndex downTo 0) {
            val candidate = strokes[i]
            if (candidate.inkStroke.shape.intersects(eraserShape, AffineTransform.IDENTITY)) {
                strokes.removeAt(i)
                pendingErased.add(i to candidate)
                erasedAny = true
            }
        }

        invalidate()
        if (erasedAny) {
            onContentChanged?.invoke()
        }
        return erasedAny
    }

    fun endEraseGesture() {
        isDragErasingCursorVisible = false
        if (pendingErased.isNotEmpty()) {
            undoStack.addLast(HistoryAction.Remove(pendingErased.toList()))
            redoStack.clear()
            pendingErased.clear()
            onContentChanged?.invoke()
        }
        invalidate()
    }

    fun updateHoverCursor(
        x: Float,
        y: Float,
        isEraser: Boolean,
        radiusPx: Float,
        colorArgb: Int,
        isHighlighter: Boolean
    ) {
        hoverX = x
        hoverY = y
        hoverIsEraser = isEraser
        hoverRadiusPx = radiusPx
        hoverColorArgb = colorArgb
        hoverIsHighlighter = isHighlighter
        isHoverCursorVisible = true
        invalidate()
    }

    fun hideHoverCursor() {
        if (!isHoverCursorVisible) return
        isHoverCursorVisible = false
        invalidate()
    }

    fun showCenteredEraserPreview(radiusPx: Float, label: String, durationMs: Long = 900L) {
        removeCallbacks(hideCenteredPreviewRunnable)
        centeredPreviewRadiusPx = radiusPx
        centeredPreviewLabel = label
        isCenteredPreviewVisible = true
        invalidate()
        postDelayed(hideCenteredPreviewRunnable, durationMs)
    }

    fun hideCenteredEraserPreview() {
        removeCallbacks(hideCenteredPreviewRunnable)
        if (isCenteredPreviewVisible) {
            isCenteredPreviewVisible = false
            invalidate()
        }
    }

    fun clearOverlays() {
        removeCallbacks(hideCenteredPreviewRunnable)
        val changed = isHoverCursorVisible || isCenteredPreviewVisible || isDragErasingCursorVisible
        isHoverCursorVisible = false
        isCenteredPreviewVisible = false
        isDragErasingCursorVisible = false
        if (changed) invalidate()
    }

    fun undo(): Boolean {
        val action = undoStack.removeLastOrNull() ?: return false
        when (action) {
            is HistoryAction.Add -> {
                strokes.removeAll(action.strokes.toSet())
            }
            is HistoryAction.Remove -> {
                // Re-insert in reverse removal order to restore exact z-order.
                for ((index, stroke) in action.indexed.asReversed()) {
                    val safeIdx = index.coerceIn(0, strokes.size)
                    strokes.add(safeIdx, stroke)
                }
            }
            is HistoryAction.Clear -> {
                strokes.clear()
                strokes.addAll(action.previous)
            }
        }
        redoStack.addLast(action)
        invalidate()
        onContentChanged?.invoke()
        return true
    }

    fun redo(): Boolean {
        val action = redoStack.removeLastOrNull() ?: return false
        when (action) {
            is HistoryAction.Add -> {
                strokes.addAll(action.strokes)
            }
            is HistoryAction.Remove -> {
                val toRemove = action.indexed.map { it.second }.toSet()
                strokes.removeAll(toRemove)
            }
            is HistoryAction.Clear -> {
                strokes.clear()
            }
        }
        undoStack.addLast(action)
        invalidate()
        onContentChanged?.invoke()
        return true
    }

    fun clearCanvas() {
        if (strokes.isEmpty()) return
        undoStack.addLast(HistoryAction.Clear(strokes.toList()))
        redoStack.clear()
        strokes.clear()
        invalidate()
        onContentChanged?.invoke()
    }

    fun snapshotCapturedStrokes(): List<CapturedStroke> = strokes.map { it.captured }

    override fun onDetachedFromWindow() {
        removeCallbacks(hideCenteredPreviewRunnable)
        drainAfterDrawCallbacksImmediately()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.BLACK)

        var pathRenderedCount = 0
        var fallbackRenderedCount = 0

        // Draw highlighters first so ink lines stay razor-sharp on top.
        for (item in strokes) {
            if (item.captured.toolKind == ToolKind.HIGHLIGHTER) {
                if (drawMemoStroke(canvas, item)) pathRenderedCount++ else fallbackRenderedCount++
            }
        }
        for (item in strokes) {
            if (item.captured.toolKind != ToolKind.HIGHLIGHTER) {
                if (drawMemoStroke(canvas, item)) pathRenderedCount++ else fallbackRenderedCount++
            }
        }

        if (isDragErasingCursorVisible) {
            drawEraserCircle(canvas, eraserCursorX, eraserCursorY, eraserCursorRadius)
        } else if (isHoverCursorVisible) {
            if (hoverIsEraser) {
                drawEraserCircle(canvas, hoverX, hoverY, hoverRadiusPx)
            } else {
                drawBrushHoverIndicator(canvas, hoverX, hoverY, hoverRadiusPx, hoverColorArgb, hoverIsHighlighter)
            }
        }

        if (isCenteredPreviewVisible && !isDragErasingCursorVisible && width > 0 && height > 0) {
            val cx = width * 0.5f
            val cy = height * 0.44f
            drawEraserCircle(canvas, cx, cy, centeredPreviewRadiusPx)
            val textBaseline = cy - (previewLabelPaint.descent() + previewLabelPaint.ascent()) * 0.5f
            canvas.drawText(centeredPreviewLabel, cx, textBaseline, previewLabelPaint)
        }

        if (strokes.size != lastLoggedStrokeCount) {
            lastLoggedStrokeCount = strokes.size
            Log.i(
                MemoActivity.TAG,
                "DryInkView.onDraw: strokes=${strokes.size} pathRenderer=$pathRenderedCount fallback=$fallbackRenderedCount"
            )
        }

        if (afterNextDrawCallbacks.isNotEmpty()) {
            val callbacks = afterNextDrawCallbacks.toList()
            afterNextDrawCallbacks.clear()
            post {
                for (cb in callbacks) {
                    cb.run()
                }
            }
        }
    }

    private fun drawEraserCircle(canvas: Canvas, cx: Float, cy: Float, radiusPx: Float) {
        canvas.drawCircle(cx, cy, radiusPx, eraserFillPaint)
        canvas.drawCircle(cx, cy, radiusPx, eraserRingPaint)
        val innerR = (radiusPx - 1.5f * density).coerceAtLeast(2f)
        canvas.drawCircle(cx, cy, innerR, eraserInnerRingPaint)
    }

    private fun drawBrushHoverIndicator(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        radiusPx: Float,
        colorArgb: Int,
        isHighlighter: Boolean
    ) {
        val rgb = colorArgb and 0x00FFFFFF
        val fillAlpha = if (isHighlighter) 0x38 else 0x55
        hoverBrushFillPaint.color = rgb or (fillAlpha shl 24)
        hoverBrushRingPaint.color = rgb or (0xDD shl 24)
        canvas.drawCircle(cx, cy, radiusPx, hoverBrushFillPaint)
        canvas.drawCircle(cx, cy, radiusPx, hoverBrushRingPaint)
    }

    private fun drawMemoStroke(canvas: Canvas, item: MemoStroke): Boolean {
        val shape = item.inkStroke.shape
        val hasOutline = shape.getRenderGroupCount() > 0 && shape.getOutlineCount(0) > 0
        if (hasOutline) {
            try {
                canvas.save()
                strokeRenderer.draw(canvas, item.inkStroke, identityMatrix)
                canvas.restore()
                return true
            } catch (e: Exception) {
                canvas.restore()
                Log.w(MemoActivity.TAG, "CanvasPathRenderer failed, falling back to Path: ${e.message}")
            }
        }
        drawCapturedStrokeFallback(canvas, item.captured)
        return false
    }

    private fun drawCapturedStrokeFallback(canvas: Canvas, stroke: CapturedStroke) {
        val pts = stroke.points
        if (pts.isEmpty()) return

        val alpha = (stroke.opacity.coerceIn(0.05f, 1.0f) * 255f).toInt().coerceIn(12, 255)
        val colorWithAlpha = (stroke.colorArgb and 0x00FFFFFF) or (alpha shl 24)
        val widthPx = max(2f, stroke.brushSizePx)

        if (pts.size == 1) {
            fallbackDotPaint.color = colorWithAlpha
            canvas.drawCircle(pts[0].x, pts[0].y, widthPx * 0.5f, fallbackDotPaint)
            return
        }

        fallbackPaint.color = colorWithAlpha
        fallbackPaint.strokeWidth = widthPx
        fallbackPath.reset()
        fallbackPath.moveTo(pts[0].x, pts[0].y)
        if (pts.size == 2) {
            fallbackPath.lineTo(pts[1].x, pts[1].y)
        } else {
            for (i in 1 until pts.size - 1) {
                val cx = pts[i].x
                val cy = pts[i].y
                val nx = pts[i + 1].x
                val ny = pts[i + 1].y
                fallbackPath.quadTo(cx, cy, (cx + nx) * 0.5f, (cy + ny) * 0.5f)
            }
            val last = pts.last()
            fallbackPath.lineTo(last.x, last.y)
        }
        canvas.drawPath(fallbackPath, fallbackPaint)
    }

    private fun drainAfterDrawCallbacksImmediately() {
        if (afterNextDrawCallbacks.isEmpty()) return
        val callbacks = afterNextDrawCallbacks.toList()
        afterNextDrawCallbacks.clear()
        for (cb in callbacks) {
            cb.run()
        }
    }

    companion object {
        fun fromInkStroke(inkStroke: Stroke, toolKind: ToolKind): MemoStroke {
            val inputs = inkStroke.inputs
            val count = inputs.size
            val scratch = StrokeInput()
            val pts = ArrayList<CapturedPoint>(count)
            for (i in 0 until count) {
                inputs.populate(i, scratch)
                val pressure = if (scratch.hasPressure) scratch.pressure else 0.5f
                pts.add(
                    CapturedPoint(
                        x = scratch.x,
                        y = scratch.y,
                        pressure = pressure,
                        timeMillis = scratch.elapsedTimeMillis
                    )
                )
            }
            val brush = inkStroke.brush
            val captured = CapturedStroke(
                id = UUID.randomUUID().toString(),
                points = pts,
                colorArgb = brush.colorIntArgb,
                brushSizePx = brush.size,
                toolKind = toolKind,
                opacity = if (toolKind == ToolKind.HIGHLIGHTER) 0.38f else 1.0f
            )
            return MemoStroke(inkStroke = inkStroke, captured = captured)
        }
    }
}

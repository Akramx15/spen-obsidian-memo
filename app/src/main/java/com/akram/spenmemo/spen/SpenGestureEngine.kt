package com.akram.spenmemo.spen

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * High-level S Pen button & air action gestures recognized by [SpenGestureEngine].
 */
enum class SpenGesture(val prefKeySuffix: String, val displayName: String) {
    SINGLE_CLICK("single_click", "1x Click"),
    DOUBLE_CLICK("double_click", "2x Click"),
    TRIPLE_CLICK("triple_click", "3x Click"),
    LONG_PRESS("long_press", "Long Press"),
    SWIPE_UP("swipe_up", "Swipe Up"),
    SWIPE_DOWN("swipe_down", "Swipe Down"),
    SWIPE_LEFT("swipe_left", "Swipe Left"),
    SWIPE_RIGHT("swipe_right", "Swipe Right"),
    CIRCLE_CW("circle_cw", "Circle CW"),
    CIRCLE_CCW("circle_ccw", "Circle CCW")
}

/**
 * Clock & timer abstraction so [SpenGestureEngine] stays 100% pure Kotlin and deterministically unit-testable.
 */
interface GestureScheduler {
    fun nowMs(): Long
    fun schedule(delayMs: Long, task: Runnable): Cancellable

    fun interface Cancellable {
        fun cancel()
    }
}

data class GestureConfig(
    val doubleClickWindowMs: Long = 380L,
    val longPressMs: Long = 550L,
    val minMotionPathLength: Float = 120f,
    val minSwipeNet: Float = 120f,
    val minSwipeStraightness: Float = 0.55f,
    val minCircleTurnRad: Double = Math.toRadians(270.0),
    val maxCircleNetRatio: Float = 0.50f,
    val continuousHoldMinNetY: Float = 110f,
    val continuousHoldVerticalDominance: Float = 1.35f,
    val continuousHoldRepeatMs: Long = 220L,
    val continuousHoldReverseDeltaY: Float = 120f
)

/**
 * S Pen button & air gesture state machine (permanent D015 single-shot fix + v2.1 continuous volume hold).
 *
 * Guarantees:
 * - Non-continuous gestures accumulate the full `(dx, dy)` path from `ButtonDown` (`0x03`) to `ButtonUp` (`0x00`) ->
 *   emits **at most 1 gesture per press-release**.
 * - Continuous volume hold (when [isContinuousHoldAction] is `true` for `SWIPE_UP` / `SWIPE_DOWN` and
 *   [airGesturesEnabled] is `true`): once a vertical flick crosses `|netY| >= 110f`, `|netY| > |netX| * 1.35f`,
 *   and straightness `>= 0.55f`, emits the first step immediately mid-hold and repeats every `220ms` until
 *   `ButtonUp` or `reset()` (with smooth `UP <-> DOWN` reversal on a strong opposite flick `>= 120f`).
 *   Releasing the button stops immediately with **zero extra trailing step or click**.
 * - Cancels any pending click timer immediately when motion, continuous hold, or long-press occurs.
 * - Multi-click: `SINGLE_CLICK` after `380ms`, `DOUBLE_CLICK` after 2nd up + `380ms`,
 *   `TRIPLE_CLICK` emitted **immediately** on 3rd up, `LONG_PRESS` at `>= 550ms` stationary hold.
 * - Air gestures (when [airGesturesEnabled] is `true`):
 *   - Swipes require `net >= 120f` AND straightness `net / pathLength >= 0.55f`.
 *   - Circles require `|totalTurnRad| >= 270°` AND `net / pathLength <= 0.50f`.
 *   - Ambiguous motions (e.g. aborted circles / jitter) are discarded cleanly (zero false fires).
 */
class SpenGestureEngine(
    private val scheduler: GestureScheduler,
    @Volatile var airGesturesEnabled: Boolean = true,
    private val config: GestureConfig = GestureConfig(),
    private val isContinuousHoldAction: (SpenGesture) -> Boolean = { false },
    private val onGesture: (SpenGesture, String) -> Unit
) {
    private data class PathPoint(val x: Float, val y: Float)

    private val path = ArrayList<PathPoint>(32)
    private var pressed = false
    private var pressedAtMs = 0L
    private var gestureEmittedForPress = false
    private var totalX = 0f
    private var totalY = 0f
    private var pathLength = 0f

    private var pendingClickCount = 0
    private var pendingClickTask: GestureScheduler.Cancellable? = null
    private var longPressTask: GestureScheduler.Cancellable? = null

    private var continuousHoldGesture: SpenGesture? = null
    private var continuousHoldTask: GestureScheduler.Cancellable? = null
    private var continuousHoldStepCount = 0
    private var continuousHoldReverseAccumX = 0f
    private var continuousHoldReverseAccumY = 0f

    fun onPackets(packets: List<SpenPacket>) {
        for (packet in packets) {
            onPacket(packet)
        }
    }

    fun onPacket(packet: SpenPacket) {
        when (packet) {
            SpenPacket.ButtonDown -> handleButtonDown()
            SpenPacket.ButtonUp -> handleButtonUp()
            is SpenPacket.Motion -> handleMotion(packet.dx, packet.dy)
        }
    }

    /**
     * Cancels all pending timers and clears in-flight state (used on BLE disconnect or
     * when `MemoActivity` foreground guard suppresses BLE actions).
     */
    fun reset() {
        cancelClickTimer()
        cancelLongPressTimer()
        cancelContinuousHold()
        pendingClickCount = 0
        pressed = false
        gestureEmittedForPress = false
        totalX = 0f
        totalY = 0f
        pathLength = 0f
        path.clear()
    }

    private fun handleButtonDown() {
        // Pause any pending click flush while this new press is in progress so it cannot fire
        // mid-swipe or mid-long-press; keep pendingClickCount until we know what this press is.
        cancelClickTimer()
        cancelLongPressTimer()
        cancelContinuousHold()

        pressed = true
        pressedAtMs = scheduler.nowMs()
        gestureEmittedForPress = false
        totalX = 0f
        totalY = 0f
        pathLength = 0f
        path.clear()
        path.add(PathPoint(0f, 0f))

        longPressTask = scheduler.schedule(config.longPressMs) {
            longPressTask = null
            if (!pressed || gestureEmittedForPress || continuousHoldGesture != null) return@schedule
            if (pathLength < config.minMotionPathLength) {
                gestureEmittedForPress = true
                clearPendingClicks()
                val heldMs = scheduler.nowMs() - pressedAtMs
                onGesture(
                    SpenGesture.LONG_PRESS,
                    "held=${heldMs}ms path=${pathLength.toInt()}"
                )
            }
        }
    }

    private fun handleMotion(dx: Int, dy: Int) {
        if (!pressed) return

        // While already in continuous volume hold, track opposite vertical flick for smooth UP <-> DOWN reversal.
        val activeHold = continuousHoldGesture
        if (activeHold != null) {
            if (!airGesturesEnabled) {
                cancelContinuousHold()
                return
            }
            handleContinuousHoldMotion(activeHold, dx, dy)
            return
        }

        if (gestureEmittedForPress) return
        val step = hypot(dx.toDouble(), dy.toDouble()).toFloat()
        totalX += dx.toFloat()
        totalY += dy.toFloat()
        pathLength += step
        path.add(PathPoint(totalX, totalY))

        if (pathLength >= config.minMotionPathLength) {
            // Significant motion cancels both pending multi-click and long-press timers.
            cancelLongPressTimer()
            clearPendingClicks()
        }

        // Check mid-hold entry into continuous volume hold for vertical flicks (SWIPE_UP / SWIPE_DOWN).
        if (airGesturesEnabled) {
            val absY = abs(totalY)
            val absX = abs(totalX)
            val net = hypot(totalX.toDouble(), totalY.toDouble()).toFloat()
            val straightness = if (pathLength > 0f) net / pathLength else 0f
            if (absY >= config.continuousHoldMinNetY &&
                absY > absX * config.continuousHoldVerticalDominance &&
                straightness >= config.minSwipeStraightness
            ) {
                // S Pen BLE coordinate convention: -dy is UP, +dy is DOWN.
                val candidate = if (totalY < 0f) SpenGesture.SWIPE_UP else SpenGesture.SWIPE_DOWN
                if (isContinuousHoldAction(candidate)) {
                    enterContinuousHold(candidate, net, straightness)
                }
            }
        }
    }

    private fun enterContinuousHold(gesture: SpenGesture, net: Float, straightness: Float) {
        cancelLongPressTimer()
        clearPendingClicks()
        cancelContinuousHoldTimer()

        continuousHoldGesture = gesture
        continuousHoldStepCount = 1
        continuousHoldReverseAccumX = 0f
        continuousHoldReverseAccumY = 0f
        gestureEmittedForPress = true

        val details = "continuous_hold=start step=1 dx=${totalX.toInt()} dy=${totalY.toInt()} " +
            "net=${net.toInt()} path=${pathLength.toInt()} straight=${"%.2f".format(straightness)}"
        onGesture(gesture, details)

        // Guard in case onGesture() invoked reset() (e.g. foreground guard or disconnect).
        if (pressed && continuousHoldGesture == gesture) {
            scheduleNextContinuousHoldTick()
        }
    }

    private fun handleContinuousHoldMotion(active: SpenGesture, dx: Int, dy: Int) {
        // S Pen BLE convention: SWIPE_UP is -dy (opposite is +dy); SWIPE_DOWN is +dy (opposite is -dy).
        val oppositeDeltaY = if (active == SpenGesture.SWIPE_UP) dy.toFloat() else -dy.toFloat()
        if (oppositeDeltaY > 0f) {
            continuousHoldReverseAccumY += oppositeDeltaY
            continuousHoldReverseAccumX += dx.toFloat()
        } else if (oppositeDeltaY < 0f) {
            continuousHoldReverseAccumY = (continuousHoldReverseAccumY + oppositeDeltaY).coerceAtLeast(0f)
            if (continuousHoldReverseAccumY == 0f) {
                continuousHoldReverseAccumX = 0f
            }
        }

        if (continuousHoldReverseAccumY >= config.continuousHoldReverseDeltaY &&
            continuousHoldReverseAccumY > abs(continuousHoldReverseAccumX)
        ) {
            val reversed = if (active == SpenGesture.SWIPE_UP) {
                SpenGesture.SWIPE_DOWN
            } else {
                SpenGesture.SWIPE_UP
            }
            continuousHoldReverseAccumX = 0f
            continuousHoldReverseAccumY = 0f

            if (isContinuousHoldAction(reversed)) {
                continuousHoldGesture = reversed
                continuousHoldStepCount += 1
                cancelContinuousHoldTimer()
                onGesture(reversed, "continuous_hold=reverse step=$continuousHoldStepCount")
                if (pressed && continuousHoldGesture == reversed) {
                    scheduleNextContinuousHoldTick()
                }
            }
        }
    }

    private fun scheduleNextContinuousHoldTick() {
        cancelContinuousHoldTimer()
        continuousHoldTask = scheduler.schedule(config.continuousHoldRepeatMs) {
            continuousHoldTask = null
            val active = continuousHoldGesture ?: return@schedule
            if (!pressed) {
                cancelContinuousHold()
                return@schedule
            }
            if (!airGesturesEnabled || !isContinuousHoldAction(active)) {
                cancelContinuousHold()
                return@schedule
            }
            continuousHoldStepCount += 1
            onGesture(active, "continuous_hold=repeat step=$continuousHoldStepCount")
            if (pressed && continuousHoldGesture != null) {
                scheduleNextContinuousHoldTick()
            }
        }
    }

    private fun handleButtonUp() {
        if (!pressed) return
        pressed = false
        cancelLongPressTimer()
        cancelContinuousHold()

        if (gestureEmittedForPress) {
            // Long press or continuous volume hold already emitted -> zero trailing click or release swipe!
            return
        }

        val heldMs = (scheduler.nowMs() - pressedAtMs).coerceAtLeast(0L)

        if (pathLength >= config.minMotionPathLength) {
            clearPendingClicks()
            if (!airGesturesEnabled) {
                // Air gestures disabled: ignore swipes/circles cleanly (never turn into clicks).
                return
            }
            val classified = classifyMotion(heldMs)
            if (classified != null) {
                gestureEmittedForPress = true
                onGesture(classified.first, classified.second)
            }
            return
        }

        // Stationary press (pathLength < minMotionPathLength)
        if (heldMs >= config.longPressMs) {
            clearPendingClicks()
            gestureEmittedForPress = true
            onGesture(SpenGesture.LONG_PRESS, "held=${heldMs}ms path=${pathLength.toInt()}")
            return
        }

        // Short click: count towards 1x / 2x / 3x
        pendingClickCount += 1
        if (pendingClickCount >= 3) {
            clearPendingClicks()
            gestureEmittedForPress = true
            onGesture(SpenGesture.TRIPLE_CLICK, "clicks=3 held=${heldMs}ms")
            return
        }

        val capturedCount = pendingClickCount
        pendingClickTask = scheduler.schedule(config.doubleClickWindowMs) {
            pendingClickTask = null
            val finalCount = pendingClickCount
            pendingClickCount = 0
            val gesture = when {
                finalCount >= 2 -> SpenGesture.DOUBLE_CLICK
                finalCount == 1 -> SpenGesture.SINGLE_CLICK
                else -> return@schedule
            }
            onGesture(gesture, "clicks=$capturedCount held=${heldMs}ms")
        }
    }

    private fun classifyMotion(heldMs: Long): Pair<SpenGesture, String>? {
        val net = hypot(totalX.toDouble(), totalY.toDouble()).toFloat()
        val straightness = if (pathLength > 0f) net / pathLength else 0f
        val totalTurnRad = computeTotalTurnRad(path, pathLength.toDouble())
        val turnDeg = Math.toDegrees(totalTurnRad)
        val details = "dx=${totalX.toInt()} dy=${totalY.toInt()} net=${net.toInt()} " +
            "path=${pathLength.toInt()} straight=${"%.2f".format(straightness)} " +
            "turn=${turnDeg.toInt()}deg held=${heldMs}ms"

        // 1. Circle check: |totalTurnRad| >= 270 deg AND net / pathLength <= 0.50
        if (abs(totalTurnRad) >= config.minCircleTurnRad && straightness <= config.maxCircleNetRatio) {
            val circle = if (totalTurnRad > 0.0) SpenGesture.CIRCLE_CW else SpenGesture.CIRCLE_CCW
            return circle to details
        }

        // 2. Swipe check: net >= 120 AND straightness >= 0.55
        if (net >= config.minSwipeNet && straightness >= config.minSwipeStraightness) {
            val swipe = if (abs(totalX) >= abs(totalY)) {
                if (totalX > 0f) SpenGesture.SWIPE_RIGHT else SpenGesture.SWIPE_LEFT
            } else {
                // S Pen BLE coordinate convention: -dy is UP, +dy is DOWN.
                if (totalY > 0f) SpenGesture.SWIPE_DOWN else SpenGesture.SWIPE_UP
            }
            return swipe to details
        }

        // 3. Ambiguous motion (aborted circle, zig-zag, shaky motion) -> discard cleanly.
        return null
    }

    private fun computeTotalTurnRad(points: List<PathPoint>, totalLength: Double): Double {
        if (points.size < 3 || totalLength <= 0.0) return 0.0
        val step = (totalLength / RESAMPLE_SEGMENTS).coerceAtLeast(MIN_RESAMPLE_STEP)
        val resampled = ArrayList<PathPoint>(32)
        resampled.add(points.first())
        for (i in 1 until points.size) {
            val p = points[i]
            val last = resampled.last()
            if (distance(last, p) >= step) {
                resampled.add(p)
            }
        }
        val tail = points.last()
        if (resampled.size >= 2 && distance(resampled.last(), tail) >= step * 0.5) {
            resampled.add(tail)
        }
        if (resampled.size < 3) return 0.0

        var sumTurn = 0.0
        var prevHeading = atan2(
            (resampled[1].y - resampled[0].y).toDouble(),
            (resampled[1].x - resampled[0].x).toDouble()
        )
        for (i in 2 until resampled.size) {
            val heading = atan2(
                (resampled[i].y - resampled[i - 1].y).toDouble(),
                (resampled[i].x - resampled[i - 1].x).toDouble()
            )
            sumTurn += normalizeAngleRad(heading - prevHeading)
            prevHeading = heading
        }
        return sumTurn
    }

    private fun normalizeAngleRad(delta: Double): Double {
        var r = delta
        while (r > PI) r -= 2.0 * PI
        while (r < -PI) r += 2.0 * PI
        return r
    }

    private fun distance(a: PathPoint, b: PathPoint): Double =
        hypot((b.x - a.x).toDouble(), (b.y - a.y).toDouble())

    private fun clearPendingClicks() {
        cancelClickTimer()
        pendingClickCount = 0
    }

    private fun cancelClickTimer() {
        pendingClickTask?.cancel()
        pendingClickTask = null
    }

    private fun cancelLongPressTimer() {
        longPressTask?.cancel()
        longPressTask = null
    }

    private fun cancelContinuousHoldTimer() {
        continuousHoldTask?.cancel()
        continuousHoldTask = null
    }

    private fun cancelContinuousHold() {
        cancelContinuousHoldTimer()
        continuousHoldGesture = null
        continuousHoldStepCount = 0
        continuousHoldReverseAccumX = 0f
        continuousHoldReverseAccumY = 0f
    }

    private companion object {
        const val RESAMPLE_SEGMENTS = 24.0
        const val MIN_RESAMPLE_STEP = 8.0
    }
}

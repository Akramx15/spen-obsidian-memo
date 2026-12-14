package com.akram.spenmemo

import com.akram.spenmemo.spen.GestureScheduler
import com.akram.spenmemo.spen.SpenAction
import com.akram.spenmemo.spen.SpenBleService
import com.akram.spenmemo.spen.SpenGesture
import com.akram.spenmemo.spen.SpenGestureEngine
import com.akram.spenmemo.spen.SpenPacket
import com.akram.spenmemo.spen.SpenPacketDecoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

class SpenBleEngineTest {

    private class FakeGestureScheduler : GestureScheduler {
        private data class ScheduledTask(
            val runAtMs: Long,
            val task: Runnable,
            var cancelled: Boolean = false
        )

        private var now = 0L
        private val tasks = ArrayList<ScheduledTask>()

        override fun nowMs(): Long = now

        override fun schedule(delayMs: Long, task: Runnable): GestureScheduler.Cancellable {
            val entry = ScheduledTask(now + delayMs, task)
            tasks.add(entry)
            return GestureScheduler.Cancellable { entry.cancelled = true }
        }

        fun advanceBy(deltaMs: Long) {
            val target = now + deltaMs
            while (true) {
                val next = tasks
                    .filter { !it.cancelled && it.runAtMs <= target }
                    .minByOrNull { it.runAtMs }
                    ?: break
                tasks.remove(next)
                now = next.runAtMs
                if (!next.cancelled) {
                    next.task.run()
                }
            }
            now = target
        }
    }

    private fun hexBytes(hex: String): ByteArray {
        val clean = hex.replace(" ", "").replace("|", "")
        require(clean.length % 2 == 0) { "Odd hex length: $hex" }
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    // -------------------------------------------------------------------------
    // 1. SpenPacketDecoder Tests (Real Oct 31 S23 Ultra Hex Captures)
    // -------------------------------------------------------------------------

    @Test
    fun packetDecoder_decodesRealOct31Batched0xF0MotionPacket() {
        // Real S23 Ultra Oct 31 capture: F0 03 | 0F 74 00 3E FF 07 | 0F A7 00 42 FF 08 | 0F CC 00 5E FF 09
        val raw = hexBytes("F0 03 | 0F 74 00 3E FF 07 | 0F A7 00 42 FF 08 | 0F CC 00 5E FF 09")
        val decoded = SpenPacketDecoder.decode(raw)

        assertEquals(3, decoded.size)
        assertEquals(SpenPacket.Motion(dx = 116, dy = -194), decoded[0])
        assertEquals(SpenPacket.Motion(dx = 167, dy = -190), decoded[1])
        assertEquals(SpenPacket.Motion(dx = 204, dy = -162), decoded[2])
    }

    @Test
    fun packetDecoder_decodesButtonDownButtonUpAnd0x8FHeldMotion() {
        assertEquals(listOf(SpenPacket.ButtonDown), SpenPacketDecoder.decode(hexBytes("03")))
        assertEquals(listOf(SpenPacket.ButtonUp), SpenPacketDecoder.decode(hexBytes("00 00 00 00 00 19")))

        // 0x8F held motion with negative dx (-100 = 0xFF9C -> 9C FF) and positive dy (+100 = 0x0064 -> 64 00)
        val motion8f = SpenPacketDecoder.decode(hexBytes("8F 9C FF 64 00 0A"))
        assertEquals(listOf(SpenPacket.Motion(dx = -100, dy = 100)), motion8f)
    }

    @Test
    fun packetDecoder_ignoresPostReleaseTail0x0E0x8EAndDebug0xFF() {
        // Standalone post-release motion tail frames must produce zero events
        assertTrue(SpenPacketDecoder.decode(hexBytes("0E 74 00 3E FF 11")).isEmpty())
        assertTrue(SpenPacketDecoder.decode(hexBytes("8E 50 00 20 00 12")).isEmpty())

        // Debug/calibration frames must produce zero events
        assertTrue(SpenPacketDecoder.decode(hexBytes("FF 01 FF")).isEmpty())
        assertTrue(SpenPacketDecoder.decode(hexBytes("FF 01 FE")).isEmpty())
        assertTrue(SpenPacketDecoder.decode(hexBytes("FF 03 01")).isEmpty())
        assertTrue(SpenPacketDecoder.decode(hexBytes("FF 04 00")).isEmpty())

        // Interleaved 0x0E/0x8E inside a 0xF0 batch must be skipped cleanly without breaking ButtonUp
        val mixedBatch = hexBytes("F0 04 | 0F 64 00 00 00 01 | 0E 55 00 11 00 02 | 8E 44 00 22 00 03 | 00 00 00 00 00 19")
        val decoded = SpenPacketDecoder.decode(mixedBatch)
        assertEquals(
            listOf(SpenPacket.Motion(dx = 100, dy = 0), SpenPacket.ButtonUp),
            decoded
        )

        // Malformed / empty packets never throw
        assertTrue(SpenPacketDecoder.decode(ByteArray(0)).isEmpty())
        assertTrue(SpenPacketDecoder.decode(hexBytes("F0")).isEmpty())
        assertTrue(SpenPacketDecoder.decode(hexBytes("0F 01 02")).isEmpty())
    }

    @Test
    fun packetDecoder_decodesLittleEndianFirmwareVersion() {
        assertEquals("0043", SpenPacketDecoder.decodeFirmwareVersion(hexBytes("43 00")))
        assertEquals("", SpenPacketDecoder.decodeFirmwareVersion(ByteArray(0)))
    }

    // -------------------------------------------------------------------------
    // 2. SpenGestureEngine Multi-Click & Long Press Tests
    // -------------------------------------------------------------------------

    @Test
    fun gestureEngine_singleClickEmitsAfter380msWindow() {
        val scheduler = FakeGestureScheduler()
        val emitted = ArrayList<SpenGesture>()
        val engine = SpenGestureEngine(scheduler) { g, _ -> emitted.add(g) }

        engine.onPacket(SpenPacket.ButtonDown)
        scheduler.advanceBy(40L)
        engine.onPacket(SpenPacket.ButtonUp)

        scheduler.advanceBy(379L)
        assertTrue("Single click must wait full 380ms window", emitted.isEmpty())

        scheduler.advanceBy(1L)
        assertEquals(listOf(SpenGesture.SINGLE_CLICK), emitted)
    }

    @Test
    fun gestureEngine_doubleClickEmitsAfterSecondUpPlus380ms() {
        val scheduler = FakeGestureScheduler()
        val emitted = ArrayList<SpenGesture>()
        val engine = SpenGestureEngine(scheduler) { g, _ -> emitted.add(g) }

        // Click 1
        engine.onPacket(SpenPacket.ButtonDown)
        scheduler.advanceBy(35L)
        engine.onPacket(SpenPacket.ButtonUp)

        // Click 2 within 380ms
        scheduler.advanceBy(150L)
        engine.onPacket(SpenPacket.ButtonDown)
        scheduler.advanceBy(35L)
        engine.onPacket(SpenPacket.ButtonUp)

        scheduler.advanceBy(379L)
        assertTrue("Double click must wait 380ms for potential 3rd click", emitted.isEmpty())

        scheduler.advanceBy(1L)
        assertEquals(listOf(SpenGesture.DOUBLE_CLICK), emitted)
    }

    @Test
    fun gestureEngine_tripleClickEmitsImmediatelyOnThirdUp() {
        val scheduler = FakeGestureScheduler()
        val emitted = ArrayList<SpenGesture>()
        val engine = SpenGestureEngine(scheduler) { g, _ -> emitted.add(g) }

        repeat(3) { idx ->
            engine.onPacket(SpenPacket.ButtonDown)
            scheduler.advanceBy(30L)
            engine.onPacket(SpenPacket.ButtonUp)
            if (idx < 2) {
                assertTrue("No premature click before 3rd up", emitted.isEmpty())
                scheduler.advanceBy(120L)
            }
        }

        // Emitted IMMEDIATELY on 3rd ButtonUp without waiting 380ms!
        assertEquals(listOf(SpenGesture.TRIPLE_CLICK), emitted)

        // Advancing time afterwards must not fire any duplicate click
        scheduler.advanceBy(1_000L)
        assertEquals(listOf(SpenGesture.TRIPLE_CLICK), emitted)
    }

    @Test
    fun gestureEngine_longPressEmitsAt550msAndCancelsPendingClick() {
        val scheduler = FakeGestureScheduler()
        val emitted = ArrayList<SpenGesture>()
        val engine = SpenGestureEngine(scheduler) { g, _ -> emitted.add(g) }

        // Short click followed 150ms later by a stationary long press
        engine.onPacket(SpenPacket.ButtonDown)
        scheduler.advanceBy(40L)
        engine.onPacket(SpenPacket.ButtonUp)

        scheduler.advanceBy(150L)
        engine.onPacket(SpenPacket.ButtonDown)
        scheduler.advanceBy(549L)
        assertTrue("Long press must not fire before 550ms", emitted.isEmpty())

        scheduler.advanceBy(1L)
        assertEquals(listOf(SpenGesture.LONG_PRESS), emitted)

        // Releasing after long-press fires must NOT emit any second gesture
        scheduler.advanceBy(200L)
        engine.onPacket(SpenPacket.ButtonUp)
        scheduler.advanceBy(1_000L)
        assertEquals(listOf(SpenGesture.LONG_PRESS), emitted)
    }

    // -------------------------------------------------------------------------
    // 3. D015 Regression Tests (Single-Shot Swipe & Pending-Click Cancellation)
    // -------------------------------------------------------------------------

    @Test
    fun gestureEngine_d015Regression_18SwipeSamplesEmitExactlyOneGesture() {
        val scheduler = FakeGestureScheduler()
        val emitted = ArrayList<SpenGesture>()
        val engine = SpenGestureEngine(scheduler) { g, _ -> emitted.add(g) }

        fun run18SampleSwipe(dxPerSample: Int, dyPerSample: Int) {
            engine.onPackets(SpenPacketDecoder.decode(hexBytes("03")))
            repeat(18) {
                scheduler.advanceBy(12L)
                engine.onPacket(SpenPacket.Motion(dxPerSample, dyPerSample))
            }
            scheduler.advanceBy(12L)
            engine.onPackets(SpenPacketDecoder.decode(hexBytes("00 00 00 00 00 19")))
            // Trailing post-release 0x0E noise must be ignored completely
            engine.onPackets(SpenPacketDecoder.decode(hexBytes("0E 90 00 10 00 1A")))
            scheduler.advanceBy(500L)
        }

        // Swipe Right (+dx)
        run18SampleSwipe(dxPerSample = 140, dyPerSample = -10)
        // Swipe Left (-dx)
        run18SampleSwipe(dxPerSample = -140, dyPerSample = 8)
        // Swipe Up (-dy)
        run18SampleSwipe(dxPerSample = 12, dyPerSample = -150)
        // Swipe Down (+dy)
        run18SampleSwipe(dxPerSample = -10, dyPerSample = 150)

        assertEquals(
            listOf(
                SpenGesture.SWIPE_RIGHT,
                SpenGesture.SWIPE_LEFT,
                SpenGesture.SWIPE_UP,
                SpenGesture.SWIPE_DOWN
            ),
            emitted
        )
    }

    @Test
    fun gestureEngine_d015Regression_swipeCancelsPriorPendingClick() {
        val scheduler = FakeGestureScheduler()
        val emitted = ArrayList<SpenGesture>()
        val engine = SpenGestureEngine(scheduler) { g, _ -> emitted.add(g) }

        // 1. Short click (arms 380ms pending click timer)
        engine.onPacket(SpenPacket.ButtonDown)
        scheduler.advanceBy(30L)
        engine.onPacket(SpenPacket.ButtonUp)

        // 2. 150ms later, perform a swipe up using real Oct 31 packet payload
        scheduler.advanceBy(150L)
        engine.onPacket(SpenPacket.ButtonDown)
        scheduler.advanceBy(20L)
        engine.onPackets(
            SpenPacketDecoder.decode(
                hexBytes("F0 03 | 0F 74 00 3E FF 07 | 0F A7 00 42 FF 08 | 0F CC 00 5E FF 09")
            )
        )
        scheduler.advanceBy(20L)
        engine.onPacket(SpenPacket.ButtonUp)

        // Advance well past 380ms -> ONLY the swipe must have fired, ZERO SINGLE_CLICK!
        scheduler.advanceBy(1_000L)
        assertEquals(listOf(SpenGesture.SWIPE_UP), emitted)
    }

    // -------------------------------------------------------------------------
    // 4. Straightness Rejection, Circles (CW/CCW) & airGesturesEnabled Toggle
    // -------------------------------------------------------------------------

    @Test
    fun gestureEngine_discardsAbortedCircleAndZigZagAmbiguousMotions() {
        val scheduler = FakeGestureScheduler()
        val emitted = ArrayList<SpenGesture>()
        val engine = SpenGestureEngine(scheduler) { g, _ -> emitted.add(g) }

        // Aborted 220-degree arc: |turn| < 270 deg AND straightness = net/path ~ 0.49 < 0.55 -> discarded!
        engine.onPacket(SpenPacket.ButtonDown)
        val radius = 200.0
        var prevX = radius.roundToInt()
        var prevY = 0
        val steps = 20
        for (i in 1..steps) {
            val angle = (220.0 * PI / 180.0) * (i.toDouble() / steps)
            val x = (radius * cos(angle)).roundToInt()
            val y = (radius * sin(angle)).roundToInt()
            scheduler.advanceBy(15L)
            engine.onPacket(SpenPacket.Motion(x - prevX, y - prevY))
            prevX = x
            prevY = y
        }
        engine.onPacket(SpenPacket.ButtonUp)

        // Back-and-forth zig-zag: high pathLength, tiny net displacement -> discarded!
        scheduler.advanceBy(100L)
        engine.onPacket(SpenPacket.ButtonDown)
        engine.onPacket(SpenPacket.Motion(180, 0))
        engine.onPacket(SpenPacket.Motion(-160, 15))
        engine.onPacket(SpenPacket.ButtonUp)

        scheduler.advanceBy(1_000L)
        assertTrue("Ambiguous motions must emit zero gestures, got: $emitted", emitted.isEmpty())
    }

    @Test
    fun gestureEngine_detectsClockwiseAndCounterClockwiseCircles() {
        val scheduler = FakeGestureScheduler()
        val emitted = ArrayList<SpenGesture>()
        val engine = SpenGestureEngine(scheduler) { g, _ -> emitted.add(g) }

        fun drawCircle(clockwise: Boolean) {
            engine.onPacket(SpenPacket.ButtonDown)
            val radius = 220.0
            val totalAngle = if (clockwise) 2.0 * PI else -2.0 * PI
            var prevX = radius.roundToInt()
            var prevY = 0
            val steps = 32
            for (i in 1..steps) {
                val angle = totalAngle * (i.toDouble() / steps)
                val x = (radius * cos(angle)).roundToInt()
                val y = (radius * sin(angle)).roundToInt()
                // Slow 25ms/step -> 800ms total (> 550ms longPressMs) to also verify long-press cancellation!
                scheduler.advanceBy(25L)
                engine.onPacket(SpenPacket.Motion(x - prevX, y - prevY))
                prevX = x
                prevY = y
            }
            engine.onPacket(SpenPacket.ButtonUp)
            scheduler.advanceBy(500L)
        }

        drawCircle(clockwise = true)
        drawCircle(clockwise = false)

        assertEquals(listOf(SpenGesture.CIRCLE_CW, SpenGesture.CIRCLE_CCW), emitted)
    }

    @Test
    fun gestureEngine_airGesturesDisabledIgnoresSwipesWhilePreservingClicks() {
        val scheduler = FakeGestureScheduler()
        val emitted = ArrayList<SpenGesture>()
        val engine = SpenGestureEngine(scheduler, airGesturesEnabled = false) { g, _ -> emitted.add(g) }

        // 18-sample swipe must be completely ignored (neither SWIPE nor accidental CLICK)
        engine.onPacket(SpenPacket.ButtonDown)
        repeat(18) {
            scheduler.advanceBy(10L)
            engine.onPacket(SpenPacket.Motion(120, 0))
        }
        engine.onPacket(SpenPacket.ButtonUp)
        scheduler.advanceBy(500L)
        assertTrue("Swipes must be ignored when airGesturesEnabled=false", emitted.isEmpty())

        // Button single click still works cleanly
        engine.onPacket(SpenPacket.ButtonDown)
        scheduler.advanceBy(30L)
        engine.onPacket(SpenPacket.ButtonUp)
        scheduler.advanceBy(400L)
        assertEquals(listOf(SpenGesture.SINGLE_CLICK), emitted)
    }

    @Test
    fun gestureEngine_resetCancelsPendingTimersAndInFlightPress() {
        val scheduler = FakeGestureScheduler()
        val emitted = ArrayList<SpenGesture>()
        val engine = SpenGestureEngine(scheduler) { g, _ -> emitted.add(g) }

        // Pending click + reset (e.g. MemoActivity entered foreground or pen docked)
        engine.onPacket(SpenPacket.ButtonDown)
        scheduler.advanceBy(30L)
        engine.onPacket(SpenPacket.ButtonUp)
        engine.reset()
        scheduler.advanceBy(1_000L)
        assertTrue(emitted.isEmpty())

        // Mid-hold long press + reset
        engine.onPacket(SpenPacket.ButtonDown)
        scheduler.advanceBy(300L)
        engine.reset()
        scheduler.advanceBy(1_000L)
        assertTrue(emitted.isEmpty())
    }

    @Test
    fun defaultsAndMacNormalizationMatchV2Contract() {
        assertEquals(SpenAction.PLAY_PAUSE, SpenAction.defaultFor(SpenGesture.SINGLE_CLICK))
        assertEquals(SpenAction.MEDIA_NEXT, SpenAction.defaultFor(SpenGesture.DOUBLE_CLICK))
        assertEquals(SpenAction.MEDIA_PREVIOUS, SpenAction.defaultFor(SpenGesture.TRIPLE_CLICK))
        assertEquals(SpenAction.OPEN_MEMO, SpenAction.defaultFor(SpenGesture.LONG_PRESS))
        assertEquals(SpenAction.VOLUME_UP, SpenAction.defaultFor(SpenGesture.SWIPE_UP))
        assertEquals(SpenAction.VOLUME_DOWN, SpenAction.defaultFor(SpenGesture.SWIPE_DOWN))
        assertEquals(SpenAction.MEDIA_PREVIOUS, SpenAction.defaultFor(SpenGesture.SWIPE_LEFT))
        assertEquals(SpenAction.MEDIA_NEXT, SpenAction.defaultFor(SpenGesture.SWIPE_RIGHT))
        assertEquals(SpenAction.NONE, SpenAction.defaultFor(SpenGesture.CIRCLE_CW))
        assertEquals(SpenAction.NONE, SpenAction.defaultFor(SpenGesture.CIRCLE_CCW))

        assertEquals("AA:BB:CC:DD:EE:FF", SpenBleService.normalizeValidMac(" aa:bb:cc:dd:ee:ff "))
        assertNull(SpenBleService.normalizeValidMac("00:00:00:00:00:00"))
        assertNull(SpenBleService.normalizeValidMac("invalid"))
        assertNull(SpenBleService.normalizeValidMac(null))
    }

    // -------------------------------------------------------------------------
    // 5. v2.1.0 Continuous Volume Hold Tests
    // -------------------------------------------------------------------------

    @Test
    fun gestureEngine_continuousVolumeHold_emitsImmediatelyAndRepeatsEvery220msUntilButtonUp() {
        val scheduler = FakeGestureScheduler()
        val emitted = ArrayList<SpenGesture>()
        val engine = SpenGestureEngine(
            scheduler = scheduler,
            isContinuousHoldAction = { it == SpenGesture.SWIPE_UP || it == SpenGesture.SWIPE_DOWN }
        ) { g, _ -> emitted.add(g) }

        engine.onPacket(SpenPacket.ButtonDown)
        scheduler.advanceBy(20L)
        engine.onPacket(SpenPacket.Motion(dx = 4, dy = -60))
        assertTrue("Must not emit before |netY| >= 110", emitted.isEmpty())

        scheduler.advanceBy(20L)
        engine.onPacket(SpenPacket.Motion(dx = 4, dy = -60))
        // Immediately emits step 1 mid-hold once |netY|=120 >= 110, |netY| > |netX|*1.35, straightness >= 0.55
        assertEquals(listOf(SpenGesture.SWIPE_UP), emitted)

        // Repeat cadence: strictly every 220ms while held
        scheduler.advanceBy(219L)
        assertEquals(1, emitted.size)
        scheduler.advanceBy(1L)
        assertEquals(listOf(SpenGesture.SWIPE_UP, SpenGesture.SWIPE_UP), emitted)

        scheduler.advanceBy(220L)
        assertEquals(3, emitted.size)
        // Also passes 550ms longPressMs without ever firing LONG_PRESS
        scheduler.advanceBy(220L)
        assertEquals(
            listOf(
                SpenGesture.SWIPE_UP,
                SpenGesture.SWIPE_UP,
                SpenGesture.SWIPE_UP,
                SpenGesture.SWIPE_UP
            ),
            emitted
        )

        // ButtonUp cancels repeat timer immediately with ZERO trailing step or click
        scheduler.advanceBy(100L)
        engine.onPacket(SpenPacket.ButtonUp)
        scheduler.advanceBy(1_000L)
        assertEquals(4, emitted.size)
        assertTrue(emitted.all { it == SpenGesture.SWIPE_UP })
    }

    @Test
    fun gestureEngine_continuousVolumeHold_cancelsPriorPendingClickAndSupportsSwipeDown() {
        val scheduler = FakeGestureScheduler()
        val emitted = ArrayList<SpenGesture>()
        val engine = SpenGestureEngine(
            scheduler = scheduler,
            isContinuousHoldAction = { it == SpenGesture.SWIPE_UP || it == SpenGesture.SWIPE_DOWN }
        ) { g, _ -> emitted.add(g) }

        // Prior short click arms 380ms pending click timer
        engine.onPacket(SpenPacket.ButtonDown)
        scheduler.advanceBy(30L)
        engine.onPacket(SpenPacket.ButtonUp)

        // 140ms later, flick DOWN (+dy) into continuous hold
        scheduler.advanceBy(140L)
        engine.onPacket(SpenPacket.ButtonDown)
        scheduler.advanceBy(15L)
        engine.onPacket(SpenPacket.Motion(dx = 10, dy = 125))
        assertEquals(listOf(SpenGesture.SWIPE_DOWN), emitted)

        scheduler.advanceBy(220L)
        assertEquals(listOf(SpenGesture.SWIPE_DOWN, SpenGesture.SWIPE_DOWN), emitted)

        engine.onPacket(SpenPacket.ButtonUp)
        scheduler.advanceBy(1_000L)
        assertEquals(listOf(SpenGesture.SWIPE_DOWN, SpenGesture.SWIPE_DOWN), emitted)
    }

    @Test
    fun gestureEngine_continuousVolumeHold_reversesDirectionMidHoldWithoutReleasingButton() {
        val scheduler = FakeGestureScheduler()
        val emitted = ArrayList<SpenGesture>()
        val engine = SpenGestureEngine(
            scheduler = scheduler,
            isContinuousHoldAction = { it == SpenGesture.SWIPE_UP || it == SpenGesture.SWIPE_DOWN }
        ) { g, _ -> emitted.add(g) }

        engine.onPacket(SpenPacket.ButtonDown)
        engine.onPacket(SpenPacket.Motion(dx = 0, dy = -120))
        assertEquals(listOf(SpenGesture.SWIPE_UP), emitted)

        scheduler.advanceBy(220L)
        assertEquals(listOf(SpenGesture.SWIPE_UP, SpenGesture.SWIPE_UP), emitted)

        // Continued upward follow-through + small jitter must NOT trigger reversal
        engine.onPacket(SpenPacket.Motion(dx = 0, dy = -50))
        engine.onPacket(SpenPacket.Motion(dx = 4, dy = 15))
        engine.onPacket(SpenPacket.Motion(dx = -4, dy = -10))
        assertEquals(2, emitted.size)

        // Strong downward flick (>= 120 opposite dy) immediately reverses to SWIPE_DOWN
        scheduler.advanceBy(80L)
        engine.onPacket(SpenPacket.Motion(dx = 8, dy = 60))
        engine.onPacket(SpenPacket.Motion(dx = 6, dy = 65))
        assertEquals(
            listOf(SpenGesture.SWIPE_UP, SpenGesture.SWIPE_UP, SpenGesture.SWIPE_DOWN),
            emitted
        )

        // Repeat cadence continues in reversed direction cleanly every 220ms
        scheduler.advanceBy(219L)
        assertEquals(3, emitted.size)
        scheduler.advanceBy(1L)
        assertEquals(
            listOf(
                SpenGesture.SWIPE_UP,
                SpenGesture.SWIPE_UP,
                SpenGesture.SWIPE_DOWN,
                SpenGesture.SWIPE_DOWN
            ),
            emitted
        )

        // Reverse back UP mid-hold
        engine.onPacket(SpenPacket.Motion(dx = -5, dy = -130))
        assertEquals(
            listOf(
                SpenGesture.SWIPE_UP,
                SpenGesture.SWIPE_UP,
                SpenGesture.SWIPE_DOWN,
                SpenGesture.SWIPE_DOWN,
                SpenGesture.SWIPE_UP
            ),
            emitted
        )

        engine.onPacket(SpenPacket.ButtonUp)
        scheduler.advanceBy(1_000L)
        assertEquals(5, emitted.size)
    }

    @Test
    fun gestureEngine_continuousVolumeHold_doesNotReverseIntoNonContinuousOppositeAction() {
        val scheduler = FakeGestureScheduler()
        val emitted = ArrayList<SpenGesture>()
        val engine = SpenGestureEngine(
            scheduler = scheduler,
            // Only SWIPE_UP is mapped to volume; SWIPE_DOWN is mapped to e.g. SCREENSHOT
            isContinuousHoldAction = { it == SpenGesture.SWIPE_UP }
        ) { g, _ -> emitted.add(g) }

        engine.onPacket(SpenPacket.ButtonDown)
        engine.onPacket(SpenPacket.Motion(dx = 0, dy = -125))
        assertEquals(listOf(SpenGesture.SWIPE_UP), emitted)

        // Opposite flick must NOT emit SWIPE_DOWN continuously
        engine.onPacket(SpenPacket.Motion(dx = 0, dy = 160))
        assertEquals(listOf(SpenGesture.SWIPE_UP), emitted)

        engine.onPacket(SpenPacket.ButtonUp)
        scheduler.advanceBy(1_000L)
        assertEquals(listOf(SpenGesture.SWIPE_UP), emitted)
    }

    @Test
    fun gestureEngine_continuousVolumeHold_resetStopsRepeatLoopImmediately() {
        val scheduler = FakeGestureScheduler()
        val emitted = ArrayList<SpenGesture>()
        val engine = SpenGestureEngine(
            scheduler = scheduler,
            isContinuousHoldAction = { it == SpenGesture.SWIPE_UP || it == SpenGesture.SWIPE_DOWN }
        ) { g, _ -> emitted.add(g) }

        engine.onPacket(SpenPacket.ButtonDown)
        engine.onPacket(SpenPacket.Motion(dx = 0, dy = -130))
        scheduler.advanceBy(220L)
        assertEquals(2, emitted.size)

        // Reset mid-hold (e.g. MemoActivity foreground or BLE disconnect) stops repeats immediately
        engine.reset()
        scheduler.advanceBy(2_000L)
        assertEquals(2, emitted.size)
    }

    @Test
    fun gestureEngine_nonVolumeSwipesStaySingleShotOnReleaseEvenWhenVolumeHoldEnabled() {
        val scheduler = FakeGestureScheduler()
        val emitted = ArrayList<SpenGesture>()
        val mappings = mapOf(
            SpenGesture.SWIPE_UP to SpenAction.HOME,
            SpenGesture.SWIPE_DOWN to SpenAction.VOLUME_DOWN,
            SpenGesture.SWIPE_LEFT to SpenAction.MEDIA_PREVIOUS,
            SpenGesture.SWIPE_RIGHT to SpenAction.MEDIA_NEXT
        )
        val engine = SpenGestureEngine(
            scheduler = scheduler,
            isContinuousHoldAction = { g ->
                (g == SpenGesture.SWIPE_UP || g == SpenGesture.SWIPE_DOWN) &&
                    (mappings[g]?.isContinuousVolumeAction == true)
            }
        ) { g, _ -> emitted.add(g) }

        // SWIPE_RIGHT held 800ms across 18 samples -> ZERO mid-hold, strictly 1x on release
        engine.onPacket(SpenPacket.ButtonDown)
        repeat(18) {
            scheduler.advanceBy(45L)
            engine.onPacket(SpenPacket.Motion(dx = 80, dy = 0))
        }
        assertTrue("Non-volume SWIPE_RIGHT must not fire before release", emitted.isEmpty())
        engine.onPacket(SpenPacket.ButtonUp)
        assertEquals(listOf(SpenGesture.SWIPE_RIGHT), emitted)

        // SWIPE_LEFT held 800ms -> strictly 1x on release
        engine.onPacket(SpenPacket.ButtonDown)
        repeat(18) {
            scheduler.advanceBy(45L)
            engine.onPacket(SpenPacket.Motion(dx = -80, dy = 0))
        }
        assertEquals(1, emitted.size)
        engine.onPacket(SpenPacket.ButtonUp)
        assertEquals(listOf(SpenGesture.SWIPE_RIGHT, SpenGesture.SWIPE_LEFT), emitted)

        // SWIPE_UP remapped to HOME (non-volume) -> ZERO mid-hold, strictly 1x on release
        engine.onPacket(SpenPacket.ButtonDown)
        repeat(10) {
            scheduler.advanceBy(50L)
            engine.onPacket(SpenPacket.Motion(dx = 0, dy = -40))
        }
        assertEquals(2, emitted.size)
        engine.onPacket(SpenPacket.ButtonUp)
        scheduler.advanceBy(600L)
        assertEquals(
            listOf(SpenGesture.SWIPE_RIGHT, SpenGesture.SWIPE_LEFT, SpenGesture.SWIPE_UP),
            emitted
        )
    }

    @Test
    fun gestureEngine_continuousVolumeHold_ignoredWhenAirGesturesDisabled() {
        val scheduler = FakeGestureScheduler()
        val emitted = ArrayList<SpenGesture>()
        val engine = SpenGestureEngine(
            scheduler = scheduler,
            airGesturesEnabled = false,
            isContinuousHoldAction = { true }
        ) { g, _ -> emitted.add(g) }

        engine.onPacket(SpenPacket.ButtonDown)
        engine.onPacket(SpenPacket.Motion(dx = 0, dy = -150))
        scheduler.advanceBy(800L)
        engine.onPacket(SpenPacket.ButtonUp)
        scheduler.advanceBy(500L)
        assertTrue("Continuous hold must not fire when airGesturesEnabled=false", emitted.isEmpty())
    }

    // -------------------------------------------------------------------------
    // 6. v2.1.0 Timeout Presets & Detach Prefs Migration Tests
    // -------------------------------------------------------------------------

    @Test
    fun bleScreenOffTimeoutPresetsAndAlwaysOnMatchV21Contract() {
        assertEquals(25, MemoPrefs.DEFAULT_BLE_SCREEN_OFF_TIMEOUT_MIN)
        assertEquals(0, MemoPrefs.BLE_TIMEOUT_ALWAYS_ON)
        assertEquals(listOf(5, 15, 25, 60, 0), MemoPrefs.BLE_TIMEOUT_PRESETS.toList())

        assertEquals(5 * 60_000L, SpenBleService.computeScreenOffTimeoutMs(5))
        assertEquals(15 * 60_000L, SpenBleService.computeScreenOffTimeoutMs(15))
        assertEquals(25 * 60_000L, SpenBleService.computeScreenOffTimeoutMs(25))
        assertEquals(60 * 60_000L, SpenBleService.computeScreenOffTimeoutMs(60))
        assertNull("Always On (0) must return null timeout", SpenBleService.computeScreenOffTimeoutMs(0))

        // Invalid negative values fall back to default 25 min
        assertEquals(25, MemoPrefs.normalizeBleScreenOffTimeoutMin(-10))
        assertEquals(25 * 60_000L, SpenBleService.computeScreenOffTimeoutMs(-1))

        assertEquals("Always On", MemoPrefs.formatBleTimeoutShort(0))
        assertEquals("25 min (Default)", MemoPrefs.formatBleTimeoutShort(25))
        assertEquals("60 min", MemoPrefs.formatBleTimeoutShort(60))
        assertEquals("Always On (Never disconnect while out)", MemoPrefs.formatBleTimeoutPickerLabel(0))
    }

    @Test
    fun detachModeMigrationLegacySyncAndVolumeActionFlagMatchV21Contract() {
        // Fresh install defaults
        assertTrue(MemoPrefs.resolveOpenMemoOnDetachScreenOn(explicitValue = null, legacyOpenMemo = null))
        assertEquals(
            ScreenOffDetachMode.INSTANT,
            MemoPrefs.resolveScreenOffDetachMode(explicitRaw = null, legacyWakeScreen = null, legacyOpenMemo = null)
        )

        // Seamless migration from v2.0.0 legacy keys
        assertFalse(MemoPrefs.resolveOpenMemoOnDetachScreenOn(explicitValue = null, legacyOpenMemo = false))
        assertEquals(
            ScreenOffDetachMode.OFF,
            MemoPrefs.resolveScreenOffDetachMode(explicitRaw = null, legacyWakeScreen = false, legacyOpenMemo = true)
        )
        assertEquals(
            ScreenOffDetachMode.OFF,
            MemoPrefs.resolveScreenOffDetachMode(explicitRaw = null, legacyWakeScreen = true, legacyOpenMemo = false)
        )

        // Explicit v2.1.0 values take precedence over legacy keys
        assertTrue(MemoPrefs.resolveOpenMemoOnDetachScreenOn(explicitValue = true, legacyOpenMemo = false))
        assertEquals(
            ScreenOffDetachMode.TAP_SCREEN,
            MemoPrefs.resolveScreenOffDetachMode(
                explicitRaw = "tap_screen",
                legacyWakeScreen = false,
                legacyOpenMemo = false
            )
        )
        assertEquals(ScreenOffDetachMode.OFF, ScreenOffDetachMode.fromPref("off"))
        assertEquals(ScreenOffDetachMode.INSTANT, ScreenOffDetachMode.fromPref("unknown_value"))

        // Legacy compat flags sync
        assertEquals(true to true, MemoPrefs.computeLegacyDetachFlags(true, ScreenOffDetachMode.INSTANT))
        assertEquals(true to true, MemoPrefs.computeLegacyDetachFlags(false, ScreenOffDetachMode.TAP_SCREEN))
        assertEquals(false to false, MemoPrefs.computeLegacyDetachFlags(false, ScreenOffDetachMode.OFF))
        assertEquals(false to true, MemoPrefs.computeLegacyDetachFlags(true, ScreenOffDetachMode.OFF))

        // Only VOLUME_UP and VOLUME_DOWN qualify for continuous volume hold
        for (action in SpenAction.entries) {
            val expected = action == SpenAction.VOLUME_UP || action == SpenAction.VOLUME_DOWN
            assertEquals("isContinuousVolumeAction mismatch for $action", expected, action.isContinuousVolumeAction)
        }
    }
}

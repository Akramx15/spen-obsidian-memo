package com.akram.spenmemo

import com.akram.spenmemo.spen.GestureScheduler
import com.akram.spenmemo.spen.SpenAction
import com.akram.spenmemo.spen.SpenBleService
import com.akram.spenmemo.spen.SpenGesture
import com.akram.spenmemo.spen.SpenGestureEngine
import com.akram.spenmemo.spen.SpenPacket
import com.akram.spenmemo.spen.SpenPacketDecoder
import org.junit.Assert.assertEquals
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
}

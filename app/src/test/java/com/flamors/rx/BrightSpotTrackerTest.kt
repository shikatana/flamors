package com.flamors.rx

import com.flamors.protocol.OpticalSignalDecoder
import com.flamors.protocol.PacketFramer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.math.roundToInt

class BrightSpotTrackerTest {

    private fun buildFrame(
        width: Int,
        height: Int,
        rowStride: Int = width,
        background: Int = 5,
        spots: List<Triple<Int, Int, Int>> = emptyList(), // (cx, cy, luma)
        spotRadius: Int = 3
    ): ByteBuffer {
        val buf = ByteBuffer.allocate(rowStride * height)
        for (y in 0 until height) {
            val row = y * rowStride
            for (x in 0 until width) {
                buf.put(row + x, background.toByte())
            }
        }
        for ((cx, cy, luma) in spots) {
            val minY = (cy - spotRadius).coerceAtLeast(0)
            val maxY = (cy + spotRadius).coerceAtMost(height - 1)
            val minX = (cx - spotRadius).coerceAtLeast(0)
            val maxX = (cx + spotRadius).coerceAtMost(width - 1)
            for (y in minY..maxY) {
                val row = y * rowStride
                for (x in minX..maxX) {
                    buf.put(row + x, luma.toByte())
                }
            }
        }
        return buf
    }

    @Test
    fun detectsAndLocksOffCenterBrightSpotWithPaddedStride() {
        val tracker = BrightSpotTracker()
        val width = 160
        val height = 120
        val rowStride = 192

        // Place bright flashlight near top-left (30, 24), well outside the center ROI
        val frame = buildFrame(
            width = width,
            height = height,
            rowStride = rowStride,
            background = 4,
            spots = listOf(Triple(30, 24, 240)),
            spotRadius = 3
        )

        val result = tracker.trackAndMeasure(
            yBuffer = frame,
            imageWidth = width,
            imageHeight = height,
            rowStride = rowStride,
            pixelStride = 1,
            timestampNs = 1_000_000L,
            roiFraction = 0.10f
        )

        assertTrue("Tracker should lock onto off-center bright spot", result.isLocked)
        assertTrue("Spot should be marked visible", result.spotVisible)
        assertEquals(30f / width, result.centerXNorm, 0.03f)
        assertEquals(24f / height, result.centerYNorm, 0.03f)
        assertEquals(240, result.peakLuma)
        assertTrue("Measured mean luma should be significantly above background", result.meanLuma > 60f)
    }

    @Test
    fun reCentersEachFrameToTrackHandShake() {
        val tracker = BrightSpotTracker()
        val width = 160
        val height = 120

        // Initial lock at (40, 30), then drift diagonally simulating hand tremor
        val positions = listOf(40 to 30, 44 to 33, 49 to 36, 53 to 40, 47 to 38)
        var ts = 10_000_000L

        for ((x, y) in positions) {
            val frame = buildFrame(
                width = width,
                height = height,
                background = 5,
                spots = listOf(Triple(x, y, 230)),
                spotRadius = 3
            )
            val result = tracker.trackAndMeasure(
                yBuffer = frame,
                imageWidth = width,
                imageHeight = height,
                rowStride = width,
                pixelStride = 1,
                timestampNs = ts,
                roiFraction = 0.10f
            )
            assertTrue(result.isLocked)
            assertTrue(result.spotVisible)
            assertEquals(x.toFloat() / width, result.centerXNorm, 0.03f)
            assertEquals(y.toFloat() / height, result.centerYNorm, 0.03f)
            ts += 16_666_667L
        }
    }

    @Test
    fun holdsLockAcrossDarkBlinkFramesWithoutJumpingToStaticDistraction() {
        val tracker = BrightSpotTracker()
        val width = 160
        val height = 120

        // Frame 1: Bright flashlight at (35, 25) = 240, dimmer static lamp at (130, 95) = 90
        val brightFrame = buildFrame(
            width = width,
            height = height,
            background = 5,
            spots = listOf(Triple(35, 25, 240), Triple(130, 95, 90)),
            spotRadius = 3
        )
        val first = tracker.trackAndMeasure(
            yBuffer = brightFrame,
            imageWidth = width,
            imageHeight = height,
            rowStride = width,
            pixelStride = 1,
            timestampNs = 100_000_000L,
            roiFraction = 0.10f
        )
        assertTrue(first.isLocked)
        assertEquals(35f / width, first.centerXNorm, 0.03f)
        assertEquals(25f / height, first.centerYNorm, 0.03f)

        // Frame 2: 500ms later, flashlight turns OFF; only the static lamp at (130, 95) remains
        val darkFrame = buildFrame(
            width = width,
            height = height,
            background = 5,
            spots = listOf(Triple(130, 95, 90)),
            spotRadius = 3
        )
        val held = tracker.trackAndMeasure(
            yBuffer = darkFrame,
            imageWidth = width,
            imageHeight = height,
            rowStride = width,
            pixelStride = 1,
            timestampNs = 600_000_000L, // 500ms dark (< 1.5s hold timeout)
            roiFraction = 0.10f
        )

        assertTrue("Tracker must hold lock during blink OFF / inter-frame pause", held.isLocked)
        assertFalse("Spot should not be marked visible while dark", held.spotVisible)
        assertEquals("Should stay locked at flashlight X", 35f / width, held.centerXNorm, 0.03f)
        assertEquals("Should stay locked at flashlight Y", 25f / height, held.centerYNorm, 0.03f)
        assertEquals("Dark window luma should drop to background", 5f, held.meanLuma, 0.5f)
    }

    @Test
    fun releasesLockAfterHoldTimeoutAndReacquiresNewSpot() {
        val tracker = BrightSpotTracker(holdTimeoutNs = 500_000_000L)
        val width = 160
        val height = 120

        val frame1 = buildFrame(width, height, background = 5, spots = listOf(Triple(30, 25, 230)))
        val r1 = tracker.trackAndMeasure(frame1, width, height, width, 1, 100_000_000L, 0.10f)
        assertTrue(r1.isLocked)
        assertEquals(30f / width, r1.centerXNorm, 0.03f)

        // After > 500ms timeout, original spot is gone and a new spot appears at bottom-right (130, 95)
        val frame2 = buildFrame(width, height, background = 5, spots = listOf(Triple(130, 95, 230)))
        val r2 = tracker.trackAndMeasure(frame2, width, height, width, 1, 700_000_000L, 0.10f)
        assertTrue(r2.isLocked)
        assertTrue(r2.spotVisible)
        assertEquals(130f / width, r2.centerXNorm, 0.03f)
        assertEquals(95f / height, r2.centerYNorm, 0.03f)
    }

    @Test
    fun ignoresPitchBlackNoiseAndUniformBrightFrame() {
        val tracker = BrightSpotTracker()
        val width = 120
        val height = 90

        val darkFrame = buildFrame(width, height, background = 6)
        val darkRes = tracker.trackAndMeasure(darkFrame, width, height, width, 1, 10_000_000L, 0.10f)
        assertFalse("Should not lock on pitch-black background", darkRes.isLocked)

        val uniformBright = buildFrame(width, height, background = 200)
        val brightRes = tracker.trackAndMeasure(uniformBright, width, height, width, 1, 30_000_000L, 0.10f)
        assertFalse("Should not lock on uniform bright frame with zero contrast", brightRes.isLocked)
    }

    @Test
    fun endToEndOffCenterBlinkingLightWithDriftDecodesPacket() {
        val message = "AUTO TRACK"
        val packet = PacketFramer.encodeMessage(message)
        val bitDurationMs = 100
        val halfBitNs = bitDurationMs * 500_000L
        val framePeriodNs = 16_666_667L // 60 FPS

        val width = 160
        val height = 120
        val tracker = BrightSpotTracker()
        val decoder = OpticalSignalDecoder()
        val received = mutableListOf<String>()

        // Simulate 120ms dark lead-in, full packet, 120ms dark tail with slow hand-shake drift
        val leadInNs = 120_000_000L
        val packetDurationNs = packet.manchesterHalfBits.size * halfBitNs
        val totalNs = leadInNs + packetDurationNs + 150_000_000L

        var ts = 0L
        var frameIdx = 0
        while (ts <= totalNs) {
            val packetTimeNs = ts - leadInNs
            val torchOn = if (packetTimeNs in 0 until packetDurationNs) {
                val halfBitIdx = (packetTimeNs / halfBitNs).toInt()
                packet.manchesterHalfBits[halfBitIdx]
            } else {
                false
            }

            // Off-center light drifting slowly (simulating hand tremor far from center)
            val cx = (32.0 + 4.0 * kotlin.math.sin(frameIdx * 0.04)).roundToInt()
            val cy = (26.0 + 3.0 * kotlin.math.cos(frameIdx * 0.03)).roundToInt()

            val frame = if (torchOn) {
                buildFrame(width, height, background = 5, spots = listOf(Triple(cx, cy, 240)), spotRadius = 4)
            } else {
                buildFrame(width, height, background = 5)
            }

            val tracked = tracker.trackAndMeasure(frame, width, height, width, 1, ts, 0.10f)
            val decoded = decoder.processSample(ts, tracked.meanLuma)
            for (event in decoded.events) {
                if (event is OpticalSignalDecoder.Event.PacketReceived) {
                    received.add(event.message)
                }
            }

            ts += framePeriodNs
            frameIdx++
        }

        assertEquals(listOf(message), received)
    }

    @Test
    fun mapsSensorCoordinatesToPreviewCorrectly() {
        // Center of 640x480 sensor at 90° orientation maps to center of 1000x800 view
        val center = BrightSpotTracker.mapSensorNormToPreview(
            normX = 0.5f,
            normY = 0.5f,
            sensorOrientation = 90,
            streamWidth = 640,
            streamHeight = 480,
            viewWidth = 1000f,
            viewHeight = 800f,
            roiFraction = 0.10f
        )
        assertEquals(500f, center.centerX, 0.5f)
        assertEquals(400f, center.centerY, 0.5f)
        assertEquals(100f, center.boxSize, 0.5f)

        // At 90° CW: sensor (u=0.5, v=0.0) -> portraitU = 1 - 0 = 1.0 (right edge), portraitV = 0.5 (vertical center)
        val rightEdge = BrightSpotTracker.mapSensorNormToPreview(
            normX = 0.5f,
            normY = 0.0f,
            sensorOrientation = 90,
            streamWidth = 640,
            streamHeight = 480,
            viewWidth = 1000f,
            viewHeight = 800f,
            roiFraction = 0.10f
        )
        assertEquals(1000f, rightEdge.centerX, 0.5f)
        assertEquals(400f, rightEdge.centerY, 0.5f)
    }
}

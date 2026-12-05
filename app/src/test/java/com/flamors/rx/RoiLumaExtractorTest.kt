package com.flamors.rx

import org.junit.Assert.assertEquals
import org.junit.Test
import java.nio.ByteBuffer

class RoiLumaExtractorTest {

    @Test
    fun measuresOnlyInsideCenterRoiAndIgnoresOuterBrightPixels() {
        val width = 100
        val height = 100
        val rowStride = 128 // padded row stride > width
        val buf = ByteBuffer.allocate(rowStride * height)

        // Fill entire frame with bright border (250)
        for (y in 0 until height) {
            for (x in 0 until width) {
                buf.put(y * rowStride + x, 250.toByte())
            }
        }

        // Fill center 10x10 ROI (x: 45..54, y: 45..54) with luma 40
        for (y in 45 until 55) {
            for (x in 45 until 55) {
                buf.put(y * rowStride + x, 40.toByte())
            }
        }

        val measurement = RoiLumaExtractor.measureCenterRoi(
            yBuffer = buf,
            imageWidth = width,
            imageHeight = height,
            rowStride = rowStride,
            pixelStride = 1,
            roiFraction = 0.10f
        )

        assertEquals(10, measurement.roiWidth)
        assertEquals(10, measurement.roiHeight)
        assertEquals(100, measurement.pixelCount)
        assertEquals(40f, measurement.meanLuma, 0.001f)
        assertEquals(40, measurement.peakLuma)
    }

    @Test
    fun measureWindowTracksOffCenterAndClampsAtImageEdges() {
        val width = 100
        val height = 100
        val rowStride = 112
        val buf = ByteBuffer.allocate(rowStride * height)

        // Fill dark background (5)
        for (y in 0 until height) {
            for (x in 0 until width) {
                buf.put(y * rowStride + x, 5.toByte())
            }
        }

        // Put a bright 10x10 block at top-left corner (0..9, 0..9)
        for (y in 0 until 10) {
            for (x in 0 until 10) {
                buf.put(y * rowStride + x, 220.toByte())
            }
        }

        // Request center at (2, 2): should clamp to (0..9, 0..9)
        val measurement = RoiLumaExtractor.measureWindow(
            yBuffer = buf,
            imageWidth = width,
            imageHeight = height,
            rowStride = rowStride,
            pixelStride = 1,
            centerX = 2f,
            centerY = 2f,
            roiFraction = 0.10f
        )

        assertEquals(10, measurement.roiWidth)
        assertEquals(10, measurement.roiHeight)
        assertEquals(100, measurement.pixelCount)
        assertEquals(220f, measurement.meanLuma, 0.001f)
        assertEquals(220, measurement.peakLuma)
    }
}

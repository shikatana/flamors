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
}

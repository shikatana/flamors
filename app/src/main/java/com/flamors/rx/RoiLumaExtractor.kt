package com.flamors.rx

import java.nio.ByteBuffer
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Zero-allocation Y-plane (Luma) Region-of-Interest extractor for `YUV_420_888` camera frames.
 *
 * Strictly averages luminance pixels inside the centered targeting reticle ROI.
 */
object RoiLumaExtractor {

    data class RoiMeasurement(
        val meanLuma: Float,
        val peakLuma: Int,
        val pixelCount: Int,
        val roiWidth: Int,
        val roiHeight: Int
    )

    /**
     * Computes average Y-channel luminance strictly inside the centered square ROI.
     *
     * @param yBuffer ByteBuffer from `image.planes[0].buffer`
     * @param imageWidth full image width in pixels
     * @param imageHeight full image height in pixels
     * @param rowStride `image.planes[0].rowStride`
     * @param pixelStride `image.planes[0].pixelStride`
     * @param roiFraction side length of the square ROI as a fraction of `min(imageWidth, imageHeight)` (e.g. 0.08f)
     */
    fun measureCenterRoi(
        yBuffer: ByteBuffer,
        imageWidth: Int,
        imageHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        roiFraction: Float = 0.10f
    ): RoiMeasurement {
        if (imageWidth <= 0 || imageHeight <= 0) {
            return RoiMeasurement(0f, 0, 0, 0, 0)
        }

        val clampedFraction = roiFraction.coerceIn(0.03f, 0.50f)
        val roiSize = (min(imageWidth, imageHeight) * clampedFraction).roundToInt().coerceAtLeast(4)

        val startX = ((imageWidth - roiSize) / 2).coerceAtLeast(0)
        val startY = ((imageHeight - roiSize) / 2).coerceAtLeast(0)
        return measureRect(
            yBuffer = yBuffer,
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            rowStride = rowStride,
            pixelStride = pixelStride,
            startX = startX,
            startY = startY,
            roiSize = roiSize
        )
    }

    /**
     * Computes average Y-channel luminance inside a square ROI centered at ([centerX], [centerY]),
     * clamped to stay within the image bounds.
     */
    fun measureWindow(
        yBuffer: ByteBuffer,
        imageWidth: Int,
        imageHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        centerX: Float,
        centerY: Float,
        roiFraction: Float = 0.10f
    ): RoiMeasurement {
        if (imageWidth <= 0 || imageHeight <= 0) {
            return RoiMeasurement(0f, 0, 0, 0, 0)
        }

        val clampedFraction = roiFraction.coerceIn(0.03f, 0.50f)
        val roiSize = (min(imageWidth, imageHeight) * clampedFraction).roundToInt().coerceAtLeast(4)

        val maxStartX = (imageWidth - roiSize).coerceAtLeast(0)
        val maxStartY = (imageHeight - roiSize).coerceAtLeast(0)
        val startX = (centerX - roiSize / 2f).roundToInt().coerceIn(0, maxStartX)
        val startY = (centerY - roiSize / 2f).roundToInt().coerceIn(0, maxStartY)

        return measureRect(
            yBuffer = yBuffer,
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            rowStride = rowStride,
            pixelStride = pixelStride,
            startX = startX,
            startY = startY,
            roiSize = roiSize
        )
    }

    private fun measureRect(
        yBuffer: ByteBuffer,
        imageWidth: Int,
        imageHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        startX: Int,
        startY: Int,
        roiSize: Int
    ): RoiMeasurement {
        val endX = (startX + roiSize).coerceAtMost(imageWidth)
        val endY = (startY + roiSize).coerceAtMost(imageHeight)

        val capacity = yBuffer.limit()
        var sum = 0L
        var peak = 0
        var count = 0

        for (y in startY until endY) {
            val rowOffset = y * rowStride
            var x = startX
            while (x < endX) {
                val idx = rowOffset + x * pixelStride
                if (idx in 0 until capacity) {
                    val luma = yBuffer.get(idx).toInt() and 0xFF
                    sum += luma
                    if (luma > peak) peak = luma
                    count++
                }
                x++
            }
        }

        val mean = if (count > 0) sum.toFloat() / count.toFloat() else 0f
        return RoiMeasurement(
            meanLuma = mean,
            peakLuma = peak,
            pixelCount = count,
            roiWidth = endX - startX,
            roiHeight = endY - startY
        )
    }
}

package com.flamors.rx

import java.nio.ByteBuffer
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Full-frame bright-spot detector and dynamic ROI tracker for `YUV_420_888` Y-plane frames.
 *
 * Eliminates the need to align a distant flashlight inside a fixed center reticle:
 *  - Scans the full frame (stride-sampled for low latency at 30/60 FPS) to locate the brightest
 *    active light source above the ambient noise floor.
 *  - Locks a dynamic tracking window around the detected light source and re-centers it on every
 *    visible frame via brightness-weighted centroid refinement so hand tremor does not lose lock.
 *  - Holds the locked window position across dark/OFF frames (up to [holdTimeoutNs]) so Manchester
 *    LOW half-bits and inter-frame pauses accurately sample the dark baseline at the emitter location.
 */
class BrightSpotTracker(
    private val minSpotDelta: Float = DEFAULT_MIN_SPOT_DELTA,
    private val minAbsolutePeak: Int = DEFAULT_MIN_ABSOLUTE_PEAK,
    private val holdTimeoutNs: Long = DEFAULT_HOLD_TIMEOUT_NS,
    private val scanStride: Int = DEFAULT_SCAN_STRIDE,
    private val localSearchRadiusFactor: Float = DEFAULT_LOCAL_SEARCH_RADIUS_FACTOR
) {
    companion object {
        const val DEFAULT_MIN_SPOT_DELTA = 20f
        const val DEFAULT_MIN_ABSOLUTE_PEAK = 28
        const val DEFAULT_HOLD_TIMEOUT_NS = 1_500_000_000L // 1.5s dark-hold bridges 250ms bits & 500ms loop pauses
        const val DEFAULT_SCAN_STRIDE = 2
        const val DEFAULT_LOCAL_SEARCH_RADIUS_FACTOR = 0.14f

        /**
         * Maps normalized sensor coordinates ([normX], [normY]) in `[0, 1]` to preview canvas
         * coordinates accounting for [sensorOrientation] and the center-crop transform used by
         * the Camera2 `TextureView`.
         */
        fun mapSensorNormToPreview(
            normX: Float,
            normY: Float,
            sensorOrientation: Int,
            streamWidth: Int,
            streamHeight: Int,
            viewWidth: Float,
            viewHeight: Float,
            roiFraction: Float
        ): PreviewTrackingBox {
            if (streamWidth <= 0 || streamHeight <= 0 || viewWidth <= 0f || viewHeight <= 0f) {
                return PreviewTrackingBox(
                    centerX = viewWidth * 0.5f,
                    centerY = viewHeight * 0.5f,
                    boxSize = min(viewWidth, viewHeight) * roiFraction.coerceIn(0.05f, 0.25f)
                )
            }

            val u = normX.coerceIn(0f, 1f)
            val v = normY.coerceIn(0f, 1f)
            val normalizedOrient = ((sensorOrientation % 360) + 360) % 360

            val portraitU: Float
            val portraitV: Float
            when (normalizedOrient) {
                90 -> {
                    portraitU = 1f - v
                    portraitV = u
                }
                180 -> {
                    portraitU = 1f - u
                    portraitV = 1f - v
                }
                270 -> {
                    portraitU = v
                    portraitV = 1f - u
                }
                else -> {
                    portraitU = u
                    portraitV = v
                }
            }

            val bufferW: Float
            val bufferH: Float
            if (normalizedOrient == 90 || normalizedOrient == 270) {
                bufferW = min(streamWidth, streamHeight).toFloat()
                bufferH = maxOf(streamWidth, streamHeight).toFloat()
            } else {
                bufferW = streamWidth.toFloat()
                bufferH = streamHeight.toFloat()
            }

            val bufferAspect = bufferW / bufferH
            val viewAspect = viewWidth / viewHeight

            val scaleX: Float
            val scaleY: Float
            if (viewAspect > bufferAspect) {
                scaleX = 1f
                scaleY = viewAspect / bufferAspect
            } else {
                scaleX = bufferAspect / viewAspect
                scaleY = 1f
            }

            val viewU = 0.5f + (portraitU - 0.5f) * scaleX
            val viewV = 0.5f + (portraitV - 0.5f) * scaleY

            val clampedFraction = roiFraction.coerceIn(0.03f, 0.50f)
            val minBufferDim = min(bufferW, bufferH)
            val boxSize = (minBufferDim / bufferW) * clampedFraction * scaleX * viewWidth

            return PreviewTrackingBox(
                centerX = viewU * viewWidth,
                centerY = viewV * viewHeight,
                boxSize = boxSize
            )
        }
    }

    data class PreviewTrackingBox(
        val centerX: Float,
        val centerY: Float,
        val boxSize: Float
    )

    data class TrackedRoiMeasurement(
        val meanLuma: Float,
        val peakLuma: Int,
        val pixelCount: Int,
        val roiWidth: Int,
        val roiHeight: Int,
        val centerXNorm: Float,
        val centerYNorm: Float,
        val isLocked: Boolean,
        val spotVisible: Boolean,
        val backgroundLuma: Float
    ) {
        fun toRoiMeasurement(): RoiLumaExtractor.RoiMeasurement = RoiLumaExtractor.RoiMeasurement(
            meanLuma = meanLuma,
            peakLuma = peakLuma,
            pixelCount = pixelCount,
            roiWidth = roiWidth,
            roiHeight = roiHeight
        )
    }

    private var isLocked: Boolean = false
    private var lockedCenterX: Float = 0f
    private var lockedCenterY: Float = 0f
    private var lastBrightTimestampNs: Long = 0L
    private var lastImageWidth: Int = 0
    private var lastImageHeight: Int = 0

    // Reusable scratch fields to keep per-frame allocations at zero during scanning
    private var foundPeakLuma: Int = 0
    private var foundPeakX: Int = 0
    private var foundPeakY: Int = 0
    private var refinedCenterX: Float = 0f
    private var refinedCenterY: Float = 0f

    fun reset() {
        isLocked = false
        lockedCenterX = 0f
        lockedCenterY = 0f
        lastBrightTimestampNs = 0L
        lastImageWidth = 0
        lastImageHeight = 0
    }

    fun trackAndMeasure(
        yBuffer: ByteBuffer,
        imageWidth: Int,
        imageHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        timestampNs: Long,
        roiFraction: Float = 0.10f
    ): TrackedRoiMeasurement {
        if (imageWidth <= 0 || imageHeight <= 0) {
            return TrackedRoiMeasurement(
                meanLuma = 0f,
                peakLuma = 0,
                pixelCount = 0,
                roiWidth = 0,
                roiHeight = 0,
                centerXNorm = 0.5f,
                centerYNorm = 0.5f,
                isLocked = false,
                spotVisible = false,
                backgroundLuma = 0f
            )
        }

        if (imageWidth != lastImageWidth || imageHeight != lastImageHeight) {
            reset()
            lastImageWidth = imageWidth
            lastImageHeight = imageHeight
        }

        val capacity = yBuffer.limit()
        val clampedFraction = roiFraction.coerceIn(0.03f, 0.50f)
        val minDim = min(imageWidth, imageHeight)
        val roiSize = (minDim * clampedFraction).roundToInt().coerceAtLeast(4)
        val refineRadius = (roiSize / 2).coerceIn(2, 16)

        val backgroundMean = estimateBackgroundLuma(
            yBuffer = yBuffer,
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            rowStride = rowStride,
            pixelStride = pixelStride,
            capacity = capacity
        )

        var spotVisible = false

        if (isLocked) {
            val searchRadius = maxOf(roiSize, (minDim * localSearchRadiusFactor).roundToInt())
            val localStep = if (searchRadius <= 48) 1 else 2
            val minX = (lockedCenterX.roundToInt() - searchRadius).coerceAtLeast(0)
            val maxX = (lockedCenterX.roundToInt() + searchRadius).coerceAtMost(imageWidth - 1)
            val minY = (lockedCenterY.roundToInt() - searchRadius).coerceAtLeast(0)
            val maxY = (lockedCenterY.roundToInt() + searchRadius).coerceAtMost(imageHeight - 1)

            scanRegionForPeak(
                yBuffer = yBuffer,
                rowStride = rowStride,
                pixelStride = pixelStride,
                capacity = capacity,
                startX = minX,
                endX = maxX,
                startY = minY,
                endY = maxY,
                step = localStep
            )

            if (isAboveNoiseFloor(foundPeakLuma, backgroundMean)) {
                refineCentroid(
                    yBuffer = yBuffer,
                    imageWidth = imageWidth,
                    imageHeight = imageHeight,
                    rowStride = rowStride,
                    pixelStride = pixelStride,
                    capacity = capacity,
                    peakX = foundPeakX,
                    peakY = foundPeakY,
                    peakLuma = foundPeakLuma,
                    backgroundMean = backgroundMean,
                    radius = refineRadius
                )
                lockedCenterX = refinedCenterX
                lockedCenterY = refinedCenterY
                lastBrightTimestampNs = timestampNs
                spotVisible = true
            } else {
                val elapsedDarkNs = timestampNs - lastBrightTimestampNs
                if (elapsedDarkNs < 0L) {
                    // Guard against non-monotonic timestamps
                    lastBrightTimestampNs = timestampNs
                } else if (elapsedDarkNs > holdTimeoutNs) {
                    // Lock timed out after sustained darkness; fall through to full-frame search
                    isLocked = false
                }
            }
        }

        if (!isLocked) {
            val effectiveStride = if (minDim <= 128) 1 else scanStride.coerceAtLeast(1)
            scanRegionForPeak(
                yBuffer = yBuffer,
                rowStride = rowStride,
                pixelStride = pixelStride,
                capacity = capacity,
                startX = 0,
                endX = imageWidth - 1,
                startY = 0,
                endY = imageHeight - 1,
                step = effectiveStride
            )

            if (isAboveNoiseFloor(foundPeakLuma, backgroundMean)) {
                refineCentroid(
                    yBuffer = yBuffer,
                    imageWidth = imageWidth,
                    imageHeight = imageHeight,
                    rowStride = rowStride,
                    pixelStride = pixelStride,
                    capacity = capacity,
                    peakX = foundPeakX,
                    peakY = foundPeakY,
                    peakLuma = foundPeakLuma,
                    backgroundMean = backgroundMean,
                    radius = refineRadius
                )
                lockedCenterX = refinedCenterX
                lockedCenterY = refinedCenterY
                lastBrightTimestampNs = timestampNs
                isLocked = true
                spotVisible = true
            }
        }

        val sampleCenterX = if (isLocked) lockedCenterX else imageWidth * 0.5f
        val sampleCenterY = if (isLocked) lockedCenterY else imageHeight * 0.5f

        val measurement = RoiLumaExtractor.measureWindow(
            yBuffer = yBuffer,
            imageWidth = imageWidth,
            imageHeight = imageHeight,
            rowStride = rowStride,
            pixelStride = pixelStride,
            centerX = sampleCenterX,
            centerY = sampleCenterY,
            roiFraction = clampedFraction
        )

        return TrackedRoiMeasurement(
            meanLuma = measurement.meanLuma,
            peakLuma = measurement.peakLuma,
            pixelCount = measurement.pixelCount,
            roiWidth = measurement.roiWidth,
            roiHeight = measurement.roiHeight,
            centerXNorm = (sampleCenterX / imageWidth.toFloat()).coerceIn(0f, 1f),
            centerYNorm = (sampleCenterY / imageHeight.toFloat()).coerceIn(0f, 1f),
            isLocked = isLocked,
            spotVisible = spotVisible,
            backgroundLuma = backgroundMean
        )
    }

    private fun isAboveNoiseFloor(peakLuma: Int, backgroundMean: Float): Boolean {
        return peakLuma >= minAbsolutePeak && (peakLuma - backgroundMean) >= minSpotDelta
    }

    private fun estimateBackgroundLuma(
        yBuffer: ByteBuffer,
        imageWidth: Int,
        imageHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        capacity: Int
    ): Float {
        val step = (min(imageWidth, imageHeight) / 24).coerceIn(2, 16)
        var sum = 0L
        var count = 0
        var y = 0
        while (y < imageHeight) {
            val rowOffset = y * rowStride
            var x = 0
            while (x < imageWidth) {
                val idx = rowOffset + x * pixelStride
                if (idx in 0 until capacity) {
                    sum += (yBuffer.get(idx).toInt() and 0xFF)
                    count++
                }
                x += step
            }
            y += step
        }
        return if (count > 0) sum.toFloat() / count.toFloat() else 0f
    }

    private fun scanRegionForPeak(
        yBuffer: ByteBuffer,
        rowStride: Int,
        pixelStride: Int,
        capacity: Int,
        startX: Int,
        endX: Int,
        startY: Int,
        endY: Int,
        step: Int
    ) {
        var bestVal = -1
        var bestX = startX
        var bestY = startY

        var y = startY
        while (y <= endY) {
            val rowOffset = y * rowStride
            var x = startX
            while (x <= endX) {
                val idx = rowOffset + x * pixelStride
                if (idx in 0 until capacity) {
                    val luma = yBuffer.get(idx).toInt() and 0xFF
                    if (luma > bestVal) {
                        bestVal = luma
                        bestX = x
                        bestY = y
                    }
                }
                x += step
            }
            y += step
        }

        foundPeakLuma = bestVal.coerceAtLeast(0)
        foundPeakX = bestX
        foundPeakY = bestY
    }

    private fun refineCentroid(
        yBuffer: ByteBuffer,
        imageWidth: Int,
        imageHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        capacity: Int,
        peakX: Int,
        peakY: Int,
        peakLuma: Int,
        backgroundMean: Float,
        radius: Int
    ) {
        val minX = (peakX - radius).coerceAtLeast(0)
        val maxX = (peakX + radius).coerceAtMost(imageWidth - 1)
        val minY = (peakY - radius).coerceAtLeast(0)
        val maxY = (peakY + radius).coerceAtMost(imageHeight - 1)
        val threshold = backgroundMean + (peakLuma - backgroundMean) * 0.5f

        var sumWX = 0.0
        var sumWY = 0.0
        var sumW = 0.0

        for (y in minY..maxY) {
            val rowOffset = y * rowStride
            for (x in minX..maxX) {
                val idx = rowOffset + x * pixelStride
                if (idx in 0 until capacity) {
                    val luma = (yBuffer.get(idx).toInt() and 0xFF).toFloat()
                    if (luma >= threshold) {
                        val w = (luma - backgroundMean).coerceAtLeast(1f).toDouble()
                        sumWX += x * w
                        sumWY += y * w
                        sumW += w
                    }
                }
            }
        }

        if (sumW > 0.0) {
            refinedCenterX = (sumWX / sumW).toFloat()
            refinedCenterY = (sumWY / sumW).toFloat()
        } else {
            refinedCenterX = peakX.toFloat()
            refinedCenterY = peakY.toFloat()
        }
    }
}

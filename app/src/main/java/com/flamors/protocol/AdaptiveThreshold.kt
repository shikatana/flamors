package com.flamors.protocol

import kotlin.math.exp

/**
 * Adaptive envelope tracker with explicit Schmitt-trigger hysteresis (`highThreshold` /
 * `lowThreshold`, defaulting to 60% and 40% of the recent peak-to-peak range) and sub-frame
 * linear edge interpolation in hardware nanosecond timestamps.
 *
 * Tracks fast-attack / slow-decay min & max luminance envelopes so the Schmitt thresholds
 * automatically adapt to distant flashlights, ambient illumination drift, slow LED fall-off,
 * and sensor noise without generating false edges.
 */
class AdaptiveThreshold(
    private val minContrast: Float = 8.0f,
    private val decayTauMs: Float = 1800f,
    private val highThresholdFraction: Float = 0.60f,
    private val lowThresholdFraction: Float = 0.40f
) {
    init {
        require(lowThresholdFraction in 0.05f..0.90f) {
            "lowThresholdFraction must be in [0.05, 0.90], got $lowThresholdFraction"
        }
        require(highThresholdFraction in 0.10f..0.95f && highThresholdFraction > lowThresholdFraction) {
            "highThresholdFraction must exceed lowThresholdFraction ($lowThresholdFraction < $highThresholdFraction)"
        }
    }

    data class Sample(
        val timestampNs: Long,
        val luma: Float,
        val threshold: Float,
        val highThreshold: Float,
        val lowThreshold: Float,
        val envelopeMin: Float,
        val envelopeMax: Float,
        val contrast: Float,
        val digitalState: Boolean,
        val edgeDetected: Boolean,
        val edgeTimestampNs: Long
    )

    private var initialized = false
    private var envelopeMax = 0f
    private var envelopeMin = 0f
    private var lastTimestampNs = 0L
    private var lastLuma = 0f
    private var currentState = false

    fun reset() {
        initialized = false
        envelopeMax = 0f
        envelopeMin = 0f
        lastTimestampNs = 0L
        lastLuma = 0f
        currentState = false
    }

    fun process(timestampNs: Long, rawLuma: Float): Sample {
        val luma = rawLuma.coerceIn(0f, 255f)

        if (!initialized) {
            initialized = true
            envelopeMax = luma
            envelopeMin = luma
            lastTimestampNs = timestampNs
            lastLuma = luma
            currentState = false
            return Sample(
                timestampNs = timestampNs,
                luma = luma,
                threshold = luma,
                highThreshold = luma,
                lowThreshold = luma,
                envelopeMin = envelopeMin,
                envelopeMax = envelopeMax,
                contrast = 0f,
                digitalState = false,
                edgeDetected = false,
                edgeTimestampNs = timestampNs
            )
        }

        val dtNs = (timestampNs - lastTimestampNs).coerceAtLeast(0L)
        val dtMs = (dtNs / 1_000_000f).coerceAtMost(500f)
        val alpha = if (decayTauMs > 0f) {
            1f - exp((-dtMs / decayTauMs).toDouble()).toFloat()
        } else {
            0f
        }

        // Fast attack, slow decay envelope tracking
        if (luma >= envelopeMax) {
            envelopeMax = luma
        } else {
            envelopeMax += (luma - envelopeMax) * alpha
        }

        if (luma <= envelopeMin) {
            envelopeMin = luma
        } else {
            envelopeMin += (luma - envelopeMin) * alpha
        }

        if (envelopeMax < envelopeMin) {
            envelopeMax = luma
            envelopeMin = luma
        }

        val contrast = envelopeMax - envelopeMin
        val highThreshold = envelopeMin + contrast * highThresholdFraction
        val lowThreshold = envelopeMin + contrast * lowThresholdFraction
        val threshold = (highThreshold + lowThreshold) * 0.5f

        val previousState = currentState
        val newState = if (contrast < minContrast) {
            false
        } else {
            when {
                !previousState && luma >= highThreshold -> true
                previousState && luma <= lowThreshold -> false
                else -> previousState
            }
        }

        val edgeDetected = newState != previousState
        val edgeTimestampNs = if (edgeDetected && dtNs > 0L) {
            val crossingLevel = if (newState) highThreshold else lowThreshold
            interpolateCrossingTimestamp(
                prevTs = lastTimestampNs,
                currTs = timestampNs,
                prevVal = lastLuma,
                currVal = luma,
                level = crossingLevel
            )
        } else {
            timestampNs
        }

        currentState = newState
        lastTimestampNs = timestampNs
        lastLuma = luma

        return Sample(
            timestampNs = timestampNs,
            luma = luma,
            threshold = threshold,
            highThreshold = highThreshold,
            lowThreshold = lowThreshold,
            envelopeMin = envelopeMin,
            envelopeMax = envelopeMax,
            contrast = contrast,
            digitalState = newState,
            edgeDetected = edgeDetected,
            edgeTimestampNs = edgeTimestampNs
        )
    }

    private fun interpolateCrossingTimestamp(
        prevTs: Long,
        currTs: Long,
        prevVal: Float,
        currVal: Float,
        level: Float
    ): Long {
        val delta = currVal - prevVal
        if (delta == 0f) return currTs
        val fraction = ((level - prevVal) / delta).coerceIn(0f, 1f)
        return prevTs + ((currTs - prevTs) * fraction).toLong()
    }
}

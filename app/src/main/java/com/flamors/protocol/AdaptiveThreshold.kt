package com.flamors.protocol

import kotlin.math.exp

/**
 * Adaptive envelope tracker with Schmitt-trigger hysteresis and sub-frame linear edge
 * interpolation for optical OOK/Manchester reception.
 *
 * Tracks fast-attack / slow-decay min & max luminance envelopes so the midpoint threshold
 * automatically adapts to distant flashlights, ambient illumination drift, and sensor noise.
 */
class AdaptiveThreshold(
    private val minContrast: Float = 8.0f,
    private val decayTauMs: Float = 1800f,
    private val hysteresisRatio: Float = 0.15f
) {
    data class Sample(
        val timestampNs: Long,
        val luma: Float,
        val threshold: Float,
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
        val threshold = (envelopeMin + envelopeMax) * 0.5f
        val hysteresis = contrast * hysteresisRatio

        val previousState = currentState
        val newState = if (contrast < minContrast) {
            false
        } else {
            when {
                !previousState && luma >= threshold + hysteresis -> true
                previousState && luma <= threshold - hysteresis -> false
                else -> previousState
            }
        }

        val edgeDetected = newState != previousState
        val edgeTimestampNs = if (edgeDetected && dtNs > 0L) {
            interpolateCrossingTimestamp(
                prevTs = lastTimestampNs,
                currTs = timestampNs,
                prevVal = lastLuma,
                currVal = luma,
                level = threshold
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

package com.flamors.protocol

/**
 * Real-time streaming optical signal decoder with automatic bit-rate detection (auto-baud):
 *   ROI Luma samples (hardware ns timestamps) -> AdaptiveThreshold (Schmitt-trigger hysteresis) ->
 *   Rising-to-Rising / Falling-to-Falling Preamble & SFD Auto-Baud Matcher (asymmetry-cancelling) ->
 *   Bias-Compensated Edge PLL Clock Recovery -> Manchester Decoder -> Frame Assembler -> CRC-8.
 *
 * Automatically locks onto any transmitter bit duration in [MIN_BIT_DURATION_MS, MAX_BIT_DURATION_MS]
 * (50 ms - 250 ms, i.e. 4 bps - 20 bps) from the incoming Preamble (0xAA) + SFD (0x7E) pulse ratios,
 * cancelling out asymmetric flashlight turn-on vs. turn-off latency.
 */
class OpticalSignalDecoder(
    bitDurationMs: Int = DEFAULT_BIT_DURATION_MS,
    private val adaptiveThreshold: AdaptiveThreshold = AdaptiveThreshold()
) {
    companion object {
        const val MIN_BIT_DURATION_MS = 50
        const val MAX_BIT_DURATION_MS = 250
        const val DEFAULT_BIT_DURATION_MS = 100

        private const val PLL_ALPHA = 0.15
        private const val PLL_MIN_FACTOR = 0.65
        private const val PLL_MAX_FACTOR = 1.35

        // Relaxed Manchester timing boundaries (+/-35-40% tolerance around 1T and 2T)
        private const val GLITCH_THRESHOLD_FACTOR = 0.30
        private const val SHORT_LONG_BOUNDARY_FACTOR = 1.50
        private const val LONG_IDLE_BOUNDARY_FACTOR = 2.80

        // Auto-baud search bounds covering 50..250 ms/bit (25..125 ms half-bit) plus generous margin
        private const val AUTO_BAUD_MIN_BIT_MS = 35.0
        private const val AUTO_BAUD_MAX_BIT_MS = 330.0
        private const val SEARCH_MIN_PULSE_NS = 7_000_000L       // 7 ms glitch floor during sync search
        private const val SEARCH_MAX_PULSE_NS = 450_000_000L     // 450 ms idle reset during sync search
        private const val SIGNAL_ACTIVE_TIMEOUT_NS = 650_000_000L

        // Pulse-ratio sync matcher for trailing Preamble (1010) + SFD (01111110):
        // 18 alternating pulses starting with LOW (L L, H H, L L, H, L, H H, 10x 1T, L L, H[H]).
        // Indices 0..15 consist of exactly 8 LOW pulses (10T nominal) and 8 HIGH pulses (10T nominal),
        // forming 8 full rising-to-rising / falling-to-falling cycles totaling 20T with zero asymmetry error.
        private const val SYNC_PULSE_COUNT = 18
        private const val RAW_PULSE_CAPACITY = 24
        private val SYNC_LONG_INDICES = booleanArrayOf(
            true,  // 0: L L (2T)
            true,  // 1: H H (2T)
            true,  // 2: L L (2T)
            false, // 3: H   (1T)
            false, // 4: L   (1T)
            true,  // 5: H H (2T)
            false, // 6: L   (1T)
            false, // 7: H   (1T)
            false, // 8: L   (1T)
            false, // 9: H   (1T)
            false, // 10: L  (1T)
            false, // 11: H  (1T)
            false, // 12: L  (1T)
            false, // 13: H  (1T)
            false, // 14: L  (1T)
            false, // 15: H  (1T)
            true   // 16: L L (2T)
            // 17: H (1T if LENGTH MSB == 0, or 2T if LENGTH MSB == 1)
        )
    }

    enum class State {
        SEARCHING_SYNC,
        RECEIVING_LENGTH,
        RECEIVING_PAYLOAD,
        RECEIVING_CRC
    }

    enum class FailureReason {
        NONE,
        NO_PREAMBLE,
        SFD_FAIL,
        LENGTH_ERR,
        CRC_FAIL
    }

    sealed class Event {
        data class SyncLocked(
            val timestampNs: Long,
            val detectedBitDurationMs: Float = DEFAULT_BIT_DURATION_MS.toFloat()
        ) : Event()

        data class PacketReceived(
            val message: String,
            val payloadBytes: ByteArray,
            val crc8: Byte,
            val contrast: Float,
            val timestampNs: Long,
            val detectedBitDurationMs: Float = DEFAULT_BIT_DURATION_MS.toFloat()
        ) : Event() {
            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is PacketReceived) return false
                return message == other.message &&
                    payloadBytes.contentEquals(other.payloadBytes) &&
                    crc8 == other.crc8 &&
                    contrast == other.contrast &&
                    timestampNs == other.timestampNs &&
                    detectedBitDurationMs == other.detectedBitDurationMs
            }

            override fun hashCode(): Int {
                var result = message.hashCode()
                result = 31 * result + payloadBytes.contentHashCode()
                result = 31 * result + crc8.hashCode()
                result = 31 * result + contrast.hashCode()
                result = 31 * result + timestampNs.hashCode()
                result = 31 * result + detectedBitDurationMs.hashCode()
                return result
            }
        }

        data class CrcError(
            val expectedCrc: Byte,
            val actualCrc: Byte,
            val payloadLength: Int,
            val timestampNs: Long
        ) : Event()

        data class ManchesterViolation(val timestampNs: Long) : Event()
        data class FrameTimeout(val timestampNs: Long) : Event()
    }

    data class ProcessResult(
        val sample: AdaptiveThreshold.Sample,
        val state: State,
        val estimatedBitDurationMs: Float,
        val detectedBitDurationMs: Float?,
        val detectedBps: Float?,
        val signalActive: Boolean,
        val frameProgress: Float,
        val lastFailureReason: FailureReason,
        val lastRawBitCount: Int,
        val events: List<Event>
    )

    private var nominalHalfBitNs: Double =
        bitDurationMs.coerceIn(MIN_BIT_DURATION_MS, MAX_BIT_DURATION_MS) * 500_000.0
    private var lockedHalfBitNs: Double = nominalHalfBitNs
    private var estimatedHalfBitNs: Double = nominalHalfBitNs
    private var asymmetryBiasNs: Double = 0.0
    private var detectedBitDurationMs: Float? = null

    var state: State = State.SEARCHING_SYNC
        private set

    private var lastEdgeNs: Long = 0L
    private var lastEdgeState: Boolean = false
    private var lastContrast: Float = 0f

    // Raw pulse history for scale-invariant auto-baud Preamble+SFD matching
    private val rawPulseStates = BooleanArray(RAW_PULSE_CAPACITY)
    private val rawPulseDurationsNs = LongArray(RAW_PULSE_CAPACITY)
    private var rawPulseCount = 0

    // Diagnostic telemetry
    private var preamblePreviewSeen = false
    private var burstPulseCount = 0
    private var currentFrameBitCount = 0
    private var lastFailureReason: FailureReason = FailureReason.NONE
    private var lastRawBitCount: Int = 0

    // Active frame reception buffers
    private var pendingFirstHalf: Boolean? = null
    private var currentByteAccumulator = 0
    private var currentByteBitCount = 0
    private var expectedPayloadLength = 0
    private var payloadBuffer = ByteArray(0)
    private var payloadIndex = 0

    fun setBitDurationMs(bitDurationMs: Int) {
        val clamped = bitDurationMs.coerceIn(MIN_BIT_DURATION_MS, MAX_BIT_DURATION_MS)
        nominalHalfBitNs = clamped * 500_000.0
        reset()
    }

    fun getBitDurationMs(): Int = (estimatedHalfBitNs / 500_000.0).toInt()

    fun getDetectedBitDurationMs(): Float? = detectedBitDurationMs

    fun getLastFailureReason(): FailureReason = lastFailureReason

    fun getLastRawBitCount(): Int = lastRawBitCount

    fun reset() {
        adaptiveThreshold.reset()
        lockedHalfBitNs = nominalHalfBitNs
        estimatedHalfBitNs = nominalHalfBitNs
        asymmetryBiasNs = 0.0
        detectedBitDurationMs = null
        state = State.SEARCHING_SYNC
        lastEdgeNs = 0L
        lastEdgeState = false
        lastContrast = 0f
        rawPulseCount = 0
        preamblePreviewSeen = false
        burstPulseCount = 0
        currentFrameBitCount = 0
        lastFailureReason = FailureReason.NONE
        lastRawBitCount = 0
        resetFrameState()
    }

    private fun resetFrameState() {
        pendingFirstHalf = null
        currentByteAccumulator = 0
        currentByteBitCount = 0
        expectedPayloadLength = 0
        payloadBuffer = ByteArray(0)
        payloadIndex = 0
    }

    fun processSample(timestampNs: Long, luma: Float): ProcessResult {
        val sample = adaptiveThreshold.process(timestampNs, luma)
        lastContrast = sample.contrast
        val events = mutableListOf<Event>()

        if (sample.edgeDetected) {
            handleEdge(
                edgeTimestampNs = sample.edgeTimestampNs,
                newState = sample.digitalState,
                events = events
            )
        } else if (state != State.SEARCHING_SYNC && lastEdgeNs != 0L) {
            handleNonEdgeTimeoutCheck(sample.timestampNs, events)
        } else if (state == State.SEARCHING_SYNC && burstPulseCount > 0 && lastEdgeNs != 0L) {
            val idleNs = timestampNs - lastEdgeNs
            if (idleNs > SIGNAL_ACTIVE_TIMEOUT_NS) {
                finalizeFailedSearchBurst()
            }
        }

        val isSignalActive = lastEdgeNs != 0L && (timestampNs - lastEdgeNs) in 0L..SIGNAL_ACTIVE_TIMEOUT_NS
        val detectedMs = detectedBitDurationMs
        val detectedBps = detectedMs?.let { if (it > 0f) 1000f / it else null }

        return ProcessResult(
            sample = sample,
            state = state,
            estimatedBitDurationMs = (estimatedHalfBitNs / 500_000.0).toFloat(),
            detectedBitDurationMs = detectedMs,
            detectedBps = detectedBps,
            signalActive = isSignalActive,
            frameProgress = computeFrameProgress(),
            lastFailureReason = lastFailureReason,
            lastRawBitCount = lastRawBitCount,
            events = events
        )
    }

    private fun finalizeFailedSearchBurst() {
        if (burstPulseCount >= 4) {
            lastFailureReason = if (preamblePreviewSeen || burstPulseCount >= SYNC_PULSE_COUNT) {
                FailureReason.SFD_FAIL
            } else {
                FailureReason.NO_PREAMBLE
            }
            lastRawBitCount = burstPulseCount
        }
        rawPulseCount = 0
        burstPulseCount = 0
        preamblePreviewSeen = false
    }

    private fun handleEdge(edgeTimestampNs: Long, newState: Boolean, events: MutableList<Event>) {
        if (lastEdgeNs == 0L) {
            lastEdgeNs = edgeTimestampNs
            lastEdgeState = newState
            return
        }

        val dtLong = edgeTimestampNs - lastEdgeNs
        val dt = dtLong.toDouble()
        val pulseState = lastEdgeState

        if (state == State.SEARCHING_SYNC) {
            if (dtLong < SEARCH_MIN_PULSE_NS) {
                lastEdgeState = newState
                return
            }
            if (dtLong > SEARCH_MAX_PULSE_NS) {
                finalizeFailedSearchBurst()
                lastEdgeNs = edgeTimestampNs
                lastEdgeState = newState
                return
            }

            appendRawPulse(pulseState, dtLong)
            burstPulseCount++
            lastRawBitCount = burstPulseCount
            updatePreamblePreviewEstimate()
            tryMatchSyncFromRawPulses(edgeTimestampNs, events)

            lastEdgeNs = edgeTimestampNs
            lastEdgeState = newState
            return
        }

        // Active frame reception: also keep raw pulse history for instant resync on abort
        if (dtLong in SEARCH_MIN_PULSE_NS..SEARCH_MAX_PULSE_NS) {
            appendRawPulse(pulseState, dtLong)
        } else if (dtLong > SEARCH_MAX_PULSE_NS) {
            rawPulseCount = 0
        }

        // Compensate asymmetric flashlight turn-on vs. turn-off bias measured during preamble+SFD
        val compensatedDt = (if (pulseState) dt - asymmetryBiasNs else dt + asymmetryBiasNs)
            .coerceAtLeast(0.20 * estimatedHalfBitNs)

        if (compensatedDt < GLITCH_THRESHOLD_FACTOR * estimatedHalfBitNs) {
            // Too brief to be a real chip; update state without corrupting PLL
            lastEdgeState = newState
            return
        }

        when {
            compensatedDt < SHORT_LONG_BOUNDARY_FACTOR * estimatedHalfBitNs -> {
                if (compensatedDt >= 0.55 * estimatedHalfBitNs) {
                    updatePll(compensatedDt)
                }
                pushHalfBit(pulseState, edgeTimestampNs, events)
            }

            compensatedDt < LONG_IDLE_BOUNDARY_FACTOR * estimatedHalfBitNs -> {
                updatePll(compensatedDt / 2.0)
                pushHalfBit(pulseState, edgeTimestampNs, events)
                pushHalfBit(pulseState, edgeTimestampNs, events)
            }

            else -> {
                // Idle gap detected: flush final 1-2 trailing half-bits if packet is almost done
                val remaining = remainingHalfBitsInFrame()
                if (remaining in 1..2) {
                    repeat(remaining) {
                        pushHalfBit(pulseState, edgeTimestampNs, events)
                    }
                }
                if (state != State.SEARCHING_SYNC) {
                    recordFrameAbortFailure(isTimeout = true)
                    events.add(Event.FrameTimeout(edgeTimestampNs))
                    abortToSync()
                }
            }
        }

        lastEdgeNs = edgeTimestampNs
        lastEdgeState = newState
    }

    private fun recordFrameAbortFailure(isTimeout: Boolean) {
        lastFailureReason = when (state) {
            State.RECEIVING_LENGTH -> FailureReason.LENGTH_ERR
            State.RECEIVING_PAYLOAD -> if (isTimeout) FailureReason.LENGTH_ERR else FailureReason.CRC_FAIL
            State.RECEIVING_CRC -> FailureReason.CRC_FAIL
            State.SEARCHING_SYNC -> lastFailureReason
        }
        lastRawBitCount = currentFrameBitCount
    }

    private fun appendRawPulse(pulseState: Boolean, durationNs: Long) {
        if (rawPulseCount < RAW_PULSE_CAPACITY) {
            rawPulseStates[rawPulseCount] = pulseState
            rawPulseDurationsNs[rawPulseCount] = durationNs
            rawPulseCount++
        } else {
            System.arraycopy(rawPulseStates, 1, rawPulseStates, 0, RAW_PULSE_CAPACITY - 1)
            System.arraycopy(rawPulseDurationsNs, 1, rawPulseDurationsNs, 0, RAW_PULSE_CAPACITY - 1)
            rawPulseStates[RAW_PULSE_CAPACITY - 1] = pulseState
            rawPulseDurationsNs[RAW_PULSE_CAPACITY - 1] = durationNs
        }
    }

    /**
     * Measures rising-to-rising / falling-to-falling pair intervals (`pulse[i] + pulse[i+1]`)
     * during the 0xAA preamble so asymmetric flashlight turn-on vs. turn-off latency cancels out.
     */
    private fun updatePreamblePreviewEstimate() {
        if (rawPulseCount < 4) return
        val start = rawPulseCount - 4
        for (i in start + 1 until rawPulseCount) {
            if (rawPulseStates[i] == rawPulseStates[i - 1]) return
        }

        // Each adjacent (LOW + HIGH) or (HIGH + LOW) pair spans 4T = 2 bit durations during 0xAA
        val pair1Ns = (rawPulseDurationsNs[start] + rawPulseDurationsNs[start + 1]).toDouble()
        val pair2Ns = (rawPulseDurationsNs[start + 2] + rawPulseDurationsNs[start + 3]).toDouble()
        val avgPairNs = (pair1Ns + pair2Ns) * 0.5
        val bitDurationMs = (avgPairNs * 0.5) / 1_000_000.0
        if (bitDurationMs !in AUTO_BAUD_MIN_BIT_MS..AUTO_BAUD_MAX_BIT_MS) return

        // Verify the two full-cycle intervals agree within +/-35%
        val ratio1 = pair1Ns / avgPairNs
        val ratio2 = pair2Ns / avgPairNs
        if (ratio1 !in 0.65..1.35 || ratio2 !in 0.65..1.35) return

        estimatedHalfBitNs = avgPairNs / 4.0
        preamblePreviewSeen = true
    }

    /**
     * Matches the 18-pulse scale-invariant signature of trailing Preamble (`1010`) + SFD (`01111110`)
     * directly from raw edge-to-edge pulse durations. Uses rising-to-rising / falling-to-falling
     * cycle sums to cancel asymmetric flashlight turn-on vs. turn-off latency and estimates the
     * per-pulse asymmetry bias for downstream Manchester decoding.
     */
    private fun tryMatchSyncFromRawPulses(edgeTimestampNs: Long, events: MutableList<Event>): Boolean {
        if (rawPulseCount < SYNC_PULSE_COUNT) return false
        val base = rawPulseCount - SYNC_PULSE_COUNT

        // Verify alternating polarities: index 0 = LOW (false), ..., index 17 = HIGH (true)
        for (i in 0 until SYNC_PULSE_COUNT) {
            val expectedState = (i % 2 == 1)
            if (rawPulseStates[base + i] != expectedState) return false
        }

        // If a preceding pulse exists (the first half of chip 0), it must be HIGH
        if (base > 0 && !rawPulseStates[base - 1]) return false

        // Indices 0..15 contain exactly 8 LOW pulses (10T nominal) and 8 HIGH pulses (10T nominal).
        // Summing all 8 full cycles (20T) cancels out asymmetric turn-on/turn-off latency completely.
        var sumLow0to15 = 0.0
        var sumHigh0to15 = 0.0
        for (i in 0 until 16) {
            val d = rawPulseDurationsNs[base + i].toDouble()
            if (i % 2 == 0) {
                sumLow0to15 += d
            } else {
                sumHigh0to15 += d
            }
        }
        val sum0to15 = sumLow0to15 + sumHigh0to15
        val candidateT = sum0to15 / 20.0
        val candidateBitMs = (candidateT * 2.0) / 1_000_000.0
        if (candidateBitMs !in AUTO_BAUD_MIN_BIT_MS..AUTO_BAUD_MAX_BIT_MS) return false

        // Estimate per-pulse asymmetry bias conservatively by cross-checking 2T pulses vs. 1T pulses.
        // Real flashlight turn-on/turn-off lag shifts both 1T and 2T pulses in the same direction,
        // whereas frame-rate beat aliasing (e.g. 30 FPS at 100 ms/bit) only skews 1T pulses while 2T stays symmetric.
        val avgLow2T = (rawPulseDurationsNs[base + 0] + rawPulseDurationsNs[base + 2] + rawPulseDurationsNs[base + 16]) / 3.0
        val avgHigh2T = (rawPulseDurationsNs[base + 1] + rawPulseDurationsNs[base + 5]) / 2.0
        val biasFrom2T = (avgHigh2T - avgLow2T) * 0.5

        var sumLow1T = 0.0
        var sumHigh1T = 0.0
        for (i in 0 until 16) {
            if (!SYNC_LONG_INDICES[i]) {
                val d = rawPulseDurationsNs[base + i].toDouble()
                if (i % 2 == 0) sumLow1T += d else sumHigh1T += d
            }
        }
        val biasFrom1T = ((sumHigh1T / 6.0) - (sumLow1T / 6.0)) * 0.5

        val estimatedBiasNs = if ((biasFrom2T > 0.0 && biasFrom1T > 0.0) || (biasFrom2T < 0.0 && biasFrom1T < 0.0)) {
            val conservativeMag = minOf(kotlin.math.abs(biasFrom2T), kotlin.math.abs(biasFrom1T))
            val signed = if (biasFrom2T >= 0.0) conservativeMag else -conservativeMag
            signed.coerceIn(-0.45 * candidateT, 0.45 * candidateT)
        } else {
            0.0
        }

        // Validate every bias-compensated pulse ratio in indices 0..16 (+/-35-40% tolerance)
        for (i in 0 until 17) {
            val rawNs = rawPulseDurationsNs[base + i].toDouble()
            val isHigh = (i % 2 == 1)
            val adjNs = if (isHigh) rawNs - estimatedBiasNs else rawNs + estimatedBiasNs
            val ratio = adjNs / candidateT
            if (SYNC_LONG_INDICES[i]) {
                if (ratio < 1.30 || ratio > 2.85) return false
            } else {
                if (ratio < 0.40 || ratio > 1.55) return false
            }
        }

        // Index 17 is HIGH: 1T if LENGTH MSB == 0 (0..127 bytes), or 2T if LENGTH MSB == 1 (128..255 bytes).
        // Note: pulse 16 (LOW) + pulse 17 (HIGH) is also a full cycle whose asymmetry cancels out.
        val pulse16Ns = rawPulseDurationsNs[base + 16].toDouble()
        val pulse17Ns = rawPulseDurationsNs[base + 17].toDouble()
        val adjPulse17Ns = pulse17Ns - estimatedBiasNs
        val lastRatio = adjPulse17Ns / candidateT
        val trailingHighChipForLength: Boolean
        val refinedHalfBitNs: Double

        when {
            lastRatio in 0.40..1.50 -> {
                trailingHighChipForLength = false
                refinedHalfBitNs = (sum0to15 + pulse16Ns + pulse17Ns) / 23.0
            }
            lastRatio in 1.50..2.85 -> {
                trailingHighChipForLength = true
                refinedHalfBitNs = (sum0to15 + pulse16Ns + pulse17Ns) / 24.0
            }
            else -> return false
        }

        val finalBitMs = (refinedHalfBitNs * 2.0 / 1_000_000.0).toFloat()
        if (finalBitMs < AUTO_BAUD_MIN_BIT_MS || finalBitMs > AUTO_BAUD_MAX_BIT_MS) return false

        // Lock auto-baud bit timing & asymmetry compensation and enter frame reception
        lockedHalfBitNs = refinedHalfBitNs
        estimatedHalfBitNs = refinedHalfBitNs
        asymmetryBiasNs = estimatedBiasNs
        detectedBitDurationMs = finalBitMs
        rawPulseCount = 0
        burstPulseCount = 0
        preamblePreviewSeen = false
        currentFrameBitCount = 0
        resetFrameState()
        state = State.RECEIVING_LENGTH
        events.add(Event.SyncLocked(timestampNs = edgeTimestampNs, detectedBitDurationMs = finalBitMs))

        if (trailingHighChipForLength) {
            pushHalfBit(true, edgeTimestampNs, events)
        }
        return true
    }

    private fun handleNonEdgeTimeoutCheck(nowNs: Long, events: MutableList<Event>) {
        val elapsed = (nowNs - lastEdgeNs).toDouble()
        val remaining = remainingHalfBitsInFrame()

        if (remaining == 1 && elapsed >= 1.15 * estimatedHalfBitNs) {
            pushHalfBit(lastEdgeState, nowNs, events)
            return
        }
        if (remaining == 2 && elapsed >= 2.15 * estimatedHalfBitNs) {
            pushHalfBit(lastEdgeState, nowNs, events)
            pushHalfBit(lastEdgeState, nowNs, events)
            return
        }
        if (elapsed >= 3.4 * estimatedHalfBitNs) {
            recordFrameAbortFailure(isTimeout = true)
            events.add(Event.FrameTimeout(nowNs))
            abortToSync()
        }
    }

    private fun updatePll(measuredHalfBitNs: Double) {
        val clamped = measuredHalfBitNs.coerceIn(
            lockedHalfBitNs * PLL_MIN_FACTOR,
            lockedHalfBitNs * PLL_MAX_FACTOR
        )
        estimatedHalfBitNs = (1.0 - PLL_ALPHA) * estimatedHalfBitNs + PLL_ALPHA * clamped
    }

    private fun pushHalfBit(halfBit: Boolean, timestampNs: Long, events: MutableList<Event>) {
        if (state == State.SEARCHING_SYNC) return

        val first = pendingFirstHalf
        if (first == null) {
            pendingFirstHalf = halfBit
            return
        }

        pendingFirstHalf = null
        val decodedBit = ManchesterCodec.decodeHalfBitPair(first, halfBit)
        if (decodedBit == null) {
            recordFrameAbortFailure(isTimeout = false)
            events.add(Event.ManchesterViolation(timestampNs))
            abortToSync()
            // Re-check raw pulse window in case a new preamble+SFD just finished
            tryMatchSyncFromRawPulses(timestampNs, events)
            return
        }

        pushLogicalBit(decodedBit, timestampNs, events)
    }

    private fun pushLogicalBit(bit: Boolean, timestampNs: Long, events: MutableList<Event>) {
        currentByteAccumulator = (currentByteAccumulator shl 1) or if (bit) 1 else 0
        currentByteBitCount++
        currentFrameBitCount++
        lastRawBitCount = currentFrameBitCount

        if (currentByteBitCount < 8) return

        val completedByte = (currentByteAccumulator and 0xFF).toByte()
        currentByteAccumulator = 0
        currentByteBitCount = 0

        when (state) {
            State.RECEIVING_LENGTH -> {
                expectedPayloadLength = completedByte.toInt() and 0xFF
                payloadBuffer = ByteArray(expectedPayloadLength)
                payloadIndex = 0
                state = if (expectedPayloadLength == 0) {
                    State.RECEIVING_CRC
                } else {
                    State.RECEIVING_PAYLOAD
                }
            }

            State.RECEIVING_PAYLOAD -> {
                payloadBuffer[payloadIndex++] = completedByte
                if (payloadIndex >= expectedPayloadLength) {
                    state = State.RECEIVING_CRC
                }
            }

            State.RECEIVING_CRC -> {
                val crcInput = ByteArray(1 + expectedPayloadLength)
                crcInput[0] = expectedPayloadLength.toByte()
                payloadBuffer.copyInto(crcInput, destinationOffset = 1)
                val computedCrc = Crc8.compute(crcInput)

                if (computedCrc == completedByte) {
                    val message = String(payloadBuffer, Charsets.UTF_8)
                    val bitMs = detectedBitDurationMs ?: (estimatedHalfBitNs / 500_000.0).toFloat()
                    lastFailureReason = FailureReason.NONE
                    events.add(
                        Event.PacketReceived(
                            message = message,
                            payloadBytes = payloadBuffer.copyOf(),
                            crc8 = completedByte,
                            contrast = lastContrast,
                            timestampNs = timestampNs,
                            detectedBitDurationMs = bitMs
                        )
                    )
                } else {
                    lastFailureReason = FailureReason.CRC_FAIL
                    events.add(
                        Event.CrcError(
                            expectedCrc = computedCrc,
                            actualCrc = completedByte,
                            payloadLength = expectedPayloadLength,
                            timestampNs = timestampNs
                        )
                    )
                }
                state = State.SEARCHING_SYNC
                rawPulseCount = 0
                burstPulseCount = 0
                preamblePreviewSeen = false
                resetFrameState()
            }

            State.SEARCHING_SYNC -> Unit
        }
    }

    private fun abortToSync() {
        state = State.SEARCHING_SYNC
        resetFrameState()
        estimatedHalfBitNs = lockedHalfBitNs
        asymmetryBiasNs = 0.0
    }

    private fun remainingHalfBitsInFrame(): Int {
        val remainingLogicalBits = when (state) {
            State.SEARCHING_SYNC -> return Int.MAX_VALUE
            State.RECEIVING_LENGTH -> (8 - currentByteBitCount) + 8 // minimum if len=0, conservative
            State.RECEIVING_PAYLOAD -> (expectedPayloadLength - payloadIndex) * 8 - currentByteBitCount + 8
            State.RECEIVING_CRC -> 8 - currentByteBitCount
        }
        val halfBitsNeeded = remainingLogicalBits * 2 - if (pendingFirstHalf != null) 1 else 0
        return halfBitsNeeded.coerceAtLeast(0)
    }

    private fun computeFrameProgress(): Float {
        return when (state) {
            State.SEARCHING_SYNC -> 0f
            State.RECEIVING_LENGTH -> (currentByteBitCount / 8f) * 0.1f
            State.RECEIVING_PAYLOAD -> {
                val totalBytes = (expectedPayloadLength + 2).coerceAtLeast(2)
                val receivedBits = (1 + payloadIndex) * 8 + currentByteBitCount
                (receivedBits.toFloat() / (totalBytes * 8f)).coerceIn(0f, 1f)
            }
            State.RECEIVING_CRC -> {
                val totalBytes = expectedPayloadLength + 2
                val receivedBits = (1 + expectedPayloadLength) * 8 + currentByteBitCount
                (receivedBits.toFloat() / (totalBytes * 8f)).coerceIn(0f, 1f)
            }
        }
    }
}

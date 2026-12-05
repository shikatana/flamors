package com.flamors.protocol

/**
 * Real-time streaming optical signal decoder with automatic bit-rate detection (auto-baud):
 *   ROI Luma samples -> AdaptiveThreshold -> Preamble/SFD Auto-Baud Pulse Matcher ->
 *   Edge-based PLL Clock Recovery -> Manchester Decoder -> Frame Assembler -> CRC-8 Verification.
 *
 * Automatically locks onto any transmitter bit duration in [MIN_BIT_DURATION_MS, MAX_BIT_DURATION_MS]
 * (50 ms - 250 ms, i.e. 4 bps - 20 bps) from the incoming Preamble (0xAA) + SFD (0x7E) pulse ratios.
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
        private const val PLL_MIN_FACTOR = 0.70
        private const val PLL_MAX_FACTOR = 1.30

        private const val GLITCH_THRESHOLD_FACTOR = 0.35
        private const val SHORT_LONG_BOUNDARY_FACTOR = 1.45
        private const val LONG_IDLE_BOUNDARY_FACTOR = 2.65

        // Auto-baud search bounds covering 50..250 ms/bit (25..125 ms half-bit) plus +/-22% tolerance
        private const val AUTO_BAUD_MIN_BIT_MS = 39.0
        private const val AUTO_BAUD_MAX_BIT_MS = 305.0
        private const val SEARCH_MIN_PULSE_NS = 8_000_000L       // 8 ms glitch floor during sync search
        private const val SEARCH_MAX_PULSE_NS = 400_000_000L     // 400 ms idle reset during sync search
        private const val SIGNAL_ACTIVE_TIMEOUT_NS = 650_000_000L

        // Pulse-ratio sync matcher for trailing Preamble (1010) + SFD (01111110):
        // 18 alternating pulses starting with LOW (L L, H H, L L, H, L, H H, 10x 1T, L L, H[H]).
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
        val events: List<Event>
    )

    private var nominalHalfBitNs: Double =
        bitDurationMs.coerceIn(MIN_BIT_DURATION_MS, MAX_BIT_DURATION_MS) * 500_000.0
    private var lockedHalfBitNs: Double = nominalHalfBitNs
    private var estimatedHalfBitNs: Double = nominalHalfBitNs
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

    fun reset() {
        adaptiveThreshold.reset()
        lockedHalfBitNs = nominalHalfBitNs
        estimatedHalfBitNs = nominalHalfBitNs
        detectedBitDurationMs = null
        state = State.SEARCHING_SYNC
        lastEdgeNs = 0L
        lastEdgeState = false
        lastContrast = 0f
        rawPulseCount = 0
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
            events = events
        )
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
                rawPulseCount = 0
                lastEdgeNs = edgeTimestampNs
                lastEdgeState = newState
                return
            }

            appendRawPulse(pulseState, dtLong)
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

        if (dt < GLITCH_THRESHOLD_FACTOR * estimatedHalfBitNs) {
            // Too brief to be a real chip; update state without corrupting PLL
            lastEdgeState = newState
            return
        }

        when {
            dt < SHORT_LONG_BOUNDARY_FACTOR * estimatedHalfBitNs -> {
                if (dt >= 0.55 * estimatedHalfBitNs) {
                    updatePll(dt)
                }
                pushHalfBit(pulseState, edgeTimestampNs, events)
            }

            dt < LONG_IDLE_BOUNDARY_FACTOR * estimatedHalfBitNs -> {
                updatePll(dt / 2.0)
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
                    events.add(Event.FrameTimeout(edgeTimestampNs))
                    abortToSync()
                }
            }
        }

        lastEdgeNs = edgeTimestampNs
        lastEdgeState = newState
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
     * Provides an early bit-duration preview while the 0xAA preamble's consecutive 2T pulses
     * are arriving, before SFD finishes locking.
     */
    private fun updatePreamblePreviewEstimate() {
        if (rawPulseCount < 4) return
        val start = rawPulseCount - 4
        var sum = 0.0
        for (i in start until rawPulseCount) {
            if (i > start && rawPulseStates[i] == rawPulseStates[i - 1]) return
            sum += rawPulseDurationsNs[i].toDouble()
        }
        val avgPulseNs = sum / 4.0
        val avgPulseMs = avgPulseNs / 1_000_000.0
        if (avgPulseMs !in AUTO_BAUD_MIN_BIT_MS..AUTO_BAUD_MAX_BIT_MS) return

        // Verify all 4 pulses are consistent (within +/-25% of their mean)
        for (i in start until rawPulseCount) {
            val ratio = rawPulseDurationsNs[i].toDouble() / avgPulseNs
            if (ratio < 0.75 || ratio > 1.25) return
        }
        // During 0xAA preamble, each pulse is 2T (1 full bit) -> half-bit is avgPulseNs / 2
        estimatedHalfBitNs = avgPulseNs / 2.0
    }

    /**
     * Matches the 18-pulse scale-invariant signature of trailing Preamble (`1010`) + SFD (`01111110`)
     * directly from raw edge-to-edge pulse durations, automatically detecting `bitDurationMs` across
     * the full 50 ms - 250 ms range.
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

        // Pulses 0..16 always span exactly 22 half-bits regardless of LENGTH MSB
        var sumFirst17 = 0.0
        for (i in 0 until 17) {
            sumFirst17 += rawPulseDurationsNs[base + i].toDouble()
        }
        val candidateT = sumFirst17 / 22.0
        val candidateBitMs = (candidateT * 2.0) / 1_000_000.0
        if (candidateBitMs !in AUTO_BAUD_MIN_BIT_MS..AUTO_BAUD_MAX_BIT_MS) return false

        // Validate every pulse ratio in indices 0..16 against expected 1T / 2T pattern
        for (i in 0 until 17) {
            val ratio = rawPulseDurationsNs[base + i].toDouble() / candidateT
            if (SYNC_LONG_INDICES[i]) {
                if (ratio < 1.38 || ratio > 2.75) return false
            } else {
                if (ratio < 0.40 || ratio > 1.50) return false
            }
        }

        // Index 17 is HIGH: 1T if LENGTH MSB == 0 (0..127 bytes), or 2T if LENGTH MSB == 1 (128..255 bytes)
        val lastPulseNs = rawPulseDurationsNs[base + 17].toDouble()
        val lastRatio = lastPulseNs / candidateT
        val trailingHighChipForLength: Boolean
        val refinedHalfBitNs: Double

        when {
            lastRatio in 0.40..1.48 -> {
                trailingHighChipForLength = false
                refinedHalfBitNs = (sumFirst17 + lastPulseNs) / 23.0
            }
            lastRatio in 1.48..2.75 -> {
                trailingHighChipForLength = true
                refinedHalfBitNs = (sumFirst17 + lastPulseNs) / 24.0
            }
            else -> return false
        }

        val finalBitMs = (refinedHalfBitNs * 2.0 / 1_000_000.0).toFloat()
        if (finalBitMs < AUTO_BAUD_MIN_BIT_MS || finalBitMs > AUTO_BAUD_MAX_BIT_MS) return false

        // Lock auto-baud bit timing and enter frame reception
        lockedHalfBitNs = refinedHalfBitNs
        estimatedHalfBitNs = refinedHalfBitNs
        detectedBitDurationMs = finalBitMs
        rawPulseCount = 0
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
        if (elapsed >= 3.2 * estimatedHalfBitNs) {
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
                resetFrameState()
            }

            State.SEARCHING_SYNC -> Unit
        }
    }

    private fun abortToSync() {
        state = State.SEARCHING_SYNC
        resetFrameState()
        estimatedHalfBitNs = lockedHalfBitNs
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

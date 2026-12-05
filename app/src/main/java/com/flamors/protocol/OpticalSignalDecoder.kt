package com.flamors.protocol

/**
 * Real-time streaming optical signal decoder:
 *   ROI Luma samples -> AdaptiveThreshold -> Edge-based PLL Clock Recovery ->
 *   Manchester Half-Bit Synchronizer (Preamble tail + SFD) -> Frame Assembler -> CRC-8 Verification.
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
    }

    enum class State {
        SEARCHING_SYNC,
        RECEIVING_LENGTH,
        RECEIVING_PAYLOAD,
        RECEIVING_CRC
    }

    sealed class Event {
        data class SyncLocked(val timestampNs: Long) : Event()
        data class PacketReceived(
            val message: String,
            val payloadBytes: ByteArray,
            val crc8: Byte,
            val contrast: Float,
            val timestampNs: Long
        ) : Event() {
            override fun equals(other: Any?): Boolean {
                if (this === other) return true
                if (other !is PacketReceived) return false
                return message == other.message &&
                    payloadBytes.contentEquals(other.payloadBytes) &&
                    crc8 == other.crc8 &&
                    contrast == other.contrast &&
                    timestampNs == other.timestampNs
            }

            override fun hashCode(): Int {
                var result = message.hashCode()
                result = 31 * result + payloadBytes.contentHashCode()
                result = 31 * result + crc8.hashCode()
                result = 31 * result + contrast.hashCode()
                result = 31 * result + timestampNs.hashCode()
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
        val frameProgress: Float,
        val events: List<Event>
    )

    private var nominalHalfBitNs: Double = (bitDurationMs.coerceIn(MIN_BIT_DURATION_MS, MAX_BIT_DURATION_MS) * 500_000.0)
    private var estimatedHalfBitNs: Double = nominalHalfBitNs

    var state: State = State.SEARCHING_SYNC
        private set

    private var lastEdgeNs: Long = 0L
    private var lastEdgeState: Boolean = false
    private var lastContrast: Float = 0f

    // Sliding window of recent half-bits for sync detection
    private val syncLen = PacketFramer.SYNC_HALF_BITS.size
    private val syncRing = BooleanArray(syncLen)
    private var syncCount = 0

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

    fun getBitDurationMs(): Int = (nominalHalfBitNs / 500_000.0).toInt()

    fun reset() {
        adaptiveThreshold.reset()
        estimatedHalfBitNs = nominalHalfBitNs
        state = State.SEARCHING_SYNC
        lastEdgeNs = 0L
        lastEdgeState = false
        lastContrast = 0f
        syncCount = 0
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

        return ProcessResult(
            sample = sample,
            state = state,
            estimatedBitDurationMs = (estimatedHalfBitNs / 500_000.0).toFloat(),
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

        val dt = (edgeTimestampNs - lastEdgeNs).toDouble()
        val pulseState = lastEdgeState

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
                if (state != State.SEARCHING_SYNC) {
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
                } else {
                    // Fresh signal after long silence: clear stale sync window and recenter PLL
                    syncCount = 0
                    estimatedHalfBitNs = nominalHalfBitNs
                }
            }
        }

        lastEdgeNs = edgeTimestampNs
        lastEdgeState = newState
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
            nominalHalfBitNs * PLL_MIN_FACTOR,
            nominalHalfBitNs * PLL_MAX_FACTOR
        )
        estimatedHalfBitNs = (1.0 - PLL_ALPHA) * estimatedHalfBitNs + PLL_ALPHA * clamped
    }

    private fun pushHalfBit(halfBit: Boolean, timestampNs: Long, events: MutableList<Event>) {
        // Always feed the sliding sync window so we can immediately resync if needed
        appendToSyncRing(halfBit)

        if (state == State.SEARCHING_SYNC) {
            if (isSyncMatched()) {
                resetFrameState()
                state = State.RECEIVING_LENGTH
                events.add(Event.SyncLocked(timestampNs))
            }
            return
        }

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
            // Re-check sync in case a new preamble+SFD just finished
            if (isSyncMatched()) {
                resetFrameState()
                state = State.RECEIVING_LENGTH
                events.add(Event.SyncLocked(timestampNs))
            }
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
                    events.add(
                        Event.PacketReceived(
                            message = message,
                            payloadBytes = payloadBuffer.copyOf(),
                            crc8 = completedByte,
                            contrast = lastContrast,
                            timestampNs = timestampNs
                        )
                    )
                } else {
                    events.add(
                        Event.CrcError(
                            expectedCrc = computedCrc,
                            actualCrc = completedCrcByte(completedByte),
                            payloadLength = expectedPayloadLength,
                            timestampNs = timestampNs
                        )
                    )
                }
                state = State.SEARCHING_SYNC
                syncCount = 0
                resetFrameState()
            }

            State.SEARCHING_SYNC -> Unit
        }
    }

    private fun completedCrcByte(b: Byte): Byte = b

    private fun abortToSync() {
        state = State.SEARCHING_SYNC
        resetFrameState()
        estimatedHalfBitNs = nominalHalfBitNs
    }

    private fun appendToSyncRing(bit: Boolean) {
        if (syncCount < syncLen) {
            syncRing[syncCount++] = bit
        } else {
            System.arraycopy(syncRing, 1, syncRing, 0, syncLen - 1)
            syncRing[syncLen - 1] = bit
        }
    }

    private fun isSyncMatched(): Boolean {
        if (syncCount < syncLen) return false
        val expected = PacketFramer.SYNC_HALF_BITS
        for (i in 0 until syncLen) {
            if (syncRing[i] != expected[i]) return false
        }
        return true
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

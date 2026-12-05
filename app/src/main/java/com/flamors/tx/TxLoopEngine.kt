package com.flamors.tx

import com.flamors.protocol.OpticalSignalDecoder
import com.flamors.protocol.PacketFramer
import kotlin.math.abs

/**
 * Pure-Kotlin, hardware-independent TX loop and timing engine.
 *
 * Drives single-shot or continuous repeating Manchester transmissions with drift-free
 * nanosecond deadlines and an inter-frame dark pause so RX can cleanly re-sync between cycles.
 */
class TxLoopEngine(
    private val torchBackend: TorchBackend,
    private val clock: TxClock
) {
    interface TorchBackend {
        fun setTorch(enabled: Boolean)
        fun setTorchSafe(enabled: Boolean) {
            try {
                setTorch(enabled)
            } catch (_: Exception) {
                // Ignore cleanup exceptions when hardware is unavailable or being released
            }
        }
    }

    interface TxClock {
        fun nanoTime(): Long
        fun waitUntilNanoTime(targetNs: Long, isCancelled: () -> Boolean)
    }

    data class RunResult(
        val completedSuccessfully: Boolean,
        val completedCycles: Int,
        val maxJitterUs: Long,
        val errorMessage: String? = null
    )

    companion object {
        const val PRE_SYNC_DARK_MS = 60L
        const val DEFAULT_INTER_FRAME_PAUSE_MS = 500L
    }

    fun execute(
        packet: PacketFramer.FramedPacket,
        bitDurationMs: Int,
        repeatLoop: Boolean,
        interFramePauseMs: Long = DEFAULT_INTER_FRAME_PAUSE_MS,
        isCancelled: () -> Boolean,
        onStateChanged: (FlashlightTransmitter.TxState) -> Unit,
        onCycleCompleted: ((Int) -> Unit)? = null
    ): RunResult {
        val clampedBitMs = bitDurationMs.coerceIn(
            OpticalSignalDecoder.MIN_BIT_DURATION_MS,
            OpticalSignalDecoder.MAX_BIT_DURATION_MS
        )
        val halfBits = packet.manchesterHalfBits
        val halfBitDurationNs = clampedBitMs.toLong() * 500_000L
        val payloadEndHalfBit = (3 + packet.payloadBytes.size) * 16
        val pauseNs = interFramePauseMs.coerceAtLeast(0L) * 1_000_000L

        var currentTorch = false
        var maxJitterNs = 0L
        var completedCycles = 0
        var activeCycle = 0
        var errorMessage: String? = null

        try {
            onStateChanged(
                FlashlightTransmitter.TxState(
                    isTransmitting = true,
                    torchOn = false,
                    progress = 0f,
                    currentHalfBit = 0,
                    totalHalfBits = halfBits.size,
                    currentPhase = "SYNCING",
                    bitDurationMs = clampedBitMs,
                    maxJitterUs = 0L,
                    hasFlashHardware = true,
                    isLooping = repeatLoop,
                    currentCycle = 1,
                    completedCycles = 0,
                    lastError = null
                )
            )

            // Ensure clean dark baseline before starting transmission
            torchBackend.setTorchSafe(false)
            currentTorch = false
            clock.waitUntilNanoTime(clock.nanoTime() + PRE_SYNC_DARK_MS * 1_000_000L, isCancelled)

            while (!isCancelled()) {
                activeCycle++
                // Absolute nanosecond schedule per cycle prevents cumulative drift across IPC calls
                val startNs = clock.nanoTime()

                for (i in halfBits.indices) {
                    if (isCancelled()) break

                    val targetNs = startNs + i.toLong() * halfBitDurationNs
                    clock.waitUntilNanoTime(targetNs, isCancelled)
                    if (isCancelled()) break

                    val actualNs = clock.nanoTime()
                    val jitterNs = abs(actualNs - targetNs)
                    if (i > 0 && jitterNs > maxJitterNs) {
                        maxJitterNs = jitterNs
                    }

                    val desiredTorch = halfBits[i]
                    if (desiredTorch != currentTorch) {
                        torchBackend.setTorch(desiredTorch)
                        currentTorch = desiredTorch
                    }

                    val phase = when {
                        i < 16 -> "PREAMBLE"
                        i < 32 -> "SFD"
                        i < 48 -> "LENGTH"
                        i < payloadEndHalfBit -> "PAYLOAD"
                        else -> "CRC-8"
                    }

                    onStateChanged(
                        FlashlightTransmitter.TxState(
                            isTransmitting = true,
                            torchOn = currentTorch,
                            progress = (i + 1).toFloat() / halfBits.size.toFloat(),
                            currentHalfBit = i + 1,
                            totalHalfBits = halfBits.size,
                            currentPhase = phase,
                            bitDurationMs = clampedBitMs,
                            maxJitterUs = maxJitterNs / 1_000L,
                            hasFlashHardware = true,
                            isLooping = repeatLoop,
                            currentCycle = activeCycle,
                            completedCycles = completedCycles,
                            lastError = null
                        )
                    )
                }

                // Hold the final half-bit for its full duration before turning torch OFF
                if (!isCancelled()) {
                    val endNs = startNs + halfBits.size.toLong() * halfBitDurationNs
                    clock.waitUntilNanoTime(endNs, isCancelled)
                }

                // Guarantee torch OFF at end of cycle
                if (currentTorch) {
                    torchBackend.setTorch(false)
                    currentTorch = false
                }

                if (isCancelled()) break

                completedCycles++
                onCycleCompleted?.invoke(completedCycles)

                if (!repeatLoop || isCancelled()) break

                // Inter-frame dark pause so RX cleanly resets sync state before next cycle
                onStateChanged(
                    FlashlightTransmitter.TxState(
                        isTransmitting = true,
                        torchOn = false,
                        progress = 1f,
                        currentHalfBit = halfBits.size,
                        totalHalfBits = halfBits.size,
                        currentPhase = "PAUSE",
                        bitDurationMs = clampedBitMs,
                        maxJitterUs = maxJitterNs / 1_000L,
                        hasFlashHardware = true,
                        isLooping = true,
                        currentCycle = activeCycle,
                        completedCycles = completedCycles,
                        lastError = null
                    )
                )

                if (pauseNs > 0L) {
                    val pauseEndNs = clock.nanoTime() + pauseNs
                    clock.waitUntilNanoTime(pauseEndNs, isCancelled)
                }
            }
        } catch (e: Exception) {
            errorMessage = e.message ?: "Transmission failed"
        } finally {
            torchBackend.setTorchSafe(false)
            val finalPhase = when {
                errorMessage != null -> "ERROR"
                repeatLoop && completedCycles > 0 -> "STOPPED"
                !repeatLoop && completedCycles > 0 -> "TRANSMITTED"
                else -> "ABORTED"
            }
            onStateChanged(
                FlashlightTransmitter.TxState(
                    isTransmitting = false,
                    torchOn = false,
                    progress = if (completedCycles > 0 && errorMessage == null) 1f else 0f,
                    currentHalfBit = if (completedCycles > 0) halfBits.size else 0,
                    totalHalfBits = halfBits.size,
                    currentPhase = finalPhase,
                    bitDurationMs = clampedBitMs,
                    maxJitterUs = maxJitterNs / 1_000L,
                    hasFlashHardware = true,
                    isLooping = false,
                    currentCycle = activeCycle,
                    completedCycles = completedCycles,
                    lastError = errorMessage
                )
            )
        }

        val succeeded = errorMessage == null && completedCycles > 0
        return RunResult(
            completedSuccessfully = succeeded,
            completedCycles = completedCycles,
            maxJitterUs = maxJitterNs / 1_000L,
            errorMessage = errorMessage
        )
    }
}

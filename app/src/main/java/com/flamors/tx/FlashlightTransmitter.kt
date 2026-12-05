package com.flamors.tx

import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Process
import com.flamors.protocol.OpticalSignalDecoder
import com.flamors.protocol.PacketFramer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

/**
 * High-precision optical transmitter using [CameraManager.setTorchMode] and a
 * drift-free [System.nanoTime] deadline scheduler.
 */
class FlashlightTransmitter(context: Context) {

    data class TxState(
        val isTransmitting: Boolean = false,
        val torchOn: Boolean = false,
        val progress: Float = 0f,
        val currentHalfBit: Int = 0,
        val totalHalfBits: Int = 0,
        val currentPhase: String = "STANDBY",
        val bitDurationMs: Int = OpticalSignalDecoder.DEFAULT_BIT_DURATION_MS,
        val maxJitterUs: Long = 0L,
        val hasFlashHardware: Boolean = false,
        val lastError: String? = null
    )

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val torchCameraId: String? = findTorchCameraId()

    private val _state = MutableStateFlow(TxState(hasFlashHardware = torchCameraId != null))
    val state: StateFlow<TxState> = _state.asStateFlow()

    private val cancelRequested = AtomicBoolean(false)
    @Volatile
    private var workerThread: Thread? = null

    val hasFlashHardware: Boolean get() = torchCameraId != null

    /**
     * Encodes [message] into a framed Manchester bitstream and transmits it via the rear flashlight.
     *
     * @param message UTF-8 text message (max 255 UTF-8 bytes)
     * @param bitDurationMs duration of one logical bit in ms (50..250 ms; each Manchester half-bit is bitDurationMs / 2)
     */
    fun transmit(
        message: String,
        bitDurationMs: Int = OpticalSignalDecoder.DEFAULT_BIT_DURATION_MS,
        onComplete: ((Boolean) -> Unit)? = null
    ) {
        val cameraId = torchCameraId
        if (cameraId == null) {
            _state.value = _state.value.copy(
                isTransmitting = false,
                lastError = "No flashlight hardware available on this device."
            )
            onComplete?.invoke(false)
            return
        }

        val clampedBitMs = bitDurationMs.coerceIn(
            OpticalSignalDecoder.MIN_BIT_DURATION_MS,
            OpticalSignalDecoder.MAX_BIT_DURATION_MS
        )

        val packet = try {
            PacketFramer.encodeMessage(message)
        } catch (e: IllegalArgumentException) {
            _state.value = _state.value.copy(
                isTransmitting = false,
                lastError = e.message ?: "Invalid message"
            )
            onComplete?.invoke(false)
            return
        }

        stop()
        cancelRequested.set(false)

        val halfBits = packet.manchesterHalfBits
        val halfBitDurationNs = clampedBitMs.toLong() * 500_000L
        val payloadEndHalfBit = (3 + packet.payloadBytes.size) * 16

        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            var currentTorch = false
            var maxJitterNs = 0L
            var completedSuccessfully = false

            try {
                _state.value = TxState(
                    isTransmitting = true,
                    torchOn = false,
                    progress = 0f,
                    currentHalfBit = 0,
                    totalHalfBits = halfBits.size,
                    currentPhase = "SYNCING",
                    bitDurationMs = clampedBitMs,
                    maxJitterUs = 0L,
                    hasFlashHardware = true,
                    lastError = null
                )

                // Ensure clean dark baseline before starting transmission
                setTorchSafe(cameraId, false)
                currentTorch = false
                Thread.sleep(60L)

                // Absolute nanosecond schedule prevents cumulative drift across IPC calls
                val startNs = System.nanoTime()

                for (i in halfBits.indices) {
                    if (cancelRequested.get()) break

                    val targetNs = startNs + i.toLong() * halfBitDurationNs
                    waitUntilNanoTime(targetNs)
                    if (cancelRequested.get()) break

                    val actualNs = System.nanoTime()
                    val jitterNs = abs(actualNs - targetNs)
                    if (i > 0 && jitterNs > maxJitterNs) {
                        maxJitterNs = jitterNs
                    }

                    val desiredTorch = halfBits[i]
                    if (desiredTorch != currentTorch) {
                        cameraManager.setTorchMode(cameraId, desiredTorch)
                        currentTorch = desiredTorch
                    }

                    val phase = when {
                        i < 16 -> "PREAMBLE"
                        i < 32 -> "SFD"
                        i < 48 -> "LENGTH"
                        i < payloadEndHalfBit -> "PAYLOAD"
                        else -> "CRC-8"
                    }

                    _state.value = TxState(
                        isTransmitting = true,
                        torchOn = currentTorch,
                        progress = (i + 1).toFloat() / halfBits.size.toFloat(),
                        currentHalfBit = i + 1,
                        totalHalfBits = halfBits.size,
                        currentPhase = phase,
                        bitDurationMs = clampedBitMs,
                        maxJitterUs = maxJitterNs / 1_000L,
                        hasFlashHardware = true,
                        lastError = null
                    )
                }

                // Hold the final half-bit for its full duration before turning torch OFF
                if (!cancelRequested.get()) {
                    val endNs = startNs + halfBits.size.toLong() * halfBitDurationNs
                    waitUntilNanoTime(endNs)
                    completedSuccessfully = !cancelRequested.get()
                }
            } catch (e: CameraAccessException) {
                _state.value = _state.value.copy(
                    isTransmitting = false,
                    torchOn = false,
                    currentPhase = "ERROR",
                    lastError = "Flashlight access error: ${e.message ?: e.reason}"
                )
            } catch (e: SecurityException) {
                _state.value = _state.value.copy(
                    isTransmitting = false,
                    torchOn = false,
                    currentPhase = "ERROR",
                    lastError = "Camera/Torch permission denied."
                )
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    isTransmitting = false,
                    torchOn = false,
                    currentPhase = "ERROR",
                    lastError = e.message ?: "Transmission failed"
                )
            } finally {
                setTorchSafe(cameraId, false)
                val finalError = _state.value.lastError
                _state.value = _state.value.copy(
                    isTransmitting = false,
                    torchOn = false,
                    progress = if (completedSuccessfully) 1f else 0f,
                    currentPhase = when {
                        finalError != null -> "ERROR"
                        completedSuccessfully -> "TRANSMITTED"
                        else -> "ABORTED"
                    },
                    maxJitterUs = maxJitterNs / 1_000L
                )
                onComplete?.invoke(completedSuccessfully)
            }
        }, "Flamors-TX")

        workerThread = thread
        thread.start()
    }

    fun stop() {
        cancelRequested.set(true)
        workerThread?.let { thread ->
            try {
                thread.join(400L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        workerThread = null
        torchCameraId?.let { setTorchSafe(it, false) }
    }

    /**
     * Hybrid sleep + busy-spin wait targeting an exact [System.nanoTime] deadline.
     * Sleeps for coarse intervals (> 2 ms remaining) to conserve battery, then spins
     * for the final ~1.5 ms for sub-millisecond edge precision.
     */
    private fun waitUntilNanoTime(targetNs: Long) {
        while (!cancelRequested.get()) {
            val remainingNs = targetNs - System.nanoTime()
            if (remainingNs <= 0L) return
            if (remainingNs > 2_500_000L) {
                val sleepMs = (remainingNs - 1_800_000L) / 1_000_000L
                if (sleepMs > 0L) {
                    try {
                        Thread.sleep(sleepMs)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return
                    }
                }
            } else if (remainingNs > 400_000L) {
                Thread.yield()
            }
            // Final ~400 us: tight nanoTime spin for sub-millisecond edge precision
        }
    }

    private fun setTorchSafe(cameraId: String, enabled: Boolean) {
        try {
            cameraManager.setTorchMode(cameraId, enabled)
        } catch (_: Exception) {
            // Ignore cleanup exceptions when camera is unavailable or being released
        }
    }

    private fun findTorchCameraId(): String? {
        return try {
            val ids = cameraManager.cameraIdList
            // Prefer back-facing camera with flash
            ids.firstOrNull { id ->
                val chars = cameraManager.getCameraCharacteristics(id)
                val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val facing = chars.get(CameraCharacteristics.LENS_FACING)
                hasFlash && facing == CameraCharacteristics.LENS_FACING_BACK
            } ?: ids.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        } catch (_: Exception) {
            null
        }
    }
}

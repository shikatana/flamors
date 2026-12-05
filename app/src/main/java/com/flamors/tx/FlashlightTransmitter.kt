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

/**
 * High-precision optical transmitter using [CameraManager.setTorchMode] and [TxLoopEngine]
 * with a drift-free [System.nanoTime] deadline scheduler.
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
        val isLooping: Boolean = false,
        val currentCycle: Int = 0,
        val completedCycles: Int = 0,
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
     * @param repeatLoop when true, continuously re-transmits the frame separated by [interFramePauseMs] dark pauses until [stop] is called
     * @param interFramePauseMs dark pause duration between repeated cycles (default 500 ms)
     * @param onComplete invoked when transmission finishes or stops with `(succeeded, completedCycles)`
     */
    fun transmit(
        message: String,
        bitDurationMs: Int = OpticalSignalDecoder.DEFAULT_BIT_DURATION_MS,
        repeatLoop: Boolean = false,
        interFramePauseMs: Long = TxLoopEngine.DEFAULT_INTER_FRAME_PAUSE_MS,
        onComplete: ((Boolean, Int) -> Unit)? = null
    ) {
        val cameraId = torchCameraId
        if (cameraId == null) {
            _state.value = _state.value.copy(
                isTransmitting = false,
                isLooping = false,
                lastError = "No flashlight hardware available on this device."
            )
            onComplete?.invoke(false, 0)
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
                isLooping = false,
                lastError = e.message ?: "Invalid message"
            )
            onComplete?.invoke(false, 0)
            return
        }

        stop()
        cancelRequested.set(false)

        val backend = object : TxLoopEngine.TorchBackend {
            override fun setTorch(enabled: Boolean) {
                try {
                    cameraManager.setTorchMode(cameraId, enabled)
                } catch (e: CameraAccessException) {
                    throw IllegalStateException("Flashlight access error: ${e.message ?: e.reason}", e)
                } catch (e: SecurityException) {
                    throw IllegalStateException("Camera/Torch permission denied.", e)
                }
            }
        }

        val clock = object : TxLoopEngine.TxClock {
            override fun nanoTime(): Long = System.nanoTime()

            override fun waitUntilNanoTime(targetNs: Long, isCancelled: () -> Boolean) {
                this@FlashlightTransmitter.waitUntilNanoTime(targetNs, isCancelled)
            }
        }

        val engine = TxLoopEngine(torchBackend = backend, clock = clock)

        val thread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY)
            val result = engine.execute(
                packet = packet,
                bitDurationMs = clampedBitMs,
                repeatLoop = repeatLoop,
                interFramePauseMs = interFramePauseMs,
                isCancelled = { cancelRequested.get() },
                onStateChanged = { newState -> _state.value = newState }
            )
            onComplete?.invoke(result.completedSuccessfully, result.completedCycles)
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
     * Sleeps for coarse intervals (> 2.5 ms remaining) to conserve battery, then spins
     * for the final ~1.5 ms for sub-millisecond edge precision.
     */
    private fun waitUntilNanoTime(targetNs: Long, isCancelled: () -> Boolean) {
        while (!isCancelled()) {
            val remainingNs = targetNs - System.nanoTime()
            if (remainingNs <= 0L) return
            if (remainingNs > 2_500_000L) {
                val sleepMs = (remainingNs - 1_800_000L) / 1_000_000L
                if (sleepMs > 0L) {
                    try {
                        // Wake up periodically on long pauses so Stop responds promptly
                        Thread.sleep(sleepMs.coerceAtMost(25L))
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

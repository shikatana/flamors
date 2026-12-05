package com.flamors.ui

import android.app.Application
import android.graphics.SurfaceTexture
import androidx.lifecycle.AndroidViewModel
import com.flamors.protocol.OpticalSignalDecoder
import com.flamors.protocol.PacketFramer
import com.flamors.rx.BrightSpotTracker
import com.flamors.rx.NightVisionCameraController
import com.flamors.tx.FlashlightTransmitter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class AppMode { TX, RX }

enum class RxStatus {
    IDLE,
    SYNCING,
    RECEIVING,
    DECODED,
    CRC_ERROR
}

data class WaveformPoint(
    val luma: Float,
    val threshold: Float,
    val digitalState: Boolean
)

data class ReceivedMessage(
    val id: Long,
    val text: String,
    val byteLength: Int,
    val crcHex: String,
    val contrast: Float,
    val detectedBitDurationMs: Float,
    val timeLabel: String
)

data class SentMessage(
    val id: Long,
    val text: String,
    val bitDurationMs: Int,
    val byteLength: Int,
    val timeLabel: String,
    val cycleCount: Int = 1
)

data class RxUiState(
    val cameraTelemetry: NightVisionCameraController.CameraTelemetry =
        NightVisionCameraController.CameraTelemetry(),
    val roiFraction: Float = 0.10f,
    val trackedCenterXNorm: Float = 0.5f,
    val trackedCenterYNorm: Float = 0.5f,
    val isSpotLocked: Boolean = false,
    val spotVisible: Boolean = false,
    val meanLuma: Float = 0f,
    val peakLuma: Int = 0,
    val threshold: Float = 0f,
    val contrast: Float = 0f,
    val digitalState: Boolean = false,
    val decoderState: OpticalSignalDecoder.State = OpticalSignalDecoder.State.SEARCHING_SYNC,
    val rxStatus: RxStatus = RxStatus.IDLE,
    val frameProgress: Float = 0f,
    val estimatedBitDurationMs: Float = OpticalSignalDecoder.DEFAULT_BIT_DURATION_MS.toFloat(),
    val detectedBitDurationMs: Float? = null,
    val detectedBps: Float? = null,
    val waveform: List<WaveformPoint> = emptyList(),
    val receivedMessages: List<ReceivedMessage> = emptyList(),
    val crcErrorCount: Int = 0,
    val manchesterErrorCount: Int = 0,
    val lastFailureReason: OpticalSignalDecoder.FailureReason = OpticalSignalDecoder.FailureReason.NONE,
    val lastRawBitCount: Int = 0,
    val errorMessage: String? = null
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val MAX_WAVEFORM_POINTS = 120
        private const val UI_THROTTLE_NS = 33_000_000L // ~30 Hz UI waveform refresh
        private const val STICKY_STATUS_HOLD_NS = 2_500_000_000L // Hold Decoded / CRC Error badge for 2.5s
        private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.US)
    }

    private val _activeMode = MutableStateFlow(AppMode.TX)
    val activeMode: StateFlow<AppMode> = _activeMode.asStateFlow()

    // TX bit duration only (RX automatically detects BPS from incoming preamble/SFD)
    private val _bitDurationMs = MutableStateFlow(OpticalSignalDecoder.DEFAULT_BIT_DURATION_MS)
    val bitDurationMs: StateFlow<Int> = _bitDurationMs.asStateFlow()

    private val _txMessageInput = MutableStateFlow("")
    val txMessageInput: StateFlow<String> = _txMessageInput.asStateFlow()

    private val _repeatLoop = MutableStateFlow(false)
    val repeatLoop: StateFlow<Boolean> = _repeatLoop.asStateFlow()

    private val _sentHistory = MutableStateFlow<List<SentMessage>>(emptyList())
    val sentHistory: StateFlow<List<SentMessage>> = _sentHistory.asStateFlow()

    private val _rxState = MutableStateFlow(RxUiState())
    val rxState: StateFlow<RxUiState> = _rxState.asStateFlow()

    val transmitter = FlashlightTransmitter(application.applicationContext)
    val txState: StateFlow<FlashlightTransmitter.TxState> = transmitter.state

    private val decoderLock = Any()
    private val decoder = OpticalSignalDecoder()
    private val waveformBuffer = ArrayDeque<WaveformPoint>(MAX_WAVEFORM_POINTS + 4)
    private var lastUiUpdateNs: Long = 0L
    private var stickyStatus: RxStatus? = null
    private var stickyStatusUntilNs: Long = 0L
    private val nextMsgId = AtomicLong(1L)

    private val cameraController = NightVisionCameraController(
        context = application.applicationContext,
        onLumaSample = { tsNs, measurement, fps ->
            handleCameraLumaSample(tsNs, measurement, fps)
        },
        onTelemetryChanged = { telemetry ->
            _rxState.update { state ->
                state.copy(
                    cameraTelemetry = telemetry,
                    errorMessage = if (telemetry.isStreaming) null else state.errorMessage
                )
            }
        },
        onError = { error ->
            _rxState.update { it.copy(errorMessage = error) }
        }
    )

    fun selectMode(mode: AppMode) {
        if (_activeMode.value == mode) return
        when (mode) {
            AppMode.TX -> {
                // Release Camera2 so setTorchMode can claim the rear flashlight
                stopReceiver()
            }
            AppMode.RX -> {
                // Stop any active torch transmission before opening Camera2
                transmitter.stop()
            }
        }
        _activeMode.value = mode
    }

    fun updateTxMessage(input: String) {
        // Guard against exceeding 255 UTF-8 bytes while allowing edits/deletions
        if (input.toByteArray(Charsets.UTF_8).size <= PacketFramer.MAX_PAYLOAD_BYTES) {
            _txMessageInput.value = input
        }
    }

    fun updateBitDurationMs(ms: Int) {
        val clamped = ms.coerceIn(
            OpticalSignalDecoder.MIN_BIT_DURATION_MS,
            OpticalSignalDecoder.MAX_BIT_DURATION_MS
        )
        _bitDurationMs.value = clamped
    }

    fun setRepeatLoop(enabled: Boolean) {
        if (!txState.value.isTransmitting) {
            _repeatLoop.value = enabled
        }
    }

    fun startTransmission() {
        val text = _txMessageInput.value
        if (text.isEmpty() || txState.value.isTransmitting) return
        val bitMs = _bitDurationMs.value
        val loopEnabled = _repeatLoop.value
        val byteLen = text.toByteArray(Charsets.UTF_8).size
        transmitter.transmit(
            message = text,
            bitDurationMs = bitMs,
            repeatLoop = loopEnabled
        ) { success, completedCycles ->
            if (success && completedCycles > 0) {
                val entry = SentMessage(
                    id = nextMsgId.getAndIncrement(),
                    text = text,
                    bitDurationMs = bitMs,
                    byteLength = byteLen,
                    timeLabel = currentTimeLabel(),
                    cycleCount = completedCycles
                )
                _sentHistory.update { listOf(entry) + it.take(19) }
            }
        }
    }

    fun abortTransmission() {
        transmitter.stop()
    }

    fun startReceiver(surfaceTexture: SurfaceTexture) {
        transmitter.stop()
        synchronized(decoderLock) {
            decoder.reset()
            waveformBuffer.clear()
            lastUiUpdateNs = 0L
            stickyStatus = null
            stickyStatusUntilNs = 0L
        }
        _rxState.update {
            it.copy(
                errorMessage = null,
                waveform = emptyList(),
                trackedCenterXNorm = 0.5f,
                trackedCenterYNorm = 0.5f,
                isSpotLocked = false,
                spotVisible = false,
                decoderState = OpticalSignalDecoder.State.SEARCHING_SYNC,
                rxStatus = RxStatus.IDLE,
                frameProgress = 0f,
                detectedBitDurationMs = null,
                detectedBps = null,
                lastFailureReason = OpticalSignalDecoder.FailureReason.NONE,
                lastRawBitCount = 0
            )
        }
        cameraController.roiFraction = _rxState.value.roiFraction
        cameraController.start(surfaceTexture)
    }

    fun stopReceiver() {
        cameraController.stop()
    }

    fun setRoiFraction(fraction: Float) {
        val clamped = fraction.coerceIn(0.05f, 0.25f)
        cameraController.roiFraction = clamped
        _rxState.update { it.copy(roiFraction = clamped) }
    }

    fun setExposureMultiplier(multiplier: Int) {
        cameraController.setExposureMultiplier(multiplier)
    }

    fun resetDecoder() {
        cameraController.resetTracker()
        synchronized(decoderLock) {
            decoder.reset()
            waveformBuffer.clear()
            lastUiUpdateNs = 0L
            stickyStatus = null
            stickyStatusUntilNs = 0L
        }
        _rxState.update {
            it.copy(
                trackedCenterXNorm = 0.5f,
                trackedCenterYNorm = 0.5f,
                isSpotLocked = false,
                spotVisible = false,
                decoderState = OpticalSignalDecoder.State.SEARCHING_SYNC,
                rxStatus = RxStatus.IDLE,
                frameProgress = 0f,
                detectedBitDurationMs = null,
                detectedBps = null,
                waveform = emptyList(),
                crcErrorCount = 0,
                manchesterErrorCount = 0,
                lastFailureReason = OpticalSignalDecoder.FailureReason.NONE,
                lastRawBitCount = 0
            )
        }
    }

    fun clearReceivedMessages() {
        _rxState.update { it.copy(receivedMessages = emptyList()) }
    }

    private fun handleCameraLumaSample(
        timestampNs: Long,
        measurement: BrightSpotTracker.TrackedRoiMeasurement,
        actualFps: Float
    ) {
        val result: OpticalSignalDecoder.ProcessResult
        val waveformSnapshot: List<WaveformPoint>?
        val computedStatus: RxStatus

        synchronized(decoderLock) {
            result = decoder.processSample(timestampNs, measurement.meanLuma)

            for (event in result.events) {
                when (event) {
                    is OpticalSignalDecoder.Event.PacketReceived -> {
                        stickyStatus = RxStatus.DECODED
                        stickyStatusUntilNs = timestampNs + STICKY_STATUS_HOLD_NS
                    }
                    is OpticalSignalDecoder.Event.CrcError -> {
                        stickyStatus = RxStatus.CRC_ERROR
                        stickyStatusUntilNs = timestampNs + STICKY_STATUS_HOLD_NS
                    }
                    is OpticalSignalDecoder.Event.SyncLocked -> {
                        stickyStatus = null
                        stickyStatusUntilNs = 0L
                    }
                    is OpticalSignalDecoder.Event.ManchesterViolation,
                    is OpticalSignalDecoder.Event.FrameTimeout -> Unit
                }
            }

            if (stickyStatus != null && timestampNs > stickyStatusUntilNs) {
                stickyStatus = null
                stickyStatusUntilNs = 0L
            }

            computedStatus = when {
                result.state != OpticalSignalDecoder.State.SEARCHING_SYNC -> RxStatus.RECEIVING
                stickyStatus != null -> stickyStatus!!
                result.signalActive -> RxStatus.SYNCING
                else -> RxStatus.IDLE
            }

            if (waveformBuffer.size >= MAX_WAVEFORM_POINTS) {
                waveformBuffer.removeFirst()
            }
            waveformBuffer.addLast(
                WaveformPoint(
                    luma = result.sample.luma,
                    threshold = result.sample.threshold,
                    digitalState = result.sample.digitalState
                )
            )

            val hasImportantEvent = result.events.isNotEmpty()
            val elapsedSinceLastUi = timestampNs - lastUiUpdateNs
            val shouldPublishUi = hasImportantEvent ||
                lastUiUpdateNs == 0L ||
                elapsedSinceLastUi >= UI_THROTTLE_NS ||
                elapsedSinceLastUi < 0L
            waveformSnapshot = if (shouldPublishUi) {
                lastUiUpdateNs = timestampNs
                waveformBuffer.toList()
            } else {
                null
            }
        }

        if (waveformSnapshot != null) {
            val newMessages = mutableListOf<ReceivedMessage>()
            var crcErrorsDelta = 0
            var manchesterErrorsDelta = 0

            for (event in result.events) {
                when (event) {
                    is OpticalSignalDecoder.Event.PacketReceived -> {
                        newMessages.add(
                            ReceivedMessage(
                                id = nextMsgId.getAndIncrement(),
                                text = event.message,
                                byteLength = event.payloadBytes.size,
                                crcHex = "%02X".format(event.crc8.toInt() and 0xFF),
                                contrast = event.contrast,
                                detectedBitDurationMs = event.detectedBitDurationMs,
                                timeLabel = currentTimeLabel()
                            )
                        )
                    }
                    is OpticalSignalDecoder.Event.CrcError -> crcErrorsDelta++
                    is OpticalSignalDecoder.Event.ManchesterViolation -> manchesterErrorsDelta++
                    is OpticalSignalDecoder.Event.SyncLocked,
                    is OpticalSignalDecoder.Event.FrameTimeout -> Unit
                }
            }

            _rxState.update { current ->
                val updatedMessages = if (newMessages.isNotEmpty()) {
                    (newMessages + current.receivedMessages).take(50)
                } else {
                    current.receivedMessages
                }
                current.copy(
                    cameraTelemetry = current.cameraTelemetry.copy(actualFps = actualFps),
                    trackedCenterXNorm = measurement.centerXNorm,
                    trackedCenterYNorm = measurement.centerYNorm,
                    isSpotLocked = measurement.isLocked,
                    spotVisible = measurement.spotVisible,
                    meanLuma = measurement.meanLuma,
                    peakLuma = measurement.peakLuma,
                    threshold = result.sample.threshold,
                    contrast = result.sample.contrast,
                    digitalState = result.sample.digitalState,
                    decoderState = result.state,
                    rxStatus = computedStatus,
                    frameProgress = result.frameProgress,
                    estimatedBitDurationMs = result.estimatedBitDurationMs,
                    detectedBitDurationMs = result.detectedBitDurationMs,
                    detectedBps = result.detectedBps,
                    waveform = waveformSnapshot,
                    receivedMessages = updatedMessages,
                    crcErrorCount = current.crcErrorCount + crcErrorsDelta,
                    manchesterErrorCount = current.manchesterErrorCount + manchesterErrorsDelta,
                    lastFailureReason = result.lastFailureReason,
                    lastRawBitCount = result.lastRawBitCount
                )
            }
        }
    }

    private fun currentTimeLabel(): String = LocalTime.now().format(TIME_FORMATTER)

    override fun onCleared() {
        super.onCleared()
        transmitter.stop()
        cameraController.stop()
    }
}

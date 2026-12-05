package com.flamors.ui

import android.app.Application
import android.graphics.SurfaceTexture
import androidx.lifecycle.AndroidViewModel
import com.flamors.protocol.OpticalSignalDecoder
import com.flamors.protocol.PacketFramer
import com.flamors.rx.NightVisionCameraController
import com.flamors.rx.RoiLumaExtractor
import com.flamors.tx.FlashlightTransmitter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class AppMode { TX, RX }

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
    val timeLabel: String
)

data class SentMessage(
    val id: Long,
    val text: String,
    val bitDurationMs: Int,
    val byteLength: Int,
    val timeLabel: String
)

data class RxUiState(
    val cameraTelemetry: NightVisionCameraController.CameraTelemetry =
        NightVisionCameraController.CameraTelemetry(),
    val roiFraction: Float = 0.10f,
    val meanLuma: Float = 0f,
    val peakLuma: Int = 0,
    val threshold: Float = 0f,
    val contrast: Float = 0f,
    val digitalState: Boolean = false,
    val decoderState: OpticalSignalDecoder.State = OpticalSignalDecoder.State.SEARCHING_SYNC,
    val frameProgress: Float = 0f,
    val estimatedBitDurationMs: Float = OpticalSignalDecoder.DEFAULT_BIT_DURATION_MS.toFloat(),
    val waveform: List<WaveformPoint> = emptyList(),
    val receivedMessages: List<ReceivedMessage> = emptyList(),
    val crcErrorCount: Int = 0,
    val manchesterErrorCount: Int = 0,
    val errorMessage: String? = null
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    companion object {
        private const val MAX_WAVEFORM_POINTS = 120
        private const val UI_THROTTLE_NS = 33_000_000L // ~30 Hz UI waveform refresh
    }

    private val timeFormatter = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val _activeMode = MutableStateFlow(AppMode.TX)
    val activeMode: StateFlow<AppMode> = _activeMode.asStateFlow()

    private val _bitDurationMs = MutableStateFlow(OpticalSignalDecoder.DEFAULT_BIT_DURATION_MS)
    val bitDurationMs: StateFlow<Int> = _bitDurationMs.asStateFlow()

    private val _txMessageInput = MutableStateFlow("")
    val txMessageInput: StateFlow<String> = _txMessageInput.asStateFlow()

    private val _sentHistory = MutableStateFlow<List<SentMessage>>(emptyList())
    val sentHistory: StateFlow<List<SentMessage>> = _sentHistory.asStateFlow()

    private val _rxState = MutableStateFlow(RxUiState())
    val rxState: StateFlow<RxUiState> = _rxState.asStateFlow()

    val transmitter = FlashlightTransmitter(application.applicationContext)
    val txState: StateFlow<FlashlightTransmitter.TxState> = transmitter.state

    private val decoderLock = Any()
    private val decoder = OpticalSignalDecoder(bitDurationMs = OpticalSignalDecoder.DEFAULT_BIT_DURATION_MS)
    private val waveformBuffer = ArrayDeque<WaveformPoint>(MAX_WAVEFORM_POINTS + 4)
    private var lastUiUpdateNs: Long = 0L
    private var nextMsgId: Long = 1L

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
        synchronized(decoderLock) {
            decoder.setBitDurationMs(clamped)
        }
        _rxState.update {
            it.copy(
                estimatedBitDurationMs = clamped.toFloat(),
                decoderState = OpticalSignalDecoder.State.SEARCHING_SYNC,
                frameProgress = 0f
            )
        }
    }

    fun startTransmission() {
        val text = _txMessageInput.value
        if (text.isEmpty() || txState.value.isTransmitting) return
        val bitMs = _bitDurationMs.value
        val byteLen = text.toByteArray(Charsets.UTF_8).size
        transmitter.transmit(message = text, bitDurationMs = bitMs) { success ->
            if (success) {
                val entry = SentMessage(
                    id = nextMsgId++,
                    text = text,
                    bitDurationMs = bitMs,
                    byteLength = byteLen,
                    timeLabel = timeFormatter.format(Date())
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
        }
        _rxState.update { it.copy(errorMessage = null, waveform = emptyList()) }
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
        synchronized(decoderLock) {
            decoder.reset()
            waveformBuffer.clear()
        }
        _rxState.update {
            it.copy(
                decoderState = OpticalSignalDecoder.State.SEARCHING_SYNC,
                frameProgress = 0f,
                waveform = emptyList(),
                crcErrorCount = 0,
                manchesterErrorCount = 0
            )
        }
    }

    fun clearReceivedMessages() {
        _rxState.update { it.copy(receivedMessages = emptyList()) }
    }

    private fun handleCameraLumaSample(
        timestampNs: Long,
        measurement: RoiLumaExtractor.RoiMeasurement,
        actualFps: Float
    ) {
        val result: OpticalSignalDecoder.ProcessResult
        val waveformSnapshot: List<WaveformPoint>?

        synchronized(decoderLock) {
            result = decoder.processSample(timestampNs, measurement.meanLuma)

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
            val shouldPublishUi = hasImportantEvent || (timestampNs - lastUiUpdateNs >= UI_THROTTLE_NS)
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
                                id = nextMsgId++,
                                text = event.message,
                                byteLength = event.payloadBytes.size,
                                crcHex = "%02X".format(event.crc8.toInt() and 0xFF),
                                contrast = event.contrast,
                                timeLabel = timeFormatter.format(Date())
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
                    meanLuma = measurement.meanLuma,
                    peakLuma = measurement.peakLuma,
                    threshold = result.sample.threshold,
                    contrast = result.sample.contrast,
                    digitalState = result.sample.digitalState,
                    decoderState = result.state,
                    frameProgress = result.frameProgress,
                    estimatedBitDurationMs = result.estimatedBitDurationMs,
                    waveform = waveformSnapshot,
                    receivedMessages = updatedMessages,
                    crcErrorCount = current.crcErrorCount + crcErrorsDelta,
                    manchesterErrorCount = current.manchesterErrorCount + manchesterErrorsDelta
                )
            }
        }
    }

    override fun onCleared() {
        super.onCleared()
        transmitter.stop()
        cameraController.stop()
    }
}

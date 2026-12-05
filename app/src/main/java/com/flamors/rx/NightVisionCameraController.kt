package com.flamors.rx

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import kotlin.math.abs

/**
 * Camera2 optical receiver controller with mandatory Night-Mode Lock and forced 60/120 FPS:
 *  - Selects a low-resolution `YUV_420_888` `ImageReader` surface (640x480 or smallest >= 320x240)
 *    whose sensor min frame duration supports 60/120 FPS to avoid bandwidth throttling.
 *  - Queries `CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES` for `[120, 120]` / `[60, 60]` (highest fixed
 *    FPS >= 60), explicitly sets `SENSOR_FRAME_DURATION` (e.g. `16_666_666L` ns for 60 FPS) when
 *    `CONTROL_AE_MODE_OFF`, and caps `SENSOR_EXPOSURE_TIME` strictly below frame duration
 *    (<= 5 ms at 60 FPS) so HAL readout overhead never drops the stream to 30 FPS.
 *  - Falls back to `CameraConstrainedHighSpeedCaptureSession` on devices that only expose 60/120 FPS
 *    in high-speed video mode, with automatic graceful fallback to a standard session if needed.
 *  - Uses hardware `image.timestamp` (nanoseconds) for all FPS measurements and downstream decoding.
 */
class NightVisionCameraController(
    context: Context,
    private val onLumaSample: (timestampNs: Long, measurement: BrightSpotTracker.TrackedRoiMeasurement, actualFps: Float) -> Unit,
    private val onTelemetryChanged: (CameraTelemetry) -> Unit,
    private val onError: (String) -> Unit
) {
    companion object {
        private const val FRAME_DURATION_60_FPS_NS = 16_666_666L
        private const val FRAME_DURATION_120_FPS_NS = 8_333_333L
        private const val MAX_MANUAL_EXPOSURE_60_FPS_NS = 5_000_000L
        private const val MAX_MANUAL_EXPOSURE_120_FPS_NS = 4_000_000L
        private const val SENSOR_60_FPS_MIN_DURATION_LIMIT_NS = 17_500_000L
        private const val SENSOR_120_FPS_MIN_DURATION_LIMIT_NS = 9_000_000L
    }

    data class CameraTelemetry(
        val isStreaming: Boolean = false,
        val targetFps: Int = 60,
        val actualFps: Float = 0f,
        val resolutionWidth: Int = 0,
        val resolutionHeight: Int = 0,
        val sensorOrientation: Int = 90,
        val manualSensorSupported: Boolean = false,
        val isHighSpeedSession: Boolean = false,
        val lockedIso: Int = 0,
        val lockedExposureNs: Long = 0L,
        val minIso: Int = 0,
        val minExposureNs: Long = 0L,
        val exposureMultiplier: Int = 1
    )

    private data class StreamConfig(
        val size: Size,
        val fpsRange: Range<Int>,
        val targetFps: Int,
        val minFrameDurationNs: Long,
        val highSpeed: Boolean
    )

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private var backgroundThread: HandlerThread? = null
    private var backgroundHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var activeSurfaceTexture: SurfaceTexture? = null

    private var activeCameraId: String? = null
    private var activeCharacteristics: CameraCharacteristics? = null
    private var activeFpsRange: Range<Int> = Range(30, 30)
    private var activeTargetFps: Int = 30
    private var activeStreamSize: Size = Size(640, 480)
    private var activeMinFrameDurationNs: Long = 0L
    private var usingHighSpeedSession: Boolean = false
    private var standardFallbackConfig: StreamConfig? = null

    private var manualSensorSupported: Boolean = false
    private var minIso: Int = 100
    private var maxIso: Int = 100
    private var minExposureNs: Long = 100_000L
    private var maxExposureNs: Long = 16_000_000L

    @Volatile
    var roiFraction: Float = 0.10f

    @Volatile
    private var exposureMultiplier: Int = 1

    @Volatile
    private var isStopped: Boolean = true

    @Volatile
    private var resetTrackerRequested: Boolean = false

    // Accessed only on the camera handler thread
    private val brightSpotTracker = BrightSpotTracker()

    // Hardware-timestamp FPS meter state (accessed only on camera handler thread)
    private var fpsWindowStartNs: Long = 0L
    private var fpsFrameCount: Int = 0
    private var currentMeasuredFps: Float = 0f

    @SuppressLint("MissingPermission")
    fun start(surfaceTexture: SurfaceTexture) {
        stop()
        isStopped = false
        resetTrackerRequested = true
        activeSurfaceTexture = surfaceTexture

        val thread = HandlerThread("FlamorsCamera2").apply { start() }
        backgroundThread = thread
        val handler = Handler(thread.looper)
        backgroundHandler = handler

        val cameraId = selectBackCameraId()
        if (cameraId == null) {
            onError("No rear camera available for optical RX.")
            stop()
            return
        }

        try {
            val chars = cameraManager.getCameraCharacteristics(cameraId)
            activeCameraId = cameraId
            activeCharacteristics = chars

            val capabilities = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            manualSensorSupported = capabilities.contains(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR
            )
            val highSpeedSupported = capabilities.contains(
                CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO
            )

            val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            minIso = isoRange?.lower ?: 100
            maxIso = isoRange?.upper ?: minIso

            val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            minExposureNs = expRange?.lower ?: 100_000L
            maxExposureNs = expRange?.upper ?: 16_000_000L

            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888) ?: arrayOf(Size(640, 480))
            val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?: arrayOf(Range(30, 30))

            val standardSize = chooseOptimalYuvSize(yuvSizes, map)
            val standardMinDur = getEffectiveMinFrameDurationNs(map, standardSize)
            val (stdRange, stdFps) = chooseFpsRange(fpsRanges, standardMinDur)
            val stdConfig = StreamConfig(
                size = standardSize,
                fpsRange = stdRange,
                targetFps = stdFps,
                minFrameDurationNs = standardMinDur,
                highSpeed = false
            )
            standardFallbackConfig = stdConfig

            // If standard CameraCaptureSession does not expose >= 60 FPS, try Constrained High-Speed
            val chosenConfig = if (stdConfig.targetFps >= 60) {
                stdConfig
            } else if (highSpeedSupported && map != null) {
                chooseHighSpeedConfig(map, yuvSizes) ?: stdConfig
            } else {
                stdConfig
            }

            applyStreamConfig(chosenConfig, surfaceTexture, handler)

            cameraManager.openCamera(
                cameraId,
                object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (isStopped) {
                            camera.close()
                            return
                        }
                        cameraDevice = camera
                        createCaptureSession(camera)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        cameraDevice = null
                        onError("Camera disconnected.")
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        cameraDevice = null
                        onError("Camera2 error code: $error")
                    }
                },
                handler
            )
        } catch (e: CameraAccessException) {
            onError("Camera2 access failed: ${e.message}")
            stop()
        } catch (e: SecurityException) {
            onError("Camera permission required for RX mode.")
            stop()
        } catch (e: Exception) {
            onError("Failed to start RX camera: ${e.message}")
            stop()
        }
    }

    private fun applyStreamConfig(
        config: StreamConfig,
        surfaceTexture: SurfaceTexture,
        handler: Handler
    ) {
        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        try {
            previewSurface?.release()
        } catch (_: Exception) {
        }

        activeStreamSize = config.size
        activeFpsRange = config.fpsRange
        activeTargetFps = config.targetFps
        activeMinFrameDurationNs = config.minFrameDurationNs
        usingHighSpeedSession = config.highSpeed

        surfaceTexture.setDefaultBufferSize(activeStreamSize.width, activeStreamSize.height)
        previewSurface = Surface(surfaceTexture)

        val reader = ImageReader.newInstance(
            activeStreamSize.width,
            activeStreamSize.height,
            ImageFormat.YUV_420_888,
            4
        )
        reader.setOnImageAvailableListener({ r ->
            val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                if (isStopped) return@setOnImageAvailableListener
                val yPlane = image.planes[0]
                val timestampNs = image.timestamp
                updateMeasuredFps(timestampNs)

                if (resetTrackerRequested) {
                    brightSpotTracker.reset()
                    resetTrackerRequested = false
                }

                val measurement = brightSpotTracker.trackAndMeasure(
                    yBuffer = yPlane.buffer,
                    imageWidth = image.width,
                    imageHeight = image.height,
                    rowStride = yPlane.rowStride,
                    pixelStride = yPlane.pixelStride,
                    timestampNs = timestampNs,
                    roiFraction = roiFraction
                )
                onLumaSample(timestampNs, measurement, currentMeasuredFps)
            } finally {
                image.close()
            }
        }, handler)
        imageReader = reader
    }

    /**
     * Adjusts the manual exposure multiplier relative to `minExposureNs` (`1` = strict minimum).
     * Exposure is always capped strictly below the frame period so 60/120 FPS cadence never drops.
     */
    fun setExposureMultiplier(multiplier: Int) {
        exposureMultiplier = multiplier.coerceIn(1, 64)
        backgroundHandler?.post {
            if (!isStopped) {
                applyRepeatingNightLockRequest()
            }
        }
    }

    fun resetTracker() {
        resetTrackerRequested = true
    }

    fun stop() {
        isStopped = true
        try {
            captureSession?.stopRepeating()
        } catch (_: Exception) {
        }
        try {
            captureSession?.close()
        } catch (_: Exception) {
        }
        captureSession = null

        try {
            cameraDevice?.close()
        } catch (_: Exception) {
        }
        cameraDevice = null

        try {
            imageReader?.close()
        } catch (_: Exception) {
        }
        imageReader = null

        try {
            previewSurface?.release()
        } catch (_: Exception) {
        }
        previewSurface = null
        activeSurfaceTexture = null

        backgroundThread?.quitSafely()
        try {
            backgroundThread?.join(300L)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        backgroundThread = null
        backgroundHandler = null

        fpsWindowStartNs = 0L
        fpsFrameCount = 0
        currentMeasuredFps = 0f
        usingHighSpeedSession = false
        standardFallbackConfig = null

        onTelemetryChanged(CameraTelemetry(isStreaming = false))
    }

    @Suppress("DEPRECATION")
    private fun createCaptureSession(camera: CameraDevice) {
        val readerSurface = imageReader?.surface ?: return
        val preview = previewSurface ?: return
        val handler = backgroundHandler ?: return

        if (usingHighSpeedSession) {
            try {
                camera.createConstrainedHighSpeedCaptureSession(
                    listOf(preview, readerSurface),
                    object : CameraCaptureSession.StateCallback() {
                        override fun onConfigured(session: CameraCaptureSession) {
                            if (isStopped) {
                                session.close()
                                return
                            }
                            captureSession = session
                            applyRepeatingNightLockRequest()
                        }

                        override fun onConfigureFailed(session: CameraCaptureSession) {
                            if (!isStopped) {
                                fallbackToStandardSession(camera)
                            }
                        }
                    },
                    handler
                )
                return
            } catch (_: Exception) {
                if (!isStopped) {
                    fallbackToStandardSession(camera)
                }
                return
            }
        }

        try {
            camera.createCaptureSession(
                listOf(preview, readerSurface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (isStopped) {
                            session.close()
                            return
                        }
                        captureSession = session
                        applyRepeatingNightLockRequest()
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        onError("Camera2 session configuration failed.")
                    }
                },
                handler
            )
        } catch (e: Exception) {
            onError("Failed to configure Camera2 session: ${e.message}")
        }
    }

    private fun fallbackToStandardSession(camera: CameraDevice) {
        val fallback = standardFallbackConfig ?: run {
            onError("High-speed Camera2 session failed and no fallback config available.")
            return
        }
        val surfaceTexture = activeSurfaceTexture ?: return
        val handler = backgroundHandler ?: return
        applyStreamConfig(fallback, surfaceTexture, handler)
        createCaptureSession(camera)
    }

    private fun applyRepeatingNightLockRequest() {
        val camera = cameraDevice ?: return
        val session = captureSession ?: return
        val readerSurface = imageReader?.surface ?: return
        val preview = previewSurface ?: return
        val handler = backgroundHandler ?: return
        val chars = activeCharacteristics

        try {
            val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            builder.addTarget(preview)
            builder.addTarget(readerSurface)

            val targetFrameDurationNs = computeFrameDurationNs(activeTargetFps, activeMinFrameDurationNs)
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, activeFpsRange)
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)

            // Disable autofocus and lock focus to infinity for long-distance optical reception
            val minFocusDist = chars?.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            if (minFocusDist > 0f) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0.0f)
            }

            // Disable stabilization, face detection, and post-processing that can throttle 60/120 FPS
            builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
            val oisModes = chars?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION)
            if (oisModes != null && oisModes.contains(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)) {
                builder.set(
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                    CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF
                )
            }
            builder.set(
                CaptureRequest.STATISTICS_FACE_DETECT_MODE,
                CaptureRequest.STATISTICS_FACE_DETECT_MODE_OFF
            )
            builder.set(
                CaptureRequest.NOISE_REDUCTION_MODE,
                CaptureRequest.NOISE_REDUCTION_MODE_FAST
            )
            builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)

            var appliedIso = minIso
            var appliedExposureNs = minExposureNs

            if (manualSensorSupported) {
                // Night-Mode Lock: disable auto-exposure and pin ISO, exposure, and frame duration
                builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)

                // Keep SENSOR_EXPOSURE_TIME strictly below frame duration (<= 5ms at 60 FPS, <= 4ms at 120 FPS)
                val exposureCapForFps = when {
                    activeTargetFps >= 120 -> minOf(MAX_MANUAL_EXPOSURE_120_FPS_NS, targetFrameDurationNs - 1_500_000L)
                    activeTargetFps >= 60 -> minOf(MAX_MANUAL_EXPOSURE_60_FPS_NS, targetFrameDurationNs - 2_000_000L)
                    else -> minOf(10_000_000L, targetFrameDurationNs - 3_000_000L)
                }.coerceAtLeast(minExposureNs.coerceAtMost(targetFrameDurationNs - 500_000L))

                val safeUpperExposure = minOf(maxExposureNs, exposureCapForFps)
                    .coerceAtLeast(minExposureNs)
                val desiredExposure = (minExposureNs * exposureMultiplier.toLong())
                    .coerceIn(minExposureNs, safeUpperExposure)

                appliedIso = minIso
                appliedExposureNs = desiredExposure

                builder.set(CaptureRequest.SENSOR_SENSITIVITY, appliedIso)
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, appliedExposureNs)
                builder.set(CaptureRequest.SENSOR_FRAME_DURATION, targetFrameDurationNs)
            } else {
                // Graceful fallback on devices without MANUAL_SENSOR capability
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                val compRange = chars?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
                if (compRange != null) {
                    builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, compRange.lower)
                }
            }

            if (session is CameraConstrainedHighSpeedCaptureSession) {
                val requestList = session.createHighSpeedRequestList(builder.build())
                session.setRepeatingBurst(requestList, null, handler)
            } else {
                session.setRepeatingRequest(builder.build(), null, handler)
            }

            val sensorOrientation = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            onTelemetryChanged(
                CameraTelemetry(
                    isStreaming = true,
                    targetFps = activeTargetFps,
                    actualFps = currentMeasuredFps,
                    resolutionWidth = activeStreamSize.width,
                    resolutionHeight = activeStreamSize.height,
                    sensorOrientation = sensorOrientation,
                    manualSensorSupported = manualSensorSupported,
                    isHighSpeedSession = session is CameraConstrainedHighSpeedCaptureSession,
                    lockedIso = appliedIso,
                    lockedExposureNs = appliedExposureNs,
                    minIso = minIso,
                    minExposureNs = minExposureNs,
                    exposureMultiplier = exposureMultiplier
                )
            )
        } catch (e: Exception) {
            onError("Failed to apply Night-Mode Lock: ${e.message}")
        }
    }

    private fun computeFrameDurationNs(targetFps: Int, minFrameDurationNs: Long): Long {
        val nominalNs = when {
            targetFps >= 120 -> FRAME_DURATION_120_FPS_NS
            targetFps >= 60 -> FRAME_DURATION_60_FPS_NS
            else -> 1_000_000_000L / targetFps.coerceAtLeast(15).toLong()
        }
        return if (minFrameDurationNs > nominalNs && minFrameDurationNs <= nominalNs + 1_500_000L) {
            minFrameDurationNs
        } else {
            nominalNs
        }
    }

    private fun updateMeasuredFps(timestampNs: Long) {
        if (fpsWindowStartNs == 0L || timestampNs < fpsWindowStartNs) {
            fpsWindowStartNs = timestampNs
            fpsFrameCount = 0
            return
        }
        fpsFrameCount++
        val elapsedNs = timestampNs - fpsWindowStartNs
        val minWindowNs = if (currentMeasuredFps <= 0f) 250_000_000L else 500_000_000L
        if (elapsedNs >= minWindowNs) {
            currentMeasuredFps = (fpsFrameCount * 1_000_000_000f) / elapsedNs.toFloat()
            fpsWindowStartNs = timestampNs
            fpsFrameCount = 0
        }
    }

    private fun selectBackCameraId(): String? {
        return try {
            val ids = cameraManager.cameraIdList
            // Prefer back camera with MANUAL_SENSOR capability
            ids.firstOrNull { id ->
                val c = cameraManager.getCameraCharacteristics(id)
                val facing = c.get(CameraCharacteristics.LENS_FACING)
                val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
                facing == CameraCharacteristics.LENS_FACING_BACK &&
                    caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
            } ?: ids.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: ids.firstOrNull()
        } catch (_: Exception) {
            null
        }
    }

    private fun getEffectiveMinFrameDurationNs(map: StreamConfigurationMap?, size: Size): Long {
        if (map == null) return 0L
        val yuvDur = try {
            map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, size)
        } catch (_: Exception) {
            0L
        }
        val previewDur = try {
            map.getOutputMinFrameDuration(SurfaceTexture::class.java, size)
        } catch (_: Exception) {
            0L
        }
        return maxOf(yuvDur, previewDur)
    }

    private fun chooseOptimalYuvSize(sizes: Array<Size>, map: StreamConfigurationMap?): Size {
        // Low-resolution YUV_420_888 (>= 320x240) to avoid ISP/memory bandwidth throttling
        val validSizes = sizes.filter { it.width >= 320 && it.height >= 240 && it.width <= 1280 }
        val pool = if (validSizes.isNotEmpty()) validSizes else sizes.toList()

        // Prefer sizes whose sensor min frame duration explicitly supports >= 60 FPS
        val fast60Pool = pool.filter { size ->
            val minDur = getEffectiveMinFrameDurationNs(map, size)
            minDur == 0L || minDur <= SENSOR_60_FPS_MIN_DURATION_LIMIT_NS
        }
        val preferredPool = if (fast60Pool.isNotEmpty()) fast60Pool else pool

        // Exact 640x480 is ideal; otherwise prefer smallest supported >= 320x240 (up to 640x480)
        preferredPool.firstOrNull { it.width == 640 && it.height == 480 }?.let { return it }
        val lowResPool = preferredPool.filter { it.width * it.height <= 640 * 480 }
        if (lowResPool.isNotEmpty()) {
            return lowResPool.minByOrNull { abs(it.width * it.height - 640 * 480) } ?: lowResPool.first()
        }
        return preferredPool.minByOrNull { it.width * it.height } ?: Size(640, 480)
    }

    private fun chooseFpsRange(
        ranges: Array<Range<Int>>,
        minFrameDurationNs: Long
    ): Pair<Range<Int>, Int> {
        val supports120HzSensor = minFrameDurationNs == 0L || minFrameDurationNs <= SENSOR_120_FPS_MIN_DURATION_LIMIT_NS
        val supports60HzSensor = minFrameDurationNs == 0L || minFrameDurationNs <= SENSOR_60_FPS_MIN_DURATION_LIMIT_NS

        if (supports120HzSensor) {
            // Highest fixed FPS >= 120 (e.g. [120, 120])
            ranges.filter { it.lower == it.upper && it.lower >= 120 }
                .maxByOrNull { it.upper }
                ?.let { return it to it.upper }
        }

        if (supports60HzSensor) {
            // Highest fixed FPS >= 60 (e.g. [60, 60] or [90, 90])
            ranges.filter { it.lower == it.upper && it.lower >= 60 }
                .maxByOrNull { it.upper }
                ?.let { return it to it.upper }

            // Fallback to variable range peaking at >= 60 FPS (prefer highest lower bound)
            ranges.filter { it.upper >= 60 }
                .sortedWith(compareByDescending<Range<Int>> { it.lower }.thenByDescending { it.upper })
                .firstOrNull()
                ?.let { return it to it.upper.coerceAtMost(120) }
        }

        // Fallback to fixed [30, 30]
        ranges.firstOrNull { it.lower == 30 && it.upper == 30 }?.let {
            return it to 30
        }
        // Any range supporting 30 FPS
        ranges.filter { it.upper >= 30 }
            .maxByOrNull { it.lower }
            ?.let { return it to 30 }

        val best = ranges.maxByOrNull { it.upper } ?: Range(30, 30)
        return best to best.upper.coerceIn(15, 120)
    }

    private fun chooseHighSpeedConfig(
        map: StreamConfigurationMap,
        yuvSizes: Array<Size>
    ): StreamConfig? {
        val hsSizes = try {
            map.highSpeedVideoSizes
        } catch (_: Exception) {
            return null
        } ?: return null

        val yuvSet = yuvSizes.toHashSet()
        // Pick smallest high-speed size >= 320x240 that is also supported by YUV_420_888
        val candidates = hsSizes
            .filter { it.width >= 320 && it.height >= 240 && it.width <= 1280 && it in yuvSet }
            .sortedBy { it.width * it.height }

        var bestConfig: StreamConfig? = null
        for (size in candidates) {
            val hsRanges = try {
                map.getHighSpeedVideoFpsRangesFor(size)
            } catch (_: Exception) {
                continue
            } ?: continue

            val fixed120 = hsRanges.filter { it.lower == it.upper && it.lower >= 120 }
                .maxByOrNull { it.upper }
            val fixed60 = hsRanges.filter { it.lower == it.upper && it.lower >= 60 }
                .maxByOrNull { it.upper }
            val variableHigh = hsRanges.filter { it.upper >= 60 }
                .sortedWith(compareByDescending<Range<Int>> { it.lower }.thenByDescending { it.upper })
                .firstOrNull()

            val chosenRange = fixed120 ?: fixed60 ?: variableHigh ?: continue
            val targetFps = chosenRange.upper.coerceIn(60, 120)
            val minDur = getEffectiveMinFrameDurationNs(map, size)
            val candidate = StreamConfig(
                size = size,
                fpsRange = chosenRange,
                targetFps = targetFps,
                minFrameDurationNs = minDur,
                highSpeed = true
            )

            if (bestConfig == null ||
                (candidate.fpsRange.lower == candidate.fpsRange.upper && bestConfig.fpsRange.lower != bestConfig.fpsRange.upper) ||
                candidate.targetFps > bestConfig.targetFps
            ) {
                bestConfig = candidate
            }
            // Prefer low-res fixed 120 or 60 FPS as soon as found
            if (bestConfig.fpsRange.lower == bestConfig.fpsRange.upper && bestConfig.targetFps >= 60 && size.width <= 640) {
                break
            }
        }
        return bestConfig
    }
}

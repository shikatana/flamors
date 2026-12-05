package com.flamors.rx

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import kotlin.math.abs

/**
 * Camera2 optical receiver controller with mandatory Night-Mode Lock:
 *  - Opens a 60 FPS (fallback to 30 FPS) `YUV_420_888` stream.
 *  - Disables Auto-Exposure (`CONTROL_AE_MODE_OFF`) and locks ISO (`SENSOR_SENSITIVITY`)
 *    and exposure time (`SENSOR_EXPOSURE_TIME`) to their minimum supported values so the
 *    night background stays pitch black and only the distant flashlight stands out.
 *  - Scans the full frame to detect and dynamically track the brightest active light source
 *    (re-centering each frame to compensate for hand shake and holding across dark bits).
 */
class NightVisionCameraController(
    context: Context,
    private val onLumaSample: (timestampNs: Long, measurement: BrightSpotTracker.TrackedRoiMeasurement, actualFps: Float) -> Unit,
    private val onTelemetryChanged: (CameraTelemetry) -> Unit,
    private val onError: (String) -> Unit
) {
    data class CameraTelemetry(
        val isStreaming: Boolean = false,
        val targetFps: Int = 60,
        val actualFps: Float = 0f,
        val resolutionWidth: Int = 0,
        val resolutionHeight: Int = 0,
        val sensorOrientation: Int = 90,
        val manualSensorSupported: Boolean = false,
        val lockedIso: Int = 0,
        val lockedExposureNs: Long = 0L,
        val minIso: Int = 0,
        val minExposureNs: Long = 0L,
        val exposureMultiplier: Int = 1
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

    // FPS meter state (accessed only on camera handler thread)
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

            val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            minIso = isoRange?.lower ?: 100
            maxIso = isoRange?.upper ?: minIso

            val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            minExposureNs = expRange?.lower ?: 100_000L
            maxExposureNs = expRange?.upper ?: 16_000_000L

            val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888) ?: arrayOf(Size(640, 480))
            activeStreamSize = chooseOptimalYuvSize(yuvSizes)

            val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
                ?: arrayOf(Range(30, 30))
            val minFrameDurationNs = map?.getOutputMinFrameDuration(ImageFormat.YUV_420_888, activeStreamSize) ?: 0L
            val (chosenRange, chosenFps) = chooseFpsRange(fpsRanges, minFrameDurationNs)
            activeFpsRange = chosenRange
            activeTargetFps = chosenFps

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

    /**
     * Adjusts the manual exposure multiplier relative to `minExposureNs` (`1` = strict minimum).
     * Exposure is always capped below the frame period so 60/30 FPS cadence is never slowed down.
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

        onTelemetryChanged(CameraTelemetry(isStreaming = false))
    }

    @Suppress("DEPRECATION")
    private fun createCaptureSession(camera: CameraDevice) {
        val readerSurface = imageReader?.surface ?: return
        val preview = previewSurface ?: return
        val handler = backgroundHandler ?: return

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

            val frameDurationNs = 1_000_000_000L / activeTargetFps.toLong()
            builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, activeFpsRange)
            builder.set(CaptureRequest.FLASH_MODE, CaptureRequest.FLASH_MODE_OFF)

            // Disable autofocus and lock focus to infinity for long-distance optical reception
            val minFocusDist = chars?.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            if (minFocusDist > 0f) {
                builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0.0f)
            }

            // Disable optical/video stabilization & noise reduction latency where possible
            builder.set(
                CaptureRequest.NOISE_REDUCTION_MODE,
                CaptureRequest.NOISE_REDUCTION_MODE_FAST
            )
            builder.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)

            var appliedIso = minIso
            var appliedExposureNs = minExposureNs

            if (manualSensorSupported) {
                // Night-Mode Lock: disable auto-exposure and pin ISO & exposure time to minimums
                builder.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)

                // Cap exposure time below 80% of frame duration so FPS never drops
                val maxAllowedForFps = (frameDurationNs * 4L) / 5L
                val desiredExposure = (minExposureNs * exposureMultiplier.toLong())
                    .coerceIn(minExposureNs, minOf(maxExposureNs, maxAllowedForFps))

                appliedIso = minIso
                appliedExposureNs = desiredExposure

                builder.set(CaptureRequest.SENSOR_SENSITIVITY, appliedIso)
                builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, appliedExposureNs)
                builder.set(CaptureRequest.SENSOR_FRAME_DURATION, frameDurationNs)
            } else {
                // Graceful fallback on devices without MANUAL_SENSOR capability
                builder.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                val compRange = chars?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
                if (compRange != null) {
                    builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, compRange.lower)
                }
            }

            session.setRepeatingRequest(builder.build(), null, handler)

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

    private fun updateMeasuredFps(timestampNs: Long) {
        if (fpsWindowStartNs == 0L) {
            fpsWindowStartNs = timestampNs
            fpsFrameCount = 0
            return
        }
        fpsFrameCount++
        val elapsedNs = timestampNs - fpsWindowStartNs
        if (elapsedNs >= 500_000_000L) {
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

    private fun chooseOptimalYuvSize(sizes: Array<Size>): Size {
        // Prefer 640x480 (fast 60 FPS processing & low memory bandwidth)
        val targetPixels = 640 * 480
        val candidates = sizes.filter { it.width >= 320 && it.height >= 240 && it.width <= 1280 }
        val pool = if (candidates.isNotEmpty()) candidates else sizes.toList()
        return pool.minByOrNull { abs(it.width * it.height - targetPixels) } ?: Size(640, 480)
    }

    private fun chooseFpsRange(
        ranges: Array<Range<Int>>,
        minFrameDurationNs: Long
    ): Pair<Range<Int>, Int> {
        val supports60HzSensor = minFrameDurationNs == 0L || minFrameDurationNs <= 17_500_000L

        if (supports60HzSensor) {
            // Prefer fixed [60, 60]
            ranges.firstOrNull { it.lower >= 60 && it.upper >= 60 }?.let {
                return it to 60
            }
            // Fallback to variable range peaking at 60 FPS (e.g. [30, 60])
            ranges.filter { it.upper >= 60 }
                .maxByOrNull { it.lower }
                ?.let { return it to 60 }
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
        return best to best.upper.coerceIn(15, 60)
    }
}

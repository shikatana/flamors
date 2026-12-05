package com.flamors.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import com.flamors.protocol.OpticalSignalDecoder
import com.flamors.rx.BrightSpotTracker
import com.flamors.ui.theme.AmberSignal
import com.flamors.ui.theme.BrightRedText
import com.flamors.ui.theme.CrimsonGlow
import com.flamors.ui.theme.DeepCrimson
import com.flamors.ui.theme.DimRedText
import com.flamors.ui.theme.ObsidianSurface
import com.flamors.ui.theme.ObsidianSurfaceElevated
import com.flamors.ui.theme.PitchBlack
import com.flamors.ui.theme.SoftRedText
import com.flamors.ui.theme.TacticalBorder
import com.flamors.ui.theme.TacticalRed
import kotlin.math.min

private val DecodedAccent = Color(0xFF66BB6A)

@Composable
fun RxScreen(
    rxState: RxUiState,
    onStartReceiver: (SurfaceTexture) -> Unit,
    onStopReceiver: () -> Unit,
    onRoiFractionChange: (Float) -> Unit,
    onExposureMultiplierChange: (Int) -> Unit,
    onResetDecoder: () -> Unit,
    onClearMessages: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            onStopReceiver()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (!hasCameraPermission) {
            CameraPermissionCard(
                onRequestPermission = { permissionLauncher.launch(Manifest.permission.CAMERA) }
            )
            return
        }

        // Camera2 Viewfinder + Targeting Reticle (ROI)
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1.25f)
                .clip(RoundedCornerShape(10.dp))
                .background(PitchBlack)
                .border(
                    width = 1.5.dp,
                    color = when (rxState.rxStatus) {
                        RxStatus.DECODED -> DecodedAccent
                        RxStatus.RECEIVING, RxStatus.CRC_ERROR -> AmberSignal
                        RxStatus.SYNCING -> CrimsonGlow
                        RxStatus.IDLE -> if (rxState.digitalState) CrimsonGlow else TacticalBorder
                    },
                    shape = RoundedCornerShape(10.dp)
                )
        ) {
            Camera2PreviewSurface(
                streamWidth = rxState.cameraTelemetry.resolutionWidth,
                streamHeight = rxState.cameraTelemetry.resolutionHeight,
                onSurfaceReady = onStartReceiver,
                onSurfaceDestroyed = onStopReceiver,
                modifier = Modifier.fillMaxSize()
            )

            AutoTrackOverlay(
                roiFraction = rxState.roiFraction,
                trackedCenterXNorm = rxState.trackedCenterXNorm,
                trackedCenterYNorm = rxState.trackedCenterYNorm,
                isSpotLocked = rxState.isSpotLocked,
                spotVisible = rxState.spotVisible,
                digitalState = rxState.digitalState,
                decoderState = rxState.decoderState,
                rxStatus = rxState.rxStatus,
                sensorOrientation = rxState.cameraTelemetry.sensorOrientation,
                streamWidth = rxState.cameraTelemetry.resolutionWidth,
                streamHeight = rxState.cameraTelemetry.resolutionHeight,
                modifier = Modifier.fillMaxSize()
            )

            // Top HUD telemetry bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.TopCenter)
                    .background(Color(0xAA000000))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                val tel = rxState.cameraTelemetry
                val expText = formatExposure(tel.lockedExposureNs)
                val lockLabel = if (tel.manualSensorSupported) {
                    "NIGHT LOCK · ISO ${tel.lockedIso} · $expText"
                } else {
                    "AE MIN FALLBACK"
                }
                Text(
                    text = lockLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = BrightRedText
                )
                val hsTag = if (tel.isHighSpeedSession) " HS" else ""
                Text(
                    text = "${"%.1f".format(tel.actualFps)}/${tel.targetFps} FPS$hsTag",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = if (tel.actualFps >= 55f) DecodedAccent else if (tel.actualFps >= 45f) CrimsonGlow else AmberSignal
                )
            }

            // Bottom HUD live status indicator & luma readout
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.BottomCenter)
                    .background(Color(0xC2000000))
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        RxLiveStatusBadge(
                            rxStatus = rxState.rxStatus,
                            decoderState = rxState.decoderState
                        )
                        Text(
                            text = if (rxState.isSpotLocked) "TRACK LOCK" else "SCAN FRAME",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (rxState.isSpotLocked) FontWeight.Bold else FontWeight.Normal,
                            color = if (rxState.isSpotLocked) CrimsonGlow else DimRedText
                        )
                    }
                    Text(
                        text = "Y:${"%.1f".format(rxState.meanLuma)}  PK:${rxState.peakLuma}  Δ:${"%.1f".format(rxState.contrast)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = DimRedText
                    )
                }

                if (rxState.decoderState != OpticalSignalDecoder.State.SEARCHING_SYNC) {
                    LinearProgressIndicator(
                        progress = { rxState.frameProgress.coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(4.dp)
                            .clip(RoundedCornerShape(2.dp)),
                        color = AmberSignal,
                        trackColor = ObsidianSurfaceElevated
                    )
                }
            }
        }

        rxState.errorMessage?.let { error ->
            Surface(
                color = ObsidianSurface,
                shape = RoundedCornerShape(8.dp),
                border = BorderStroke(1.dp, AmberSignal),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    text = "CAMERA2: $error",
                    style = MaterialTheme.typography.labelMedium,
                    color = AmberSignal,
                    modifier = Modifier.padding(10.dp)
                )
            }
        }

        // Decoded Messages Feed (placed directly below viewfinder so decoded text is always visible)
        Surface(
            color = ObsidianSurface,
            shape = RoundedCornerShape(10.dp),
            border = BorderStroke(
                1.dp,
                if (rxState.rxStatus == RxStatus.DECODED) DecodedAccent else TacticalBorder
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "DECODED MESSAGES (${rxState.receivedMessages.size})",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (rxState.receivedMessages.isNotEmpty()) BrightRedText else DimRedText
                    )
                    if (rxState.receivedMessages.isNotEmpty()) {
                        IconButton(
                            onClick = onClearMessages,
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.DeleteOutline,
                                contentDescription = "Clear decoded messages",
                                tint = DimRedText,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }

                if (rxState.receivedMessages.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(PitchBlack, RoundedCornerShape(6.dp))
                            .border(1.dp, Color(0xFF240909), RoundedCornerShape(6.dp))
                            .padding(14.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Point camera at distant flashlight anywhere in view.\nAuto-track locks onto light · Auto-baud decodes CRC-8 text.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = DimRedText
                        )
                    }
                } else {
                    rxState.receivedMessages.forEach { msg ->
                        val msgBps = if (msg.detectedBitDurationMs > 0f) {
                            1000f / msg.detectedBitDurationMs
                        } else {
                            0f
                        }
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(PitchBlack, RoundedCornerShape(6.dp))
                                .border(1.dp, TacticalBorder, RoundedCornerShape(6.dp))
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "${msg.timeLabel} · ${msg.byteLength}B · ${"%.1f".format(msgBps)} bps · CRC ${msg.crcHex} OK",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TacticalRed
                                )
                                IconButton(
                                    onClick = { clipboard.setText(AnnotatedString(msg.text)) },
                                    modifier = Modifier.size(24.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.ContentCopy,
                                        contentDescription = "Copy message",
                                        tint = DimRedText,
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                            }
                            Text(
                                text = msg.text.ifEmpty { "<EMPTY PAYLOAD>" },
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = FontWeight.SemiBold,
                                color = BrightRedText
                            )
                        }
                    }
                }
            }
        }

        // Real-time ROI Luma vs Adaptive Threshold Oscilloscope
        Surface(
            color = ObsidianSurface,
            shape = RoundedCornerShape(10.dp),
            border = BorderStroke(1.dp, TacticalBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "ROI LUMA SCOPE · THR ${"%.1f".format(rxState.threshold)}",
                        style = MaterialTheme.typography.labelMedium,
                        color = DimRedText
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "CRC:${rxState.crcErrorCount}  MAN:${rxState.manchesterErrorCount}",
                            style = MaterialTheme.typography.labelSmall,
                            color = DimRedText
                        )
                        IconButton(
                            onClick = onResetDecoder,
                            modifier = Modifier.size(28.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = "Reset decoder",
                                tint = SoftRedText,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }

                LumaOscilloscope(
                    samples = rxState.waveform,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(74.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(PitchBlack)
                        .border(1.dp, Color(0xFF280A0A), RoundedCornerShape(6.dp))
                )

                // Compact RX debug telemetry line: actual FPS, detected bitDurationMs, last failure reason, raw bit count
                val fpsLabel = "${"%.1f".format(rxState.cameraTelemetry.actualFps)}"
                val bitMsLabel = rxState.detectedBitDurationMs?.let { "${"%.0f".format(it)}ms" }
                    ?: "~${"%.0f".format(rxState.estimatedBitDurationMs)}ms"
                val failLabel = rxState.lastFailureReason.name
                val failColor = if (rxState.lastFailureReason == OpticalSignalDecoder.FailureReason.NONE) {
                    DimRedText
                } else {
                    AmberSignal
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(PitchBlack, RoundedCornerShape(4.dp))
                        .border(1.dp, Color(0xFF240909), RoundedCornerShape(4.dp))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "FPS:$fpsLabel · BIT:$bitMsLabel · BITS:${rxState.lastRawBitCount}",
                        style = MaterialTheme.typography.labelSmall,
                        color = SoftRedText
                    )
                    Text(
                        text = "ERR:$failLabel",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = if (rxState.lastFailureReason != OpticalSignalDecoder.FailureReason.NONE) {
                            FontWeight.Bold
                        } else {
                            FontWeight.Normal
                        },
                        color = failColor
                    )
                }
            }
        }

        // RX Auto-Baud Readout & Optical Controls (Reticle ROI Size, Night-Lock Exposure Trim)
        Surface(
            color = ObsidianSurface,
            shape = RoundedCornerShape(10.dp),
            border = BorderStroke(1.dp, TacticalBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("AUTO-BAUD RX", style = MaterialTheme.typography.labelMedium, color = DimRedText)
                    val detectedMs = rxState.detectedBitDurationMs
                    val detectedBps = rxState.detectedBps
                    val baudText = if (detectedMs != null && detectedBps != null) {
                        "${"%.1f".format(detectedBps)} bps (${"%.0f".format(detectedMs)} ms/bit)"
                    } else {
                        "SCANNING · 4–20 bps (50–250 ms)"
                    }
                    Text(
                        text = baudText,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (detectedBps != null) BrightRedText else SoftRedText
                    )
                }

                // ROI Size Selector
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "ROI",
                        style = MaterialTheme.typography.labelSmall,
                        color = DimRedText,
                        modifier = Modifier.width(34.dp)
                    )
                    listOf(
                        "TIGHT 6%" to 0.06f,
                        "STD 10%" to 0.10f,
                        "WIDE 16%" to 0.16f
                    ).forEach { (label, frac) ->
                        val selected = kotlin.math.abs(rxState.roiFraction - frac) < 0.015f
                        SelectablePill(
                            label = label,
                            selected = selected,
                            onClick = { onRoiFractionChange(frac) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                // Exposure Multiplier Selector (defaults to strict 1x MIN)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = "EXP",
                        style = MaterialTheme.typography.labelSmall,
                        color = DimRedText,
                        modifier = Modifier.width(34.dp)
                    )
                    listOf(
                        "MIN 1x" to 1,
                        "4x" to 4,
                        "16x" to 16
                    ).forEach { (label, mult) ->
                        val selected = rxState.cameraTelemetry.exposureMultiplier == mult
                        SelectablePill(
                            label = label,
                            selected = selected,
                            onClick = { onExposureMultiplierChange(mult) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun RxLiveStatusBadge(
    rxStatus: RxStatus,
    decoderState: OpticalSignalDecoder.State
) {
    val (label, accentColor) = when (rxStatus) {
        RxStatus.IDLE -> "IDLE" to DimRedText
        RxStatus.SYNCING -> "SYNCING" to CrimsonGlow
        RxStatus.RECEIVING -> {
            val phase = when (decoderState) {
                OpticalSignalDecoder.State.RECEIVING_LENGTH -> "RECEIVING · LEN"
                OpticalSignalDecoder.State.RECEIVING_PAYLOAD -> "RECEIVING · DATA"
                OpticalSignalDecoder.State.RECEIVING_CRC -> "RECEIVING · CRC"
                OpticalSignalDecoder.State.SEARCHING_SYNC -> "RECEIVING"
            }
            phase to AmberSignal
        }
        RxStatus.DECODED -> "DECODED" to DecodedAccent
        RxStatus.CRC_ERROR -> "CRC ERROR" to AmberSignal
    }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .background(ObsidianSurface, RoundedCornerShape(4.dp))
            .border(1.dp, accentColor.copy(alpha = 0.75f), RoundedCornerShape(4.dp))
            .padding(horizontal = 7.dp, vertical = 2.dp)
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(accentColor)
        )
        Spacer(modifier = Modifier.width(5.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = accentColor
        )
    }
}

@Composable
private fun Camera2PreviewSurface(
    streamWidth: Int,
    streamHeight: Int,
    onSurfaceReady: (SurfaceTexture) -> Unit,
    onSurfaceDestroyed: () -> Unit,
    modifier: Modifier = Modifier
) {
    AndroidView(
        factory = { ctx ->
            TextureView(ctx).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(
                        surface: SurfaceTexture,
                        width: Int,
                        height: Int
                    ) {
                        applyCenterCropTransform(this@apply, width, height, streamWidth, streamHeight)
                        onSurfaceReady(surface)
                    }

                    override fun onSurfaceTextureSizeChanged(
                        surface: SurfaceTexture,
                        width: Int,
                        height: Int
                    ) {
                        applyCenterCropTransform(this@apply, width, height, streamWidth, streamHeight)
                    }

                    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                        onSurfaceDestroyed()
                        return true
                    }

                    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                }
            }
        },
        update = { view ->
            if (view.width > 0 && view.height > 0 && streamWidth > 0 && streamHeight > 0) {
                applyCenterCropTransform(view, view.width, view.height, streamWidth, streamHeight)
            }
        },
        modifier = modifier
    )
}

/**
 * Center-crops the Camera2 preview inside [textureView] with uniform scaling so the
 * centered square ROI drawn on screen aligns 1:1 with [com.flamors.rx.RoiLumaExtractor].
 */
private fun applyCenterCropTransform(
    textureView: TextureView,
    viewWidth: Int,
    viewHeight: Int,
    streamWidth: Int,
    streamHeight: Int
) {
    if (viewWidth <= 0 || viewHeight <= 0 || streamWidth <= 0 || streamHeight <= 0) return
    // Portrait display receives rotated sensor frames (short side horizontal, long side vertical)
    val bufferPortraitW = min(streamWidth, streamHeight).toFloat()
    val bufferPortraitH = maxOf(streamWidth, streamHeight).toFloat()

    val viewW = viewWidth.toFloat()
    val viewH = viewHeight.toFloat()

    val scaleX: Float
    val scaleY: Float
    val bufferAspect = bufferPortraitW / bufferPortraitH
    val viewAspect = viewW / viewH

    if (viewAspect > bufferAspect) {
        // View is wider than portrait buffer: fill width, expand height proportionally
        scaleX = 1f
        scaleY = viewAspect / bufferAspect
    } else {
        scaleX = bufferAspect / viewAspect
        scaleY = 1f
    }

    val matrix = Matrix()
    matrix.setScale(scaleX, scaleY, viewW / 2f, viewH / 2f)
    textureView.setTransform(matrix)
}

@Composable
private fun AutoTrackOverlay(
    roiFraction: Float,
    trackedCenterXNorm: Float,
    trackedCenterYNorm: Float,
    isSpotLocked: Boolean,
    spotVisible: Boolean,
    digitalState: Boolean,
    decoderState: OpticalSignalDecoder.State,
    rxStatus: RxStatus,
    sensorOrientation: Int,
    streamWidth: Int,
    streamHeight: Int,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        if (!isSpotLocked) {
            // Subtle dashed full-frame scan boundary indicating any light in view will auto-lock
            val inset = 14.dp.toPx()
            val topInset = 32.dp.toPx()
            val bottomInset = 36.dp.toPx()
            val scanW = (size.width - inset * 2f).coerceAtLeast(0f)
            val scanH = (size.height - topInset - bottomInset).coerceAtLeast(0f)
            drawRect(
                color = TacticalRed.copy(alpha = 0.35f),
                topLeft = Offset(inset, topInset),
                size = androidx.compose.ui.geometry.Size(scanW, scanH),
                style = Stroke(
                    width = 1.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(12f, 10f), 0f)
                )
            )
            return@Canvas
        }

        val mapped = BrightSpotTracker.mapSensorNormToPreview(
            normX = trackedCenterXNorm,
            normY = trackedCenterYNorm,
            sensorOrientation = sensorOrientation,
            streamWidth = streamWidth,
            streamHeight = streamHeight,
            viewWidth = size.width,
            viewHeight = size.height,
            roiFraction = roiFraction
        )

        val roiSide = mapped.boxSize.coerceAtLeast(26.dp.toPx())
        val half = roiSide / 2f
        val cx = mapped.centerX.coerceIn(half, (size.width - half).coerceAtLeast(half))
        val cy = mapped.centerY.coerceIn(half, (size.height - half).coerceAtLeast(half))

        val boxColor = when {
            rxStatus == RxStatus.DECODED -> DecodedAccent
            decoderState != OpticalSignalDecoder.State.SEARCHING_SYNC -> AmberSignal
            digitalState || spotVisible -> CrimsonGlow
            else -> TacticalRed
        }

        // Subtle highlight fill when optical signal is HIGH
        if (digitalState || spotVisible) {
            drawRect(
                color = boxColor.copy(alpha = 0.16f),
                topLeft = Offset(cx - half, cy - half),
                size = androidx.compose.ui.geometry.Size(roiSide, roiSide)
            )
        }

        // Full thin tracking box outline
        drawRect(
            color = boxColor.copy(alpha = 0.45f),
            topLeft = Offset(cx - half, cy - half),
            size = androidx.compose.ui.geometry.Size(roiSide, roiSide),
            style = Stroke(width = 1.dp.toPx())
        )

        // Corner brackets framing the dynamically tracked light source
        val corner = (roiSide * 0.32f).coerceAtLeast(8.dp.toPx())
        val bracketStroke = 2.2.dp.toPx()

        // Top-left
        drawLine(boxColor, Offset(cx - half, cy - half), Offset(cx - half + corner, cy - half), bracketStroke)
        drawLine(boxColor, Offset(cx - half, cy - half), Offset(cx - half, cy - half + corner), bracketStroke)
        // Top-right
        drawLine(boxColor, Offset(cx + half, cy - half), Offset(cx + half - corner, cy - half), bracketStroke)
        drawLine(boxColor, Offset(cx + half, cy - half), Offset(cx + half, cy - half + corner), bracketStroke)
        // Bottom-left
        drawLine(boxColor, Offset(cx - half, cy + half), Offset(cx - half + corner, cy + half), bracketStroke)
        drawLine(boxColor, Offset(cx - half, cy + half), Offset(cx - half, cy + half - corner), bracketStroke)
        // Bottom-right
        drawLine(boxColor, Offset(cx + half, cy + half), Offset(cx + half - corner, cy + half), bracketStroke)
        drawLine(boxColor, Offset(cx + half, cy + half), Offset(cx + half, cy + half - corner), bracketStroke)

        // Small outer crosshair ticks around the locked box
        val tickGap = half + 3.dp.toPx()
        val tickLen = 6.dp.toPx()
        val tickStroke = 1.2.dp.toPx()
        drawLine(boxColor.copy(alpha = 0.8f), Offset(cx - tickGap - tickLen, cy), Offset(cx - tickGap, cy), tickStroke)
        drawLine(boxColor.copy(alpha = 0.8f), Offset(cx + tickGap, cy), Offset(cx + tickGap + tickLen, cy), tickStroke)
        drawLine(boxColor.copy(alpha = 0.8f), Offset(cx, cy - tickGap - tickLen), Offset(cx, cy - tickGap), tickStroke)
        drawLine(boxColor.copy(alpha = 0.8f), Offset(cx, cy + tickGap), Offset(cx, cy + tickGap + tickLen), tickStroke)

        // Center lock dot
        drawCircle(
            color = boxColor,
            radius = 2.dp.toPx(),
            center = Offset(cx, cy)
        )
    }
}

@Composable
private fun LumaOscilloscope(
    samples: List<WaveformPoint>,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val pad = 4.dp.toPx()
        val usableH = (h - pad * 2f).coerceAtLeast(1f)

        // Subtle horizontal graticule lines
        for (i in 1..3) {
            val y = pad + usableH * (i / 4f)
            drawLine(
                color = Color(0xFF220808),
                start = Offset(0f, y),
                end = Offset(w, y),
                strokeWidth = 1f
            )
        }

        if (samples.size < 2) return@Canvas

        val maxScale = maxOf(
            32f,
            samples.maxOf { maxOf(it.luma, it.threshold) } * 1.15f
        ).coerceAtMost(255f)

        val stepX = w / (samples.size - 1).toFloat()
        val lumaPath = Path()
        val thresholdPath = Path()

        samples.forEachIndexed { idx, pt ->
            val x = idx * stepX
            val lumaY = pad + usableH * (1f - (pt.luma / maxScale).coerceIn(0f, 1f))
            val thrY = pad + usableH * (1f - (pt.threshold / maxScale).coerceIn(0f, 1f))

            if (pt.digitalState) {
                drawRect(
                    color = CrimsonGlow.copy(alpha = 0.12f),
                    topLeft = Offset(x, 0f),
                    size = androidx.compose.ui.geometry.Size(stepX + 1f, h)
                )
            }

            if (idx == 0) {
                lumaPath.moveTo(x, lumaY)
                thresholdPath.moveTo(x, thrY)
            } else {
                lumaPath.lineTo(x, lumaY)
                thresholdPath.lineTo(x, thrY)
            }
        }

        // Adaptive threshold trace (dashed amber-red)
        drawPath(
            path = thresholdPath,
            color = AmberSignal.copy(alpha = 0.7f),
            style = Stroke(
                width = 1.2.dp.toPx(),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f), 0f)
            )
        )

        // Live ROI luma trace (crimson)
        drawPath(
            path = lumaPath,
            color = CrimsonGlow,
            style = Stroke(width = 2.dp.toPx())
        )
    }
}

@Composable
private fun SelectablePill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.height(32.dp),
        shape = RoundedCornerShape(6.dp),
        border = BorderStroke(1.dp, if (selected) CrimsonGlow else TacticalBorder),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = if (selected) DeepCrimson else ObsidianSurfaceElevated,
            contentColor = if (selected) BrightRedText else DimRedText
        ),
        contentPadding = PaddingValues(0.dp)
    ) {
        Text(text = label, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun CameraPermissionCard(onRequestPermission: () -> Unit) {
    Surface(
        color = ObsidianSurface,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, TacticalBorder),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = Icons.Default.Videocam,
                contentDescription = null,
                tint = CrimsonGlow,
                modifier = Modifier.size(40.dp)
            )
            Text(
                text = "CAMERA2 PERMISSION REQUIRED",
                style = MaterialTheme.typography.titleSmall,
                color = BrightRedText
            )
            Text(
                text = "Optical RX requires Camera2 access to lock night-vision ISO/exposure and decode distant flashlight pulses.",
                style = MaterialTheme.typography.bodyMedium,
                color = DimRedText
            )
            Button(
                onClick = onRequestPermission,
                colors = ButtonDefaults.buttonColors(
                    containerColor = TacticalRed,
                    contentColor = BrightRedText
                )
            ) {
                Text("GRANT CAMERA ACCESS", style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

private fun formatExposure(exposureNs: Long): String {
    if (exposureNs <= 0L) return "--"
    val us = exposureNs / 1_000L
    return if (us >= 1_000L) {
        "${"%.1f".format(us / 1000f)}ms"
    } else {
        "${us}µs"
    }
}

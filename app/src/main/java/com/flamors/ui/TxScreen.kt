package com.flamors.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.flamors.protocol.OpticalSignalDecoder
import com.flamors.protocol.PacketFramer
import com.flamors.tx.FlashlightTransmitter
import com.flamors.tx.TxLoopEngine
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
import kotlin.math.roundToInt

@Composable
fun TxScreen(
    messageInput: String,
    bitDurationMs: Int,
    repeatLoop: Boolean,
    txState: FlashlightTransmitter.TxState,
    sentHistory: List<SentMessage>,
    onMessageChange: (String) -> Unit,
    onBitDurationChange: (Int) -> Unit,
    onRepeatLoopChange: (Boolean) -> Unit,
    onTransmit: () -> Unit,
    onAbort: () -> Unit,
    modifier: Modifier = Modifier
) {
    val utf8ByteCount = remember(messageInput) { messageInput.toByteArray(Charsets.UTF_8).size }
    val previewPacket = remember(messageInput) {
        if (utf8ByteCount <= PacketFramer.MAX_PAYLOAD_BYTES) {
            PacketFramer.encodeMessage(messageInput)
        } else {
            null
        }
    }
    val bps = 1000f / bitDurationMs.toFloat()
    val estDurationSec = (previewPacket?.estimatedDurationMs(bitDurationMs) ?: 0L) / 1000f

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Live Optical Beacon Status Card
        Surface(
            color = ObsidianSurface,
            shape = RoundedCornerShape(10.dp),
            border = BorderStroke(1.dp, if (txState.torchOn) CrimsonGlow else TacticalBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(38.dp)
                                .clip(CircleShape)
                                .background(if (txState.torchOn) CrimsonGlow else ObsidianSurfaceElevated)
                                .border(
                                    1.5.dp,
                                    if (txState.torchOn) BrightRedText else TacticalBorder,
                                    CircleShape
                                ),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = if (txState.torchOn) Icons.Default.FlashOn else Icons.Default.FlashOff,
                                contentDescription = "Torch state",
                                tint = if (txState.torchOn) PitchBlack else DimRedText,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = "OPTICAL TX · ${txState.currentPhase}",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (txState.isTransmitting) CrimsonGlow else SoftRedText
                                )
                                if (txState.isTransmitting && txState.isLooping) {
                                    Text(
                                        text = "LOOP #${txState.currentCycle}",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = AmberSignal,
                                        modifier = Modifier
                                            .background(ObsidianSurfaceElevated, RoundedCornerShape(4.dp))
                                            .border(1.dp, AmberSignal.copy(alpha = 0.75f), RoundedCornerShape(4.dp))
                                            .padding(horizontal = 5.dp, vertical = 1.dp)
                                    )
                                }
                            }
                            Text(
                                text = when {
                                    txState.isTransmitting && txState.isLooping && txState.currentPhase == "PAUSE" ->
                                        "INTER-FRAME PAUSE (${TxLoopEngine.DEFAULT_INTER_FRAME_PAUSE_MS}ms) · SENT ${txState.completedCycles}"
                                    txState.isTransmitting && txState.isLooping ->
                                        "SENT ${txState.completedCycles} · CHIP ${txState.currentHalfBit}/${txState.totalHalfBits} · ±${txState.maxJitterUs}µs"
                                    txState.isTransmitting ->
                                        "CHIP ${txState.currentHalfBit}/${txState.totalHalfBits} · JITTER ±${txState.maxJitterUs}µs"
                                    !txState.hasFlashHardware ->
                                        "NO TORCH HARDWARE DETECTED"
                                    txState.completedCycles > 1 ->
                                        "LOOP STOPPED · ${txState.completedCycles} CYCLES SENT"
                                    else ->
                                        "TORCH STANDBY · MANCHESTER G.E. THOMAS"
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = DimRedText
                            )
                        }
                    }

                    Text(
                        text = if (txState.torchOn) "HIGH" else "LOW",
                        style = MaterialTheme.typography.titleSmall,
                        color = if (txState.torchOn) CrimsonGlow else DimRedText
                    )
                }

                LinearProgressIndicator(
                    progress = { txState.progress.coerceIn(0f, 1f) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(6.dp)
                        .clip(RoundedCornerShape(3.dp)),
                    color = CrimsonGlow,
                    trackColor = ObsidianSurfaceElevated
                )

                txState.lastError?.let { error ->
                    Text(
                        text = "ERR: $error",
                        style = MaterialTheme.typography.labelMedium,
                        color = AmberSignal
                    )
                }
            }
        }

        // Message Composer
        Surface(
            color = ObsidianSurface,
            shape = RoundedCornerShape(10.dp),
            border = BorderStroke(1.dp, TacticalBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "PAYLOAD (UTF-8)",
                        style = MaterialTheme.typography.labelMedium,
                        color = DimRedText
                    )
                    Text(
                        text = "$utf8ByteCount / ${PacketFramer.MAX_PAYLOAD_BYTES} B",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (utf8ByteCount > 230) AmberSignal else SoftRedText
                    )
                }

                OutlinedTextField(
                    value = messageInput,
                    onValueChange = onMessageChange,
                    enabled = !txState.isTransmitting,
                    placeholder = {
                        Text(
                            text = "Enter night optical message...",
                            color = DimRedText
                        )
                    },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = CrimsonGlow,
                        unfocusedBorderColor = TacticalBorder,
                        focusedTextColor = BrightRedText,
                        unfocusedTextColor = SoftRedText,
                        cursorColor = CrimsonGlow,
                        focusedContainerColor = PitchBlack,
                        unfocusedContainerColor = PitchBlack
                    )
                )

                // Quick tactical presets
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf("SOS", "OK", "READY", "PING 1").forEach { preset ->
                        OutlinedButton(
                            onClick = { onMessageChange(preset) },
                            enabled = !txState.isTransmitting,
                            border = BorderStroke(1.dp, TacticalBorder),
                            colors = ButtonDefaults.outlinedButtonColors(
                                containerColor = ObsidianSurfaceElevated,
                                contentColor = SoftRedText
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(34.dp),
                            contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)
                        ) {
                            Text(text = preset, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }

        // Bit Timing & Modulation Controls
        Surface(
            color = ObsidianSurface,
            shape = RoundedCornerShape(10.dp),
            border = BorderStroke(1.dp, TacticalBorder),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = "BIT DURATION",
                        style = MaterialTheme.typography.labelMedium,
                        color = DimRedText
                    )
                    Text(
                        text = "${bitDurationMs} ms/bit · ${"%.1f".format(bps)} bps",
                        style = MaterialTheme.typography.titleSmall,
                        color = BrightRedText
                    )
                }

                Slider(
                    value = bitDurationMs.toFloat(),
                    onValueChange = { raw ->
                        val snapped = ((raw / 10f).roundToInt() * 10).coerceIn(
                            OpticalSignalDecoder.MIN_BIT_DURATION_MS,
                            OpticalSignalDecoder.MAX_BIT_DURATION_MS
                        )
                        onBitDurationChange(snapped)
                    },
                    enabled = !txState.isTransmitting,
                    valueRange = OpticalSignalDecoder.MIN_BIT_DURATION_MS.toFloat()..
                        OpticalSignalDecoder.MAX_BIT_DURATION_MS.toFloat(),
                    steps = 19,
                    colors = SliderDefaults.colors(
                        thumbColor = CrimsonGlow,
                        activeTrackColor = TacticalRed,
                        inactiveTrackColor = ObsidianSurfaceElevated
                    )
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("50ms (20 bps)", style = MaterialTheme.typography.labelSmall, color = DimRedText)
                    Text("100ms (10 bps)", style = MaterialTheme.typography.labelSmall, color = DimRedText)
                    Text("250ms (4 bps)", style = MaterialTheme.typography.labelSmall, color = DimRedText)
                }

                // Continuous Repeat / Loop Toggle
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp)
                        .background(PitchBlack, RoundedCornerShape(8.dp))
                        .border(
                            width = 1.dp,
                            color = if (repeatLoop) CrimsonGlow.copy(alpha = 0.7f) else Color(0xFF280A0A),
                            shape = RoundedCornerShape(8.dp)
                        )
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Repeat,
                            contentDescription = "Repeat loop",
                            tint = if (repeatLoop) CrimsonGlow else DimRedText,
                            modifier = Modifier.size(18.dp)
                        )
                        Column {
                            Text(
                                text = "REPEAT / LOOP",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (repeatLoop) BrightRedText else SoftRedText
                            )
                            Text(
                                text = "Continuous beacon · ${TxLoopEngine.DEFAULT_INTER_FRAME_PAUSE_MS}ms dark pause",
                                style = MaterialTheme.typography.labelSmall,
                                color = DimRedText
                            )
                        }
                    }
                    Switch(
                        checked = repeatLoop,
                        onCheckedChange = onRepeatLoopChange,
                        enabled = !txState.isTransmitting,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = BrightRedText,
                            checkedTrackColor = DeepCrimson,
                            checkedBorderColor = CrimsonGlow,
                            uncheckedThumbColor = DimRedText,
                            uncheckedTrackColor = ObsidianSurfaceElevated,
                            uncheckedBorderColor = TacticalBorder
                        )
                    )
                }
            }
        }

        // Packet Frame Inspector
        previewPacket?.let { packet ->
            Surface(
                color = ObsidianSurface,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, TacticalBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "FRAME STRUCTURE",
                            style = MaterialTheme.typography.labelMedium,
                            color = DimRedText
                        )
                        Text(
                            text = "${packet.totalLogicalBits} bits · ~${"%.1f".format(estDurationSec)}s",
                            style = MaterialTheme.typography.labelMedium,
                            color = SoftRedText
                        )
                    }
                    Text(
                        text = packet.hexSummary(),
                        style = MaterialTheme.typography.bodyMedium,
                        color = BrightRedText
                    )
                    Text(
                        text = "[PRE 10101010] + [SFD 01111110] + [LEN 1B] + [UTF-8] + [CRC-8]",
                        style = MaterialTheme.typography.labelSmall,
                        color = DimRedText
                    )
                }
            }
        }

        // Transmit / Abort Primary Action
        Button(
            onClick = { if (txState.isTransmitting) onAbort() else onTransmit() },
            enabled = txState.isTransmitting || (messageInput.isNotEmpty() && txState.hasFlashHardware),
            modifier = Modifier
                .fillMaxWidth()
                .height(56.dp),
            shape = RoundedCornerShape(10.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (txState.isTransmitting) DeepCrimson else TacticalRed,
                contentColor = BrightRedText,
                disabledContainerColor = ObsidianSurfaceElevated,
                disabledContentColor = DimRedText
            ),
            border = BorderStroke(1.dp, if (txState.isTransmitting) AmberSignal else CrimsonGlow)
        ) {
            Icon(
                imageVector = when {
                    txState.isTransmitting -> Icons.Default.Stop
                    repeatLoop -> Icons.Default.Repeat
                    else -> Icons.AutoMirrored.Filled.Send
                },
                contentDescription = null,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = when {
                    txState.isTransmitting && txState.isLooping ->
                        "STOP LOOP (${txState.completedCycles} SENT)"
                    txState.isTransmitting ->
                        "ABORT TRANSMISSION"
                    repeatLoop ->
                        "START LOOP TRANSMISSION"
                    else ->
                        "TRANSMIT FLASHLIGHT SIGNAL"
                },
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold
            )
        }

        // Sent History
        if (sentHistory.isNotEmpty()) {
            Surface(
                color = ObsidianSurface,
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, TacticalBorder),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "TRANSMISSION LOG (${sentHistory.size})",
                        style = MaterialTheme.typography.labelMedium,
                        color = DimRedText
                    )
                    sentHistory.forEach { item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(PitchBlack, RoundedCornerShape(6.dp))
                                .border(1.dp, Color(0xFF240909), RoundedCornerShape(6.dp))
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = item.text,
                                style = MaterialTheme.typography.bodyMedium,
                                color = BrightRedText,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = buildString {
                                    append(item.timeLabel)
                                    append(" · ")
                                    append(item.bitDurationMs)
                                    append("ms")
                                    if (item.cycleCount > 1) {
                                        append(" · ×")
                                        append(item.cycleCount)
                                    }
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = DimRedText
                            )
                        }
                    }
                }
            }
        }
    }
}

package com.flamors.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.flamors.ui.theme.BrightRedText
import com.flamors.ui.theme.CrimsonGlow
import com.flamors.ui.theme.DeepCrimson
import com.flamors.ui.theme.DimRedText
import com.flamors.ui.theme.ObsidianSurface
import com.flamors.ui.theme.PitchBlack
import com.flamors.ui.theme.TacticalBorder

@Composable
fun FlamorsApp(viewModel: MainViewModel = viewModel()) {
    val activeMode by viewModel.activeMode.collectAsState()
    val bitDurationMs by viewModel.bitDurationMs.collectAsState()
    val txMessageInput by viewModel.txMessageInput.collectAsState()
    val repeatLoop by viewModel.repeatLoop.collectAsState()
    val txState by viewModel.txState.collectAsState()
    val sentHistory by viewModel.sentHistory.collectAsState()
    val rxState by viewModel.rxState.collectAsState()

    Scaffold(
        containerColor = PitchBlack,
        topBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(PitchBlack)
                    .statusBarsPadding()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column {
                        Text(
                            text = "FLAMORS",
                            style = MaterialTheme.typography.titleLarge,
                            color = CrimsonGlow
                        )
                        Text(
                            text = "OFFLINE OPTICAL LINK · MANCHESTER/CRC-8",
                            style = MaterialTheme.typography.labelSmall,
                            color = DimRedText
                        )
                    }
                    val rateLabel = when (activeMode) {
                        AppMode.TX -> "${bitDurationMs}ms"
                        AppMode.RX -> rxState.detectedBps?.let { bps ->
                            "AUTO · ${"%.1f".format(bps)} bps"
                        } ?: "AUTO BPS"
                    }
                    Text(
                        text = rateLabel,
                        style = MaterialTheme.typography.labelMedium,
                        color = BrightRedText
                    )
                }

                // Night-vision TX / RX Mode Switcher
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    ModeButton(
                        title = "TRANSMIT (TX)",
                        icon = Icons.Default.FlashOn,
                        selected = activeMode == AppMode.TX,
                        onClick = { viewModel.selectMode(AppMode.TX) },
                        modifier = Modifier.weight(1f)
                    )
                    ModeButton(
                        title = "RECEIVE (RX)",
                        icon = Icons.Default.MyLocation,
                        selected = activeMode == AppMode.RX,
                        onClick = { viewModel.selectMode(AppMode.RX) },
                        modifier = Modifier.weight(1f)
                    )
                }

                HorizontalDivider(color = TacticalBorder, thickness = 1.dp)
            }
        }
    ) { innerPadding ->
        when (activeMode) {
            AppMode.TX -> TxScreen(
                messageInput = txMessageInput,
                bitDurationMs = bitDurationMs,
                repeatLoop = repeatLoop,
                txState = txState,
                sentHistory = sentHistory,
                onMessageChange = viewModel::updateTxMessage,
                onBitDurationChange = viewModel::updateBitDurationMs,
                onRepeatLoopChange = viewModel::setRepeatLoop,
                onTransmit = viewModel::startTransmission,
                onAbort = viewModel::abortTransmission,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            )

            AppMode.RX -> RxScreen(
                rxState = rxState,
                onStartReceiver = viewModel::startReceiver,
                onStopReceiver = viewModel::stopReceiver,
                onRoiFractionChange = viewModel::setRoiFraction,
                onExposureMultiplierChange = viewModel::setExposureMultiplier,
                onResetDecoder = viewModel::resetDecoder,
                onClearMessages = viewModel::clearReceivedMessages,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            )
        }
    }
}

@Composable
private fun ModeButton(
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    OutlinedButton(
        onClick = onClick,
        modifier = modifier.height(44.dp),
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, if (selected) CrimsonGlow else TacticalBorder),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = if (selected) DeepCrimson else ObsidianSurface,
            contentColor = if (selected) BrightRedText else DimRedText
        ),
        contentPadding = PaddingValues(horizontal = 10.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(16.dp)
        )
        Spacer(modifier = Modifier.width(6.dp))
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium
        )
    }
}

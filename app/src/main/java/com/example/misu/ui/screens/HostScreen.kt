package com.example.misu.ui.screens

import android.graphics.Bitmap
import android.graphics.Color as AndroidColor
import androidx.core.graphics.createBitmap
import java.util.Locale
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AudioFile
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.PersonRemove
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.misu.model.ConnectedPeer
import com.example.misu.model.PairingRequest
import com.example.misu.model.ProtocolPhase
import com.example.misu.model.SessionRole
import com.example.misu.model.SessionState
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import kotlinx.coroutines.launch

/**
 * Screen 2 — HostScreen:
 * - Real SAF file picker showing real file name, size, duration, and SHA-256
 * - Real ZXing QR code with live 3-minute expiry countdown and Refresh button
 * - 6-digit SRP-6a PAKE PIN with Copy button and 3-strike lockout status
 * - Join-window Switch
 * - Real connected-device list (name, status, sync error ms, Kick with confirmation dialog)
 * - Approval dialog for each real join request showing the 4-digit SAS code
 * - "Start playing" enabled when approved devices are READY (or "Start anyway" after timeout)
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HostScreen(
    sessionState: SessionState,
    canStartPlayback: Boolean,
    onEnsureHostSessionStarted: () -> Unit,
    onPickSafAudioClick: () -> Unit,
    onRefreshQrAndPinClick: () -> Unit,
    onToggleJoinWindow: (Boolean) -> Unit,
    onApproveRequest: (PairingRequest) -> Unit,
    onRejectRequest: (PairingRequest) -> Unit,
    onKickPeer: (String) -> Unit,
    onStartPlayingClick: (forceAnyway: Boolean) -> Unit,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    LaunchedEffect(sessionState.role) {
        if (sessionState.role != SessionRole.HOST) {
            onEnsureHostSessionStarted()
        }
    }

    val scrollState = rememberScrollState()
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    val clipboardManager = LocalClipboardManager.current
    val pinCopiedMessage = stringResource(id = R.string.host_pin_copied)

    var peerToKick by remember { mutableStateOf<ConnectedPeer?>(null) }

    // Approval Dialog for the first pending join request in the queue
    val activeApprovalRequest = sessionState.pendingApprovals.firstOrNull()
    if (activeApprovalRequest != null) {
        AlertDialog(
            onDismissRequest = {},
            icon = {
                Icon(
                    imageVector = Icons.Default.Security,
                    contentDescription = null
                )
            },
            title = {
                Text(
                    text = stringResource(id = R.string.host_approval_dialog_title),
                    style = MaterialTheme.typography.headlineSmall
                )
            },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = stringResource(
                            id = R.string.host_approval_dialog_msg,
                            activeApprovalRequest.deviceName
                        ),
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.primaryContainer
                        ),
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Text(
                            text = activeApprovalRequest.sasCode,
                            style = MaterialTheme.typography.headlineSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 24.dp, vertical = 12.dp)
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = { onApproveRequest(activeApprovalRequest) },
                    modifier = Modifier.testTag("host_approve_dialog_button")
                ) {
                    Text(text = stringResource(id = R.string.host_approve_action))
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = { onRejectRequest(activeApprovalRequest) },
                    modifier = Modifier.testTag("host_reject_dialog_button")
                ) {
                    Text(text = stringResource(id = R.string.host_reject_action))
                }
            }
        )
    }

    // Kick confirmation dialog
    val kickTarget = peerToKick
    if (kickTarget != null) {
        AlertDialog(
            onDismissRequest = { peerToKick = null },
            title = {
                Text(
                    text = stringResource(id = R.string.host_kick_confirm_title),
                    style = MaterialTheme.typography.headlineSmall
                )
            },
            text = {
                Text(
                    text = stringResource(id = R.string.host_kick_confirm_msg, kickTarget.deviceName),
                    style = MaterialTheme.typography.bodyLarge
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        onKickPeer(kickTarget.deviceId)
                        peerToKick = null
                    },
                    modifier = Modifier.testTag("host_confirm_kick_button")
                ) {
                    Text(text = stringResource(id = R.string.common_confirm))
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { peerToKick = null }) {
                    Text(text = stringResource(id = R.string.common_cancel))
                }
            }
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(id = R.string.host_title),
                        style = MaterialTheme.typography.headlineSmall
                    )
                },
                navigationIcon = {
                    IconButton(
                        onClick = onNavigateBack,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("host_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(id = R.string.common_back)
                        )
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        modifier = modifier
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(scrollState)
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 600.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // Error Banner if Wi-Fi not connected or SAF read failed
                val err = sessionState.errorMessage
                if (!err.isNullOrBlank()) {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer
                        ),
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = Icons.Default.WarningAmber,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onErrorContainer
                            )
                            Text(
                                text = err,
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }

                // 1. Song Picker Card (System SAF File Picker)
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    ),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        val track = sessionState.currentTrack
                        if (track == null) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.AudioFile,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = stringResource(id = R.string.host_no_song_selected),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        } else {
                            Text(
                                text = track.title,
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Text(
                                text = "${formatBytesToMb(track.sizeBytes)} • ${formatDurationText(track.durationMs)} • SHA-256: ${track.sha256.take(12)}",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        FilledTonalButton(
                            onClick = onPickSafAudioClick,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("host_pick_audio_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.FolderOpen,
                                contentDescription = null
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(
                                    id = if (track == null) R.string.host_pick_song else R.string.host_change_song
                                ),
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    }
                }

                // 2. Real ZXing QR Code Card with 3-Minute Expiry Countdown & Refresh
                val qrPayload = sessionState.qrPayload
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    ),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(id = R.string.host_qr_title),
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.weight(1f)
                            )
                            val remSec = sessionState.qrRemainingSeconds
                            val isExpiredOrUsed = qrPayload == null || remSec <= 0 || qrPayload.consumed
                            AssistChip(
                                onClick = onRefreshQrAndPinClick,
                                label = {
                                    Text(
                                        text = if (isExpiredOrUsed) {
                                            stringResource(id = R.string.host_qr_expired)
                                        } else {
                                            stringResource(
                                                id = R.string.host_qr_expires_in,
                                                formatDurationText(remSec * 1000L)
                                            )
                                        },
                                        maxLines = 1
                                    )
                                }
                            )
                        }

                        if (qrPayload != null && !qrPayload.consumed && sessionState.qrRemainingSeconds > 0) {
                            val qrBitmap = remember(qrPayload) {
                                generateZxingQrBitmap(qrPayload.toJsonString(), sizePx = 512)
                            }
                            if (qrBitmap != null) {
                                Image(
                                    bitmap = qrBitmap.asImageBitmap(),
                                    contentDescription = stringResource(id = R.string.cd_qr_code),
                                    modifier = Modifier
                                        .size(220.dp)
                                        .testTag("host_zxing_qr_image")
                                )
                            }
                        }

                        if (sessionState.wifiIpAddress != null && sessionState.boundPort > 0) {
                            Text(
                                text = stringResource(
                                    id = R.string.host_wifi_bind_info,
                                    sessionState.wifiIpAddress,
                                    sessionState.boundPort,
                                    sessionState.rotatingNsdId
                                ),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        OutlinedButton(
                            onClick = onRefreshQrAndPinClick,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("host_refresh_qr_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = null
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(id = R.string.host_qr_refresh),
                                style = MaterialTheme.typography.labelLarge
                            )
                        }
                    }
                }

                // 3. 6-Digit SRP-6a PAKE PIN Card + Join-Window Switch
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    ),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Text(
                            text = stringResource(id = R.string.host_pin_title),
                            style = MaterialTheme.typography.titleMedium
                        )

                        if (sessionState.pakePinLocked) {
                            Text(
                                text = stringResource(id = R.string.host_pin_voided),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.error
                            )
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = sessionState.pakePinCode,
                                    style = MaterialTheme.typography.headlineSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                FilledTonalButton(
                                    onClick = {
                                        clipboardManager.setText(AnnotatedString(sessionState.pakePinCode))
                                        coroutineScope.launch {
                                            snackbarHostState.showSnackbar(pinCopiedMessage)
                                        }
                                    },
                                    enabled = sessionState.pakePinCode.isNotEmpty(),
                                    modifier = Modifier.testTag("host_copy_pin_button")
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.ContentCopy,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text(
                                        text = stringResource(id = R.string.host_pin_copy),
                                        style = MaterialTheme.typography.labelLarge
                                    )
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(id = R.string.host_join_window_label),
                                style = MaterialTheme.typography.bodyLarge,
                                modifier = Modifier.weight(1f)
                            )
                            Switch(
                                checked = sessionState.joinWindowOpen,
                                onCheckedChange = onToggleJoinWindow,
                                modifier = Modifier.testTag("host_join_window_switch")
                            )
                        }
                    }
                }

                // 4. Connected Devices List (Real socket peers only)
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant
                    ),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(
                                id = R.string.host_connected_devices,
                                sessionState.connectedPeers.size,
                                sessionState.maxConnectedDevices
                            ),
                            style = MaterialTheme.typography.titleMedium
                        )

                        if (sessionState.connectedPeers.isEmpty()) {
                            Text(
                                text = stringResource(id = R.string.host_no_devices),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            sessionState.connectedPeers.forEach { peer ->
                                ListItem(
                                    headlineContent = {
                                        Text(
                                            text = "${peer.deviceName} (SAS ${peer.sasCode})",
                                            style = MaterialTheme.typography.titleMedium
                                        )
                                    },
                                    supportingContent = {
                                        Text(
                                            text = "${peer.phase.name} • Sync error: ${"%.1f".format(Locale.US, peer.syncErrorMs)} ms • Download: ${peer.downloadProgressPercent}%",
                                            style = MaterialTheme.typography.bodyLarge
                                        )
                                    },
                                    trailingContent = {
                                        OutlinedButton(
                                            onClick = { peerToKick = peer },
                                            modifier = Modifier.testTag("host_kick_peer_${peer.deviceId}")
                                        ) {
                                            Icon(
                                                imageVector = Icons.Default.PersonRemove,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp)
                                            )
                                            Spacer(modifier = Modifier.width(4.dp))
                                            Text(text = stringResource(id = R.string.host_kick_button))
                                        }
                                    }
                                )
                            }
                        }
                    }
                }

                // 5. Primary Action: Start Playing (enabled when track is loaded & approved peers are READY)
                val waitingForPeers = sessionState.currentTrack != null &&
                    sessionState.connectedPeers.any { it.phase != ProtocolPhase.READY }
                if (waitingForPeers) {
                    Text(
                        text = stringResource(id = R.string.host_waiting_for_ready),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Button(
                    onClick = { onStartPlayingClick(false) },
                    enabled = canStartPlayback,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp)
                        .testTag("host_start_playing_button")
                ) {
                    Icon(
                        imageVector = Icons.Default.PlayArrow,
                        contentDescription = null
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = stringResource(id = R.string.host_start_playing),
                        style = MaterialTheme.typography.labelLarge
                    )
                }

                if (waitingForPeers && sessionState.readyWaitTimedOut) {
                    FilledTonalButton(
                        onClick = { onStartPlayingClick(true) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("host_start_anyway_button")
                    ) {
                        Text(
                            text = stringResource(id = R.string.host_start_anyway),
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            }
        }
    }
}

/**
 * Generates a real QR code Bitmap using ZXing [QRCodeWriter].
 */
fun generateZxingQrBitmap(content: String, sizePx: Int = 512): Bitmap? {
    return try {
        val bitMatrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, sizePx, sizePx)
        val width = bitMatrix.width
        val height = bitMatrix.height
        val pixels = IntArray(width * height)
        for (y in 0 until height) {
            val offset = y * width
            for (x in 0 until width) {
                pixels[offset + x] = if (bitMatrix.get(x, y)) AndroidColor.BLACK else AndroidColor.WHITE
            }
        }
        createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, width, 0, 0, width, height)
        }
    } catch (_: Exception) {
        null
    }
}

fun formatBytesToMb(bytes: Long): String {
    val mb = bytes.toDouble() / (1024.0 * 1024.0)
    return if (mb >= 1.0) "%.2f MB".format(Locale.US, mb) else "${bytes / 1024L} KB"
}

fun formatDurationText(durationMs: Long): String {
    val totalSec = (durationMs / 1000L).coerceAtLeast(0L)
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return "%02d:%02d".format(Locale.US, min, sec)
}

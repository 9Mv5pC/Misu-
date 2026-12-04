package com.example.misu.ui.screens

import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.misu.model.RepeatMode
import com.example.misu.model.SessionRole
import com.example.misu.model.SessionState
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Screen 4 — PlayerScreen (Host and Client):
 * - Adaptive layout (portrait single-column vs tablet/landscape two-pane with device list side-by-side)
 * - Real embedded artwork from file metadata (fallback solid Material 3 icon)
 * - Title/artist, seek slider with times, large FAB-style play/pause button, previous/next
 * - Sync status chip from real syncErrorMs (Synced <20ms / Syncing 20-200ms / Out of sync >200ms)
 * - Device-count chip opening a ModalBottomSheet of real devices
 * - Real hardware volume slider (AudioManager.STREAM_MUSIC)
 * - Client controls disabled with clear explanation
 * - Leave / End session button with confirmation AlertDialog
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlayerScreen(
    sessionState: SessionState,
    volumeFraction: Float,
    onPlayPauseClick: () -> Unit,
    onSeek: (Long) -> Unit,
    onPreviousClick: () -> Unit,
    onNextClick: () -> Unit,
    onCycleRepeatMode: () -> Unit = {},
    onSyncClick: () -> Unit = {},
    onVolumeChange: (Float) -> Unit,
    onEndOrLeaveSession: () -> Unit,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    var showDevicesBottomSheet by remember { mutableStateOf(false) }
    var showLeaveEndConfirmDialog by remember { mutableStateOf(false) }

    val isClient = sessionState.role == SessionRole.CLIENT
    val track = sessionState.currentTrack
    val totalDeviceCount = sessionState.connectedPeers.size + 1

    if (showLeaveEndConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showLeaveEndConfirmDialog = false },
            title = {
                Text(
                    text = stringResource(
                        id = if (isClient) R.string.player_leave_confirm_title else R.string.player_end_confirm_title
                    ),
                    style = MaterialTheme.typography.headlineSmall
                )
            },
            text = {
                Text(
                    text = stringResource(
                        id = if (isClient) R.string.player_leave_confirm_msg else R.string.player_end_confirm_msg
                    ),
                    style = MaterialTheme.typography.bodyLarge
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showLeaveEndConfirmDialog = false
                        onEndOrLeaveSession()
                    },
                    modifier = Modifier.testTag("player_confirm_end_session_button")
                ) {
                    Text(text = stringResource(id = R.string.common_confirm))
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { showLeaveEndConfirmDialog = false }) {
                    Text(text = stringResource(id = R.string.common_cancel))
                }
            }
        )
    }

    if (showDevicesBottomSheet) {
        ModalBottomSheet(
            onDismissRequest = { showDevicesBottomSheet = false }
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = stringResource(id = R.string.player_devices_chip, totalDeviceCount),
                    style = MaterialTheme.typography.headlineSmall
                )
                ListItem(
                    headlineContent = {
                        Text(
                            text = "${sessionState.localDeviceName} (${sessionState.role.name})",
                            style = MaterialTheme.typography.titleMedium
                        )
                    },
                    supportingContent = {
                        Text(
                            text = "Sync error: ${"%.1f".format(Locale.US, sessionState.syncErrorMs)} ms • Speed: ${"%.2f".format(Locale.US, sessionState.playbackSpeed)}x",
                            style = MaterialTheme.typography.bodyLarge
                        )
                    }
                )
                sessionState.connectedPeers.forEach { peer ->
                    ListItem(
                        headlineContent = {
                            Text(
                                text = peer.deviceName,
                                style = MaterialTheme.typography.titleMedium
                            )
                        },
                        supportingContent = {
                            Text(
                                text = "${peer.phase.name} • Sync error: ${"%.1f".format(Locale.US, peer.syncErrorMs)} ms • RTT: ${"%.1f".format(Locale.US, peer.minRttMs)} ms",
                                style = MaterialTheme.typography.bodyLarge
                            )
                        }
                    )
                }
                Spacer(modifier = Modifier.height(24.dp))
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(id = R.string.player_title),
                        style = MaterialTheme.typography.headlineSmall
                    )
                },
                navigationIcon = {
                    IconButton(
                        onClick = onNavigateBack,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("player_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(id = R.string.common_back)
                        )
                    }
                },
                actions = {
                    OutlinedButton(
                        onClick = { showLeaveEndConfirmDialog = true },
                        modifier = Modifier
                            .padding(end = 8.dp)
                            .testTag("player_end_or_leave_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ExitToApp,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(
                                id = if (isClient) R.string.player_leave_session else R.string.player_end_session
                            ),
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }
            )
        },
        modifier = modifier
    ) { innerPadding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(16.dp)
        ) {
            val isTwoPane = maxWidth >= 720.dp

            if (isTwoPane) {
                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(24.dp)
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1.1f)
                            .fillMaxHeight()
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        PlayerMainDeck(
                            sessionState = sessionState,
                            isClient = isClient,
                            totalDeviceCount = totalDeviceCount,
                            volumeFraction = volumeFraction,
                            onShowDevicesSheet = { showDevicesBottomSheet = true },
                            onPlayPauseClick = onPlayPauseClick,
                            onSeek = onSeek,
                            onPreviousClick = onPreviousClick,
                            onNextClick = onNextClick,
                            onCycleRepeatMode = onCycleRepeatMode,
                            onSyncClick = onSyncClick,
                            onVolumeChange = onVolumeChange
                        )
                    }
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant
                        ),
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier
                            .weight(0.9f)
                            .fillMaxHeight()
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(16.dp)
                                .verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = stringResource(id = R.string.player_devices_chip, totalDeviceCount),
                                style = MaterialTheme.typography.titleMedium
                            )
                            ListItem(
                                headlineContent = {
                                    Text("${sessionState.localDeviceName} (${sessionState.role.name})")
                                },
                                supportingContent = {
                                    Text("Sync error: ${"%.1f".format(Locale.US, sessionState.syncErrorMs)} ms")
                                }
                            )
                            sessionState.connectedPeers.forEach { peer ->
                                ListItem(
                                    headlineContent = { Text(peer.deviceName) },
                                    supportingContent = {
                                        Text("${peer.phase.name} • ${"%.1f".format(Locale.US, peer.syncErrorMs)} ms")
                                    }
                                )
                            }
                        }
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .widthIn(max = 560.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        PlayerMainDeck(
                            sessionState = sessionState,
                            isClient = isClient,
                            totalDeviceCount = totalDeviceCount,
                            volumeFraction = volumeFraction,
                            onShowDevicesSheet = { showDevicesBottomSheet = true },
                            onPlayPauseClick = onPlayPauseClick,
                            onSeek = onSeek,
                            onPreviousClick = onPreviousClick,
                            onNextClick = onNextClick,
                            onCycleRepeatMode = onCycleRepeatMode,
                            onSyncClick = onSyncClick,
                            onVolumeChange = onVolumeChange
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayerMainDeck(
    sessionState: SessionState,
    isClient: Boolean,
    totalDeviceCount: Int,
    volumeFraction: Float,
    onShowDevicesSheet: () -> Unit,
    onPlayPauseClick: () -> Unit,
    onSeek: (Long) -> Unit,
    onPreviousClick: () -> Unit,
    onNextClick: () -> Unit,
    onCycleRepeatMode: () -> Unit,
    onSyncClick: () -> Unit,
    onVolumeChange: (Float) -> Unit
) {
    val track = sessionState.currentTrack
    val embeddedBitmap = remember(track?.fileId, track?.sha256) {
        val bytes = track?.embeddedArtworkBytes ?: return@remember null
        runCatching { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) }.getOrNull()
    }

    if (sessionState.isReconnecting) {
        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.tertiaryContainer
            ),
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("player_reconnecting_banner")
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp
                )
                Text(
                    text = stringResource(
                        id = R.string.player_reconnecting_banner,
                        sessionState.reconnectingHostName.ifBlank { "Host" }
                    ),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onTertiaryContainer
                )
            }
        }
    }

    val err = sessionState.errorMessage
    if (!err.isNullOrBlank()) {
        MisuErrorBanner(message = err)
    }

    // 1. Large Album Artwork (Real embedded picture or solid M3 icon fallback)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1.15f)
            .clip(MaterialTheme.shapes.extraLarge)
            .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center
    ) {
        if (embeddedBitmap != null) {
            Image(
                bitmap = embeddedBitmap.asImageBitmap(),
                contentDescription = stringResource(id = R.string.cd_album_art),
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            Icon(
                imageVector = Icons.Default.MusicNote,
                contentDescription = stringResource(id = R.string.cd_album_art),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(96.dp)
            )
        }
    }

    // 2. Sync Status Chip & Device Count Chip
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        val absErr = abs(sessionState.syncErrorMs).roundToInt()
        val syncLabel = when {
            absErr < 20 -> stringResource(id = R.string.player_sync_synced, absErr)
            absErr <= 200 -> stringResource(
                id = R.string.player_sync_syncing,
                absErr,
                "%.2f".format(Locale.US, sessionState.playbackSpeed)
            )
            else -> stringResource(id = R.string.player_sync_out_of_sync, absErr)
        }
        val syncIcon = when {
            absErr < 20 -> Icons.Default.CheckCircle
            absErr <= 200 -> Icons.Default.Sync
            else -> Icons.Default.WarningAmber
        }

        AssistChip(
            onClick = {},
            leadingIcon = {
                Icon(
                    imageVector = syncIcon,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
            },
            label = { Text(text = syncLabel, style = MaterialTheme.typography.labelLarge) },
            modifier = Modifier.testTag("player_sync_status_chip")
        )

        AssistChip(
            onClick = onShowDevicesSheet,
            leadingIcon = {
                Icon(
                    imageVector = Icons.Default.Devices,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp)
                )
            },
            label = {
                Text(
                    text = if (totalDeviceCount == 1) {
                        stringResource(id = R.string.player_device_single)
                    } else {
                        stringResource(id = R.string.player_devices_chip, totalDeviceCount)
                    },
                    style = MaterialTheme.typography.labelLarge
                )
            },
            modifier = Modifier.testTag("player_device_count_chip")
        )
    }

    // 3. Song Title & Artist
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            text = track?.title ?: stringResource(id = R.string.host_no_song_selected),
            style = MaterialTheme.typography.headlineSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = track?.artist?.takeIf { it.isNotBlank() }
                ?: stringResource(id = R.string.player_unknown_artist),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }

    // 4. Seek Slider with Times
    val durationMs = sessionState.trackDurationMs.coerceAtLeast(1L)
    val currentPosMs = sessionState.playbackPositionMs.coerceIn(0L, durationMs)
    var sliderDragPosMs by remember { mutableStateOf<Float?>(null) }
    val displayedPosMs = sliderDragPosMs?.toLong()?.coerceIn(0L, durationMs) ?: currentPosMs
    Column {
        Slider(
            value = sliderDragPosMs ?: currentPosMs.toFloat(),
            onValueChange = { sliderDragPosMs = it },
            onValueChangeFinished = {
                sliderDragPosMs?.let { dragged ->
                    onSeek(dragged.toLong().coerceIn(0L, durationMs))
                }
                sliderDragPosMs = null
            },
            valueRange = 0f..durationMs.toFloat(),
            enabled = !isClient && track != null,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("player_seek_slider")
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = formatDurationText(displayedPosMs),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = formatDurationText(durationMs),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }

    // 5. Primary Transport Controls (Large FAB-style Play/Pause, Previous, Next)
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically
    ) {
        FilledTonalIconButton(
            onClick = onPreviousClick,
            enabled = !isClient && track != null,
            modifier = Modifier
                .size(56.dp)
                .testTag("player_prev_button")
        ) {
            Icon(
                imageVector = Icons.Default.SkipPrevious,
                contentDescription = "Previous"
            )
        }

        if (isClient || track == null) {
            FilledTonalIconButton(
                onClick = {},
                enabled = false,
                modifier = Modifier
                    .size(72.dp)
                    .testTag("player_play_pause_fab")
            ) {
                Icon(
                    imageVector = if (sessionState.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                    contentDescription = if (sessionState.isPlaying) "Pause" else "Play",
                    modifier = Modifier.size(36.dp)
                )
            }
        } else {
            FloatingActionButton(
                onClick = onPlayPauseClick,
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier
                    .size(72.dp)
                    .testTag("player_play_pause_fab")
            ) {
                Icon(
                    imageVector = if (sessionState.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                    contentDescription = if (sessionState.isPlaying) "Pause" else "Play",
                    modifier = Modifier.size(36.dp)
                )
            }
        }

        FilledTonalIconButton(
            onClick = onNextClick,
            enabled = !isClient && track != null,
            modifier = Modifier
                .size(56.dp)
                .testTag("player_next_button")
        ) {
            Icon(
                imageVector = Icons.Default.SkipNext,
                contentDescription = "Next"
            )
        }
    }

    // 5b. Repeat Mode & Manual Clock/Position Sync Controls
    val repeatLabel = when (sessionState.repeatMode) {
        RepeatMode.OFF -> stringResource(id = R.string.player_repeat_off)
        RepeatMode.REPEAT_ONE -> stringResource(id = R.string.player_repeat_one)
        RepeatMode.REPEAT_ALL -> stringResource(id = R.string.player_repeat_all)
    }
    val repeatIcon = if (sessionState.repeatMode == RepeatMode.REPEAT_ONE) {
        Icons.Default.RepeatOne
    } else {
        Icons.Default.Repeat
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (!isClient && sessionState.repeatMode != RepeatMode.OFF) {
            FilledTonalButton(
                onClick = onCycleRepeatMode,
                modifier = Modifier
                    .weight(1f)
                    .testTag("player_repeat_button")
            ) {
                Icon(
                    imageVector = repeatIcon,
                    contentDescription = repeatLabel,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = repeatLabel,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        } else {
            OutlinedButton(
                onClick = onCycleRepeatMode,
                enabled = !isClient,
                modifier = Modifier
                    .weight(1f)
                    .testTag("player_repeat_button")
            ) {
                Icon(
                    imageVector = repeatIcon,
                    contentDescription = repeatLabel,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = repeatLabel,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        FilledTonalButton(
            onClick = onSyncClick,
            enabled = !sessionState.isSyncingClock,
            modifier = Modifier
                .weight(1f)
                .testTag("player_sync_button")
        ) {
            if (sessionState.isSyncingClock) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp
                )
            } else {
                Icon(
                    imageVector = Icons.Default.Sync,
                    contentDescription = stringResource(id = R.string.player_sync_button),
                    modifier = Modifier.size(18.dp)
                )
            }
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = if (sessionState.isSyncingClock) {
                    stringResource(id = R.string.player_syncing_button)
                } else {
                    stringResource(id = R.string.player_sync_button)
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }

    sessionState.lastManualSyncErrorMs?.let { syncErrMs ->
        Text(
            text = stringResource(
                id = R.string.player_sync_result,
                syncErrMs,
                sessionState.lastManualSyncRttMs ?: sessionState.minRttMs
            ),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.testTag("player_sync_result_text")
        )
    }

    // Client disabled explanation banner
    if (isClient) {
        Card(
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer
            ),
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                text = stringResource(id = R.string.player_client_disabled_notice),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.padding(16.dp)
            )
        }
    }

    // 6. Real Hardware Volume Slider (Host controlled when Client is in session)
    val displayedVolume = if (isClient) sessionState.syncedVolumeFraction else volumeFraction
    val volumePct = (displayedVolume * 100f).roundToInt().coerceIn(0, 100)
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
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.VolumeUp,
                    contentDescription = stringResource(id = R.string.player_volume_label)
                )
                Slider(
                    value = displayedVolume,
                    onValueChange = onVolumeChange,
                    enabled = !isClient,
                    valueRange = 0f..1f,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("player_volume_slider")
                )
                Text(
                    text = stringResource(id = R.string.player_volume_percent, volumePct),
                    style = MaterialTheme.typography.labelLarge
                )
            }
            if (isClient) {
                Text(
                    text = stringResource(id = R.string.player_volume_host_controlled, volumePct),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("player_volume_host_label")
                )
            }
        }
    }
}

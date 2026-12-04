package com.example.misu.ui.screens

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import android.util.Size
import com.example.misu.util.MisuLogger
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Password
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.misu.model.ClientJoinStep
import com.example.misu.model.QrPairingPayload
import com.example.misu.model.SessionState
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import java.util.EnumMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

private tailrec fun Context.findJoinHostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findJoinHostActivity()
    else -> null
}

/**
 * Screen 3 — JoinScreen:
 * - Real CameraX + ZXing QR scanner with camera permission handling & open settings fallback
 * - Manual IP + Port + 6-digit PIN entry with real BouncyCastle SRP-6a PAKE flow
 * - Real NSD (_misuplayer._tcp) discovery list + router client isolation detection hint
 * - Real connection progress steps (Connecting, Verifying with 4-digit SAS, Downloading with real % & MB, Ready)
 * - Cancel button
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun JoinScreen(
    sessionState: SessionState,
    onStartNsdDiscovery: () -> Unit,
    onStopNsdDiscovery: () -> Unit,
    onQrScanned: (QrPairingPayload) -> Unit,
    onManualPinJoin: (hostIp: String, port: Int, pin: String) -> Unit,
    onCancelJoin: () -> Unit,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scrollState = rememberScrollState()

    var selectedTab by remember { mutableIntStateOf(0) } // 0 = QR Scanner, 1 = Manual IP & PIN
    var hostIpInput by remember { mutableStateOf("") }
    var hostPortInput by remember { mutableStateOf("") }
    var pinInput by remember { mutableStateOf("") }

    val lifecycleOwner = LocalLifecycleOwner.current
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasCameraPermission =
                    ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                        PackageManager.PERMISSION_GRANTED
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onStartNsdDiscovery()
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            onStopNsdDiscovery()
        }
    }

    // Auto-fill IP and port when an NSD host is discovered on the Wi-Fi LAN
    LaunchedEffect(sessionState.discoveredHosts) {
        val preferredHost = sessionState.discoveredHosts.firstOrNull { it.reachable }
            ?: sessionState.discoveredHosts.firstOrNull()
        if (preferredHost != null && hostIpInput.isBlank()) {
            hostIpInput = preferredHost.hostIp
            hostPortInput = preferredHost.port.toString()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(id = R.string.join_title),
                        style = MaterialTheme.typography.headlineSmall
                    )
                },
                navigationIcon = {
                    IconButton(
                        onClick = onNavigateBack,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("join_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(id = R.string.common_back)
                        )
                    }
                }
            )
        },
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
                // Mode Toggle: Scan QR vs Enter IP & PIN
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (selectedTab == 0) {
                        Button(
                            onClick = { selectedTab = 0 },
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("join_tab_qr_button")
                        ) {
                            Icon(imageVector = Icons.Default.QrCodeScanner, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(id = R.string.join_scan_qr_tab),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        OutlinedButton(
                            onClick = { selectedTab = 1 },
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("join_tab_pin_button")
                        ) {
                            Icon(imageVector = Icons.Default.Password, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(id = R.string.join_manual_pin_tab),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    } else {
                        OutlinedButton(
                            onClick = { selectedTab = 0 },
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("join_tab_qr_button")
                        ) {
                            Icon(imageVector = Icons.Default.QrCodeScanner, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(id = R.string.join_scan_qr_tab),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Button(
                            onClick = { selectedTab = 1 },
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("join_tab_pin_button")
                        ) {
                            Icon(imageVector = Icons.Default.Password, contentDescription = null)
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(id = R.string.join_manual_pin_tab),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                // Error or PIN Lockout Banner
                if (sessionState.pakePinLocked) {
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
                                imageVector = Icons.Default.Lock,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onErrorContainer
                            )
                            Text(
                                text = stringResource(id = R.string.join_pin_locked_error),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                } else if (!sessionState.errorMessage.isNullOrBlank()) {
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
                                text = sessionState.errorMessage,
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onErrorContainer
                            )
                        }
                    }
                }

                // Tab 0: Real CameraX + ZXing QR Scanner
                if (selectedTab == 0) {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant
                        ),
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        if (hasCameraPermission) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(280.dp)
                                    .clip(MaterialTheme.shapes.medium)
                            ) {
                                RealCameraXZxingQrScanner(
                                    resetScanToken = sessionState.clientJoinStep,
                                    onQrPayloadDecoded = onQrScanned,
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        } else {
                            // Permission denied state: explain why + Grant / Open App Settings buttons
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Icon(
                                    imageVector = Icons.Default.CameraAlt,
                                    contentDescription = null,
                                    modifier = Modifier.size(40.dp),
                                    tint = MaterialTheme.colorScheme.primary
                                )
                                Text(
                                    text = stringResource(id = R.string.join_camera_permission_title),
                                    style = MaterialTheme.typography.titleMedium
                                )
                                Text(
                                    text = stringResource(id = R.string.join_camera_permission_msg),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Button(
                                    onClick = {
                                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .testTag("join_grant_camera_button")
                                ) {
                                    Text(text = stringResource(id = R.string.join_grant_camera))
                                }
                                OutlinedButton(
                                    onClick = {
                                        val hostActivity = context.findJoinHostActivity()
                                        val targetContext: Context = hostActivity ?: context
                                        val intent = Intent(
                                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                            Uri.fromParts("package", context.packageName, null)
                                        ).apply {
                                            if (hostActivity == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        }
                                        runCatching { targetContext.startActivity(intent) }
                                            .onFailure { e ->
                                                MisuLogger.logError("CAMERA_PERM", "Failed to open app settings: ${e.message}")
                                            }
                                    },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .testTag("join_open_settings_button")
                                ) {
                                    Text(text = stringResource(id = R.string.join_open_app_settings))
                                }
                            }
                        }
                    }
                } else {
                    // Tab 1: Discovered NSD Hosts + Manual IP, Port & 6-Digit SRP-6a PAKE PIN Entry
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
                                text = stringResource(id = R.string.join_discovered_hosts),
                                style = MaterialTheme.typography.titleMedium
                            )

                            if (sessionState.discoveredHosts.isEmpty() || sessionState.clientIsolationSuspected) {
                                Text(
                                    text = stringResource(id = R.string.join_no_nsd_found),
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }

                            sessionState.discoveredHosts.forEach { host ->
                                ListItem(
                                    leadingContent = {
                                        Icon(
                                            imageVector = Icons.Default.Wifi,
                                            contentDescription = null
                                        )
                                    },
                                    headlineContent = {
                                        Text(
                                            text = host.rotatingNsdId,
                                            style = MaterialTheme.typography.titleMedium
                                        )
                                    },
                                    supportingContent = {
                                        Text(
                                            text = "${host.hostIp}:${host.port}",
                                            style = MaterialTheme.typography.bodyLarge
                                        )
                                    },
                                    trailingContent = {
                                        FilledTonalButton(
                                            onClick = {
                                                hostIpInput = host.hostIp
                                                hostPortInput = host.port.toString()
                                            }
                                        ) {
                                            Text(text = "Select")
                                        }
                                    }
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                OutlinedTextField(
                                    value = hostIpInput,
                                    onValueChange = { hostIpInput = it },
                                    label = { Text(stringResource(id = R.string.join_host_ip_label)) },
                                    singleLine = true,
                                    modifier = Modifier
                                        .weight(1.3f)
                                        .testTag("join_ip_input")
                                )
                                OutlinedTextField(
                                    value = hostPortInput,
                                    onValueChange = { hostPortInput = it.filter { ch -> ch.isDigit() } },
                                    label = { Text(stringResource(id = R.string.join_host_port_label)) },
                                    singleLine = true,
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                    modifier = Modifier
                                        .weight(0.7f)
                                        .testTag("join_port_input")
                                )
                            }

                            OutlinedTextField(
                                value = pinInput,
                                onValueChange = { pinInput = it.filter { ch -> ch.isDigit() }.take(6) },
                                label = { Text(stringResource(id = R.string.join_pin_label)) },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("join_pin_input")
                            )

                            Button(
                                onClick = {
                                    val port = hostPortInput.toIntOrNull() ?: 0
                                    onManualPinJoin(hostIpInput, port, pinInput)
                                },
                                enabled = !sessionState.pakePinLocked &&
                                    hostIpInput.isNotBlank() &&
                                    (hostPortInput.toIntOrNull() ?: 0) > 0 &&
                                    pinInput.length == 6,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(52.dp)
                                    .testTag("join_pake_submit_button")
                            ) {
                                Text(
                                    text = stringResource(id = R.string.join_connect_action),
                                    style = MaterialTheme.typography.labelLarge
                                )
                            }
                        }
                    }
                }

                // Real Step Progress Card (Connecting -> Verifying -> Downloading -> Ready)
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
                        val step = sessionState.clientJoinStep
                        JoinProgressStepRow(
                            label = stringResource(id = R.string.join_step_connecting),
                            isCompleted = step.ordinal > ClientJoinStep.CONNECTING.ordinal && step != ClientJoinStep.FAILED,
                            isActive = step == ClientJoinStep.CONNECTING
                        )
                        JoinProgressStepRow(
                            label = stringResource(
                                id = R.string.join_step_verifying,
                                sessionState.clientSasCode.ifBlank { "----" }
                            ),
                            isCompleted = step.ordinal > ClientJoinStep.VERIFYING.ordinal && step != ClientJoinStep.FAILED,
                            isActive = step == ClientJoinStep.VERIFYING
                        )
                        if (step == ClientJoinStep.APPROVED) {
                            Text(
                                text = stringResource(id = R.string.join_step_approved_waiting),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        JoinProgressStepRow(
                            label = stringResource(
                                id = R.string.join_step_downloading,
                                sessionState.clientDownloadPercent,
                                "${formatBytesToMb(sessionState.clientDownloadedBytes)} / ${formatBytesToMb(sessionState.clientTotalBytes)}"
                            ),
                            isCompleted = step == ClientJoinStep.READY,
                            isActive = step == ClientJoinStep.DOWNLOADING
                        )
                        if (step == ClientJoinStep.DOWNLOADING) {
                            LinearProgressIndicator(
                                progress = { (sessionState.clientDownloadPercent / 100f).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        JoinProgressStepRow(
                            label = stringResource(id = R.string.join_step_ready),
                            isCompleted = step == ClientJoinStep.READY,
                            isActive = false
                        )

                        if (step != ClientJoinStep.IDLE) {
                            OutlinedButton(
                                onClick = onCancelJoin,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(48.dp)
                                    .testTag("join_cancel_button")
                            ) {
                                Text(text = stringResource(id = R.string.join_cancel_action))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun JoinProgressStepRow(
    label: String,
    isCompleted: Boolean,
    isActive: Boolean
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        when {
            isCompleted -> Icon(
                imageVector = Icons.Default.CheckCircle,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(22.dp)
            )
            isActive -> CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.5.dp
            )
            else -> Icon(
                imageVector = Icons.Default.RadioButtonUnchecked,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(22.dp)
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.bodyLarge,
            color = if (isCompleted || isActive) {
                MaterialTheme.colorScheme.onSurface
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            }
        )
    }
}

/**
 * Real CameraX + ZXing QR Code Analyzer composable.
 * Binds CameraX [Preview] + [ImageAnalysis] to the current LifecycleOwner and decodes real QR codes.
 */
@Composable
private fun RealCameraXZxingQrScanner(
    resetScanToken: ClientJoinStep,
    onQrPayloadDecoded: (QrPairingPayload) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val hasEmittedResult = remember { AtomicBoolean(false) }

    LaunchedEffect(resetScanToken) {
        if (resetScanToken == ClientJoinStep.IDLE || resetScanToken == ClientJoinStep.FAILED) {
            hasEmittedResult.set(false)
        }
    }

    val previewView = remember { PreviewView(context) }

    DisposableEffect(lifecycleOwner) {
        var isDisposed = false
        val cameraExecutor = Executors.newSingleThreadExecutor()
        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)

        val reader = MultiFormatReader().apply {
            val hints = EnumMap<DecodeHintType, Any>(DecodeHintType::class.java)
            hints[DecodeHintType.POSSIBLE_FORMATS] = listOf(BarcodeFormat.QR_CODE)
            hints[DecodeHintType.TRY_HARDER] = true
            setHints(hints)
        }

        val runnable = Runnable {
            if (isDisposed) return@Runnable
            runCatching {
                val cameraProvider = cameraProviderFuture.get()
                if (isDisposed) return@Runnable
                val preview = Preview.Builder().build().also {
                    it.setSurfaceProvider(previewView.surfaceProvider)
                }

                // Dense QR codes (secret + cert hash) need far more than the 640x480 default
                val resolutionSelector = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(1920, 1080),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                        )
                    )
                    .build()
                val imageAnalysis = ImageAnalysis.Builder()
                    .setResolutionSelector(resolutionSelector)
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()

                imageAnalysis.setAnalyzer(cameraExecutor) { imageProxy: ImageProxy ->
                    try {
                        if (!isDisposed && !hasEmittedResult.get() && imageProxy.planes.isNotEmpty()) {
                            val plane = imageProxy.planes[0]
                            val buffer = plane.buffer
                            val width = imageProxy.width
                            val height = imageProxy.height
                            val rowStride = plane.rowStride
                            // Copy the Y plane honoring row stride & buffer bounds
                            val data = ByteArray(width * height)
                            buffer.rewind()
                            if (rowStride == width && buffer.remaining() >= width * height) {
                                buffer.get(data, 0, width * height)
                            } else {
                                for (row in 0 until height) {
                                    val rowStart = row * rowStride
                                    if (rowStart >= buffer.limit()) break
                                    buffer.position(rowStart)
                                    val toRead = minOf(width, buffer.remaining())
                                    if (toRead > 0) {
                                        buffer.get(data, row * width, toRead)
                                    }
                                }
                            }
                            val source = PlanarYUVLuminanceSource(
                                data,
                                width,
                                height,
                                0,
                                0,
                                width,
                                height,
                                false
                            )
                            val bitmap = BinaryBitmap(HybridBinarizer(source))
                            val result = runCatching { reader.decodeWithState(bitmap) }.getOrNull()
                            reader.reset()

                            if (result != null && !result.text.isNullOrBlank()) {
                                val parsed = QrPairingPayload.fromScannedString(result.text)
                                if (parsed.isSuccess) {
                                    if (hasEmittedResult.compareAndSet(false, true)) {
                                        ContextCompat.getMainExecutor(context).execute {
                                            if (!isDisposed) {
                                                onQrPayloadDecoded(parsed.getOrThrow())
                                            }
                                        }
                                    }
                                } else {
                                    MisuLogger.logError("QR_SCAN", "QR decoded but payload rejected: ${parsed.exceptionOrNull()?.message}")
                                }
                            }
                        }
                    } finally {
                        imageProxy.close()
                    }
                }

                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_BACK_CAMERA,
                    preview,
                    imageAnalysis
                )
            }.onFailure {
                MisuLogger.logError("QR_SCAN", "Camera setup failed: ${it.message}")
            }
        }

        cameraProviderFuture.addListener(runnable, ContextCompat.getMainExecutor(context))

        onDispose {
            isDisposed = true
            if (cameraProviderFuture.isDone) {
                runCatching {
                    cameraProviderFuture.get().unbindAll()
                }
            }
            cameraExecutor.shutdown()
        }
    }

    AndroidView(
        factory = { previewView },
        modifier = modifier
    )
}

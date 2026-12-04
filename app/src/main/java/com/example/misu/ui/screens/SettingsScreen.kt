package com.example.misu.ui.screens

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.net.toUri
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
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.misu.data.PersistedSettings
import com.example.misu.model.AppLanguage
import com.example.misu.model.ThemePreference
import com.example.misu.util.MisuLogger
import kotlin.math.roundToInt

private tailrec fun Context.findHostActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findHostActivity()
    else -> null
}

/**
 * Screen 5 — SettingsScreen:
 * - Per-device latency offset slider (-300..+300 ms) that directly adjusts play scheduling & drift compensation
 * - Test Beep button (triggers real PCM 1000Hz AudioTrack tone)
 * - Theme selector (System / Light / Dark)
 * - Keep-screen-on toggle
 * - Language selector (English / বাংলা)
 * - Battery-optimization help card for Xiaomi/Oppo/Vivo/Samsung with real intent to open battery settings
 */
@SuppressLint("BatteryLife")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    settings: PersistedSettings,
    batteryExemptionGranted: Boolean,
    onLatencyOffsetChange: (Int) -> Unit,
    onPlayTestBeepClick: () -> Unit,
    onThemeChange: (ThemePreference) -> Unit,
    onKeepScreenOnChange: (Boolean) -> Unit,
    onLanguageChange: (AppLanguage) -> Unit,
    onRefreshBatteryStatus: () -> Unit,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scrollState = rememberScrollState()

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                onRefreshBatteryStatus()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(id = R.string.settings_title),
                        style = MaterialTheme.typography.headlineSmall
                    )
                },
                navigationIcon = {
                    IconButton(
                        onClick = onNavigateBack,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("settings_back_button")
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
                // 1. Per-Device Audio Output Latency Offset Slider (-300..+300 ms) + Test Beep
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
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(id = R.string.settings_latency_title),
                                style = MaterialTheme.typography.titleMedium
                            )
                            val prefix = if (settings.manualLatencyOffsetMs > 0) "+" else ""
                            Text(
                                text = "$prefix${settings.manualLatencyOffsetMs} ms",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.primary
                            )
                        }

                        Text(
                            text = stringResource(id = R.string.settings_latency_desc),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Slider(
                            value = settings.manualLatencyOffsetMs.toFloat(),
                            onValueChange = { onLatencyOffsetChange(it.roundToInt()) },
                            valueRange = -300f..300f,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("settings_latency_slider")
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            FilledTonalButton(
                                onClick = onPlayTestBeepClick,
                                modifier = Modifier
                                    .weight(1f)
                                    .height(48.dp)
                                    .testTag("settings_test_beep_button")
                            ) {
                                Icon(imageVector = Icons.AutoMirrored.Filled.VolumeUp, contentDescription = null)
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(text = stringResource(id = R.string.settings_test_beep))
                            }
                            OutlinedButton(
                                onClick = { onLatencyOffsetChange(0) },
                                modifier = Modifier
                                    .height(48.dp)
                                    .testTag("settings_reset_latency_button")
                            ) {
                                Text(text = stringResource(id = R.string.settings_reset_latency))
                            }
                        }
                    }
                }

                // 2. Theme, Keep-Screen-On & Language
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
                            text = stringResource(id = R.string.settings_theme_title),
                            style = MaterialTheme.typography.titleMedium
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            val themeOptions = listOf(
                                ThemePreference.SYSTEM to stringResource(id = R.string.settings_theme_system),
                                ThemePreference.LIGHT to stringResource(id = R.string.settings_theme_light),
                                ThemePreference.DARK to stringResource(id = R.string.settings_theme_dark)
                            )
                            themeOptions.forEach { (pref, label) ->
                                if (settings.themePreference == pref) {
                                    Button(
                                        onClick = { onThemeChange(pref) },
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(48.dp)
                                            .testTag("settings_theme_${pref.name}")
                                    ) {
                                        Text(text = label, style = MaterialTheme.typography.labelLarge)
                                    }
                                } else {
                                    OutlinedButton(
                                        onClick = { onThemeChange(pref) },
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(48.dp)
                                            .testTag("settings_theme_${pref.name}")
                                    ) {
                                        Text(text = label, style = MaterialTheme.typography.labelLarge)
                                    }
                                }
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(id = R.string.settings_keep_screen_on),
                                style = MaterialTheme.typography.bodyLarge,
                                modifier = Modifier.weight(1f)
                            )
                            Switch(
                                checked = settings.keepScreenOn,
                                onCheckedChange = onKeepScreenOnChange,
                                modifier = Modifier.testTag("settings_keep_screen_on_switch")
                            )
                        }

                        Text(
                            text = stringResource(id = R.string.settings_language_title),
                            style = MaterialTheme.typography.titleMedium
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            val langOptions = listOf(
                                AppLanguage.EN to "English",
                                AppLanguage.BN to "বাংলা"
                            )
                            langOptions.forEach { (lang, label) ->
                                if (settings.language == lang) {
                                    Button(
                                        onClick = { onLanguageChange(lang) },
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(48.dp)
                                            .testTag("settings_lang_${lang.name}")
                                    ) {
                                        Text(text = label, style = MaterialTheme.typography.labelLarge)
                                    }
                                } else {
                                    OutlinedButton(
                                        onClick = { onLanguageChange(lang) },
                                        modifier = Modifier
                                            .weight(1f)
                                            .height(48.dp)
                                            .testTag("settings_lang_${lang.name}")
                                    ) {
                                        Text(text = label, style = MaterialTheme.typography.labelLarge)
                                    }
                                }
                            }
                        }
                    }
                }

                // 3. Battery Optimization & OEM Help Card (Xiaomi / Oppo / Vivo / Samsung)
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
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = if (batteryExemptionGranted) {
                                    Icons.Default.CheckCircle
                                } else {
                                    Icons.Default.BatteryAlert
                                },
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = stringResource(id = R.string.settings_battery_title),
                                style = MaterialTheme.typography.titleMedium
                            )
                        }

                        Text(
                            text = stringResource(
                                id = if (batteryExemptionGranted) {
                                    R.string.settings_battery_status_granted
                                } else {
                                    R.string.settings_battery_status_needed
                                }
                            ),
                            style = MaterialTheme.typography.bodyLarge
                        )

                        Button(
                            onClick = {
                                val hostActivity = context.findHostActivity()
                                val targetContext: Context = hostActivity ?: context
                                val directIntent = Intent(
                                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                    "package:${context.packageName}".toUri()
                                ).apply {
                                    if (hostActivity == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                val listIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS).apply {
                                    if (hostActivity == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                val appDetailsIntent = Intent(
                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                    "package:${context.packageName}".toUri()
                                ).apply {
                                    if (hostActivity == null) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                }
                                runCatching { targetContext.startActivity(directIntent) }
                                    .recoverCatching { targetContext.startActivity(listIntent) }
                                    .recoverCatching { targetContext.startActivity(appDetailsIntent) }
                                    .onFailure { e ->
                                        MisuLogger.logError("SETTINGS", "Unable to open battery optimization settings: ${e.message}")
                                    }
                                onRefreshBatteryStatus()
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("settings_open_battery_button")
                        ) {
                            Text(
                                text = stringResource(id = R.string.settings_open_battery_settings),
                                style = MaterialTheme.typography.labelLarge
                            )
                        }

                        Spacer(modifier = Modifier.height(4.dp))

                        Text(
                            text = stringResource(id = R.string.settings_oem_help_title),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = "• " + stringResource(id = R.string.settings_oem_xiaomi),
                            style = MaterialTheme.typography.bodyLarge
                        )
                        Text(
                            text = "• " + stringResource(id = R.string.settings_oem_oppo),
                            style = MaterialTheme.typography.bodyLarge
                        )
                        Text(
                            text = "• " + stringResource(id = R.string.settings_oem_vivo),
                            style = MaterialTheme.typography.bodyLarge
                        )
                        Text(
                            text = "• " + stringResource(id = R.string.settings_oem_samsung),
                            style = MaterialTheme.typography.bodyLarge
                        )
                    }
                }
            }
        }
    }
}

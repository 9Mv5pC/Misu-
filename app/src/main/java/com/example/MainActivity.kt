package com.example

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.content.res.AssetManager
import android.content.res.Configuration
import android.content.res.Resources
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.example.misu.model.AppLanguage
import com.example.misu.model.ClientJoinStep
import com.example.misu.model.ProtocolPhase
import com.example.misu.model.SessionRole
import com.example.misu.model.ThemePreference
import com.example.misu.ui.MisuRoutes
import com.example.misu.ui.MisuViewModel
import com.example.misu.ui.screens.DebugScreen
import com.example.misu.ui.screens.HomeScreen
import com.example.misu.ui.screens.HostScreen
import com.example.misu.ui.screens.JoinScreen
import com.example.misu.ui.screens.PlayerScreen
import com.example.misu.ui.screens.SettingsScreen
import com.example.ui.theme.MyApplicationTheme
import java.util.Locale

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MisuPlayerApp()
        }
    }
}

/**
 * ContextWrapper that preserves the underlying ComponentActivity chain (for ActivityResultRegistryOwner,
 * LifecycleOwner, Window, and startActivity) while delegating resources/assets to a locale-specific configuration context.
 */
private class LocalizedActivityContextWrapper(
    base: Context,
    private val localizedDelegate: Context
) : ContextWrapper(base) {
    override fun getResources(): Resources = localizedDelegate.resources
    override fun getAssets(): AssetManager = localizedDelegate.assets
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@Composable
fun MisuPlayerApp(
    misuViewModel: MisuViewModel = viewModel()
) {
    val sessionState by misuViewModel.sessionState.collectAsStateWithLifecycle()
    val settingsState by misuViewModel.settingsState.collectAsStateWithLifecycle()
    val logEntries by misuViewModel.debugLogs.collectAsStateWithLifecycle()
    val volumeFraction by misuViewModel.volumeFraction.collectAsStateWithLifecycle()
    val baseContext = LocalContext.current
    val activityRegistryOwner = LocalActivityResultRegistryOwner.current

    val isDark = when (settingsState.themePreference) {
        ThemePreference.DARK -> true
        ThemePreference.LIGHT -> false
        ThemePreference.SYSTEM -> isSystemInDarkTheme()
    }

    val localizedContext = remember(baseContext, settingsState.language) {
        val locale = Locale.forLanguageTag(settingsState.language.code)
        Locale.setDefault(locale)
        val config = Configuration(baseContext.resources.configuration)
        config.setLocale(locale)
        val configContext = baseContext.createConfigurationContext(config)
        LocalizedActivityContextWrapper(baseContext, configContext)
    }

    DisposableEffect(baseContext, settingsState.keepScreenOn) {
        val activity = baseContext.findActivity()
        if (settingsState.keepScreenOn) {
            activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        onDispose {
            activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    val safAudioPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            misuViewModel.loadHostSafAudioFile(uri)
        }
    }

    val networkAndNotificationPermsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        misuViewModel.refreshSystemStatus()
    }

    LaunchedEffect(Unit) {
        val permsToRequest = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(Manifest.permission.BLUETOOTH_CONNECT)
                add(Manifest.permission.BLUETOOTH_SCAN)
                add(Manifest.permission.BLUETOOTH_ADVERTISE)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
                add(Manifest.permission.NEARBY_WIFI_DEVICES)
            }
        }.filter { perm ->
            ContextCompat.checkSelfPermission(baseContext, perm) != PackageManager.PERMISSION_GRANTED
        }
        if (permsToRequest.isNotEmpty()) {
            networkAndNotificationPermsLauncher.launch(permsToRequest.toTypedArray())
        }
    }

    val providedValues = if (activityRegistryOwner != null) {
        arrayOf(
            LocalContext provides localizedContext,
            LocalActivityResultRegistryOwner provides activityRegistryOwner
        )
    } else {
        arrayOf(LocalContext provides localizedContext)
    }

    CompositionLocalProvider(*providedValues) {
        MyApplicationTheme(
            darkTheme = isDark,
            dynamicColor = true
        ) {
            val navController = rememberNavController()

            // Automatically navigate client to Player when PLAYING or READY,
            // or back to Home if kicked/session ended while on Player
            LaunchedEffect(sessionState.role, sessionState.phase, sessionState.clientJoinStep, sessionState.isReconnecting) {
                val currentRoute = navController.currentDestination?.route
                if (sessionState.role == SessionRole.CLIENT &&
                    !sessionState.isReconnecting &&
                    (sessionState.phase == ProtocolPhase.PLAYING ||
                        sessionState.phase == ProtocolPhase.READY ||
                        sessionState.phase == ProtocolPhase.PAUSED ||
                        sessionState.clientJoinStep == ClientJoinStep.READY) &&
                    currentRoute == MisuRoutes.JOIN
                ) {
                    navController.navigate(MisuRoutes.PLAYER) {
                        popUpTo(MisuRoutes.HOME)
                        launchSingleTop = true
                    }
                } else if (sessionState.role == SessionRole.NONE && currentRoute == MisuRoutes.PLAYER) {
                    navController.popBackStack(MisuRoutes.HOME, inclusive = false)
                }
            }

            // Navigate straight to PlayerScreen when automatic PAIR_RESUME succeeds on app open
            LaunchedEffect(sessionState.resumeNavigateToPlayerTick) {
                if (sessionState.resumeNavigateToPlayerTick > 0L && sessionState.role == SessionRole.CLIENT) {
                    val currentRoute = navController.currentDestination?.route
                    if (currentRoute != MisuRoutes.PLAYER) {
                        navController.navigate(MisuRoutes.PLAYER) {
                            popUpTo(MisuRoutes.HOME)
                            launchSingleTop = true
                        }
                    }
                }
            }

            NavHost(
                navController = navController,
                startDestination = MisuRoutes.HOME
            ) {
                composable(MisuRoutes.HOME) {
                    HomeScreen(
                        sessionState = sessionState,
                        onHostSessionClick = {
                            navController.navigate(MisuRoutes.HOST)
                        },
                        onJoinSessionClick = {
                            navController.navigate(MisuRoutes.JOIN)
                        },
                        onOpenActivePlayerClick = {
                            navController.navigate(MisuRoutes.PLAYER)
                        },
                        onCancelReconnectClick = misuViewModel::endOrLeaveSession,
                        onOpenSettingsClick = {
                            misuViewModel.refreshSystemStatus()
                            navController.navigate(MisuRoutes.SETTINGS)
                        },
                        onOpenDebugSecretClick = {
                            navController.navigate(MisuRoutes.DEBUG)
                        }
                    )
                }

                composable(MisuRoutes.HOST) {
                    HostScreen(
                        sessionState = sessionState,
                        canStartPlayback = misuViewModel.canHostStartPlayback(
                            forceStartAnyway = sessionState.readyWaitTimedOut
                        ),
                        onEnsureHostSessionStarted = misuViewModel::startHostSession,
                        onRefreshSystemStatus = misuViewModel::refreshSystemStatus,
                        onPickSafAudioClick = {
                            safAudioPickerLauncher.launch(arrayOf("audio/*"))
                        },
                        onRefreshQrAndPinClick = misuViewModel::refreshHostQrAndPin,
                        onToggleJoinWindow = misuViewModel::setJoinWindowOpen,
                        onApproveRequest = misuViewModel::approveJoinRequest,
                        onRejectRequest = misuViewModel::rejectJoinRequest,
                        onKickPeer = misuViewModel::kickPeer,
                        onStartPlayingClick = { forceAnyway: Boolean ->
                            if (!sessionState.isPlaying || sessionState.connectedPeers.isNotEmpty()) {
                                misuViewModel.hostPlaySynchronized(forceStartAnyway = forceAnyway)
                            }
                            navController.navigate(MisuRoutes.PLAYER)
                        },
                        onNavigateBack = {
                            navController.popBackStack()
                        }
                    )
                }

                composable(MisuRoutes.JOIN) {
                    JoinScreen(
                        sessionState = sessionState,
                        onStartNsdDiscovery = misuViewModel::startClientNsdDiscovery,
                        onStopNsdDiscovery = misuViewModel::stopClientNsdDiscovery,
                        onQrScanned = misuViewModel::joinSessionWithQr,
                        onManualPinJoin = misuViewModel::joinSessionWithManualPin,
                        onCancelJoin = {
                            misuViewModel.endOrLeaveSession()
                        },
                        onNavigateBack = {
                            misuViewModel.stopClientNsdDiscovery()
                            navController.popBackStack()
                        }
                    )
                }

                composable(MisuRoutes.PLAYER) {
                    PlayerScreen(
                        sessionState = sessionState,
                        volumeFraction = volumeFraction,
                        onPlayPauseClick = {
                            if (sessionState.isPlaying) {
                                misuViewModel.hostPauseSynchronized()
                            } else {
                                misuViewModel.hostPlaySynchronized(forceStartAnyway = true)
                            }
                        },
                        onSeek = misuViewModel::hostSeekSynchronized,
                        onPreviousClick = misuViewModel::hostSkipPrevious,
                        onNextClick = misuViewModel::hostSkipNext,
                        onCycleRepeatMode = misuViewModel::hostCycleRepeatMode,
                        onSyncClick = misuViewModel::triggerManualSync,
                        onVolumeChange = misuViewModel::setDeviceVolumeFraction,
                        onEndOrLeaveSession = {
                            misuViewModel.endOrLeaveSession()
                            navController.popBackStack(MisuRoutes.HOME, inclusive = false)
                        },
                        onNavigateBack = {
                            navController.popBackStack()
                        }
                    )
                }

                composable(MisuRoutes.SETTINGS) {
                    SettingsScreen(
                        settings = settingsState,
                        batteryExemptionGranted = sessionState.batteryExemptionGranted,
                        onLatencyOffsetChange = misuViewModel::setLatencyOffsetMs,
                        onPlayTestBeepClick = misuViewModel::playHardwareTestBeep,
                        onThemeChange = misuViewModel::setThemePreference,
                        onKeepScreenOnChange = misuViewModel::setKeepScreenOn,
                        onLanguageChange = { lang: AppLanguage ->
                            misuViewModel.setLanguage(lang)
                        },
                        onRefreshBatteryStatus = misuViewModel::refreshSystemStatus,
                        onNavigateBack = {
                            navController.popBackStack()
                        }
                    )
                }

                composable(MisuRoutes.DEBUG) {
                    DebugScreen(
                        sessionState = sessionState,
                        logEntries = logEntries,
                        onTriggerClockSync = misuViewModel::triggerManualSync,
                        onClearLogs = misuViewModel::clearDebugLogs,
                        onNavigateBack = {
                            navController.popBackStack()
                        }
                    )
                }
            }
        }
    }
}

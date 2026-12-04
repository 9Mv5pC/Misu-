package com.example.misu.ui

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.media.AudioManager
import android.net.Uri
import android.os.IBinder
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.misu.data.PersistedSettings
import com.example.misu.data.SettingsRepository
import com.example.misu.model.AppLanguage
import com.example.misu.model.PairingRequest
import com.example.misu.model.QrPairingPayload
import com.example.misu.model.RepeatMode
import com.example.misu.model.SessionState
import com.example.misu.model.ThemePreference
import com.example.misu.player.MisuPlaybackService
import com.example.misu.player.MisuSessionOrchestrator
import com.example.misu.util.HardwareTestBeepGenerator
import com.example.misu.util.MisuLogEntry
import com.example.misu.util.MisuLogger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

object MisuRoutes {
    const val HOME = "home"
    const val HOST = "host"
    const val JOIN = "join"
    const val PLAYER = "player"
    const val SETTINGS = "settings"
    const val DEBUG = "debug"
}

class MisuViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext: Context = application.applicationContext
    private val settingsRepository = SettingsRepository(appContext)

    private var activeOrchestrator: MisuSessionOrchestrator? =
        MisuPlaybackService.sharedOrchestratorFlow.value

    private val _sessionState = MutableStateFlow(activeOrchestrator?.sessionState?.value ?: SessionState())
    val sessionState: StateFlow<SessionState> = _sessionState.asStateFlow()

    private var isServiceBound = false
    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val binder = service as? MisuPlaybackService.LocalBinder ?: return
            activeOrchestrator = binder.getService().orchestrator
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            activeOrchestrator = MisuPlaybackService.sharedOrchestratorFlow.value
        }
    }

    val settingsState: StateFlow<PersistedSettings> = settingsRepository.settingsFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = PersistedSettings()
    )

    val debugLogs: StateFlow<List<MisuLogEntry>> = MisuLogger.logs

    private val audioManager: AudioManager? =
        appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val _volumeFraction = MutableStateFlow(readCurrentVolumeFraction())
    val volumeFraction: StateFlow<Float> = _volumeFraction.asStateFlow()

    init {
        startAndBindMediaSessionService()
        viewModelScope.launch {
            MisuPlaybackService.sharedOrchestratorFlow
                .filterNotNull()
                .collectLatest { serviceOrchestrator ->
                    activeOrchestrator = serviceOrchestrator
                    serviceOrchestrator.sessionState.collect { state ->
                        _sessionState.value = state
                        _volumeFraction.value = state.syncedVolumeFraction
                    }
                }
        }
    }

    private fun startAndBindMediaSessionService() {
        runCatching {
            val bindIntent = Intent(appContext, MisuPlaybackService::class.java).apply {
                action = MisuPlaybackService.ACTION_LOCAL_BIND
            }
            isServiceBound = appContext.bindService(bindIntent, serviceConnection, Context.BIND_AUTO_CREATE)
        }
    }

    private inline fun withOrchestrator(crossinline block: (MisuSessionOrchestrator) -> Unit) {
        val current = activeOrchestrator ?: MisuPlaybackService.sharedOrchestratorFlow.value
        if (current != null) {
            block(current)
        } else {
            viewModelScope.launch {
                val resolved = MisuPlaybackService.sharedOrchestratorFlow.filterNotNull().first()
                activeOrchestrator = resolved
                block(resolved)
            }
        }
    }

    override fun onCleared() {
        if (isServiceBound) {
            runCatching { appContext.unbindService(serviceConnection) }
            isServiceBound = false
        }
        super.onCleared()
    }

    private fun readCurrentVolumeFraction(): Float {
        val am = audioManager ?: return 0.7f
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        return (cur.toFloat() / max.toFloat()).coerceIn(0f, 1f)
    }

    fun setDeviceVolumeFraction(fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        val current = activeOrchestrator ?: MisuPlaybackService.sharedOrchestratorFlow.value
        if (current != null) {
            current.setDeviceOrHostVolumeFraction(clamped)
            return
        }
        val am = audioManager
        if (am == null) {
            _volumeFraction.value = clamped
            return
        }
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val target = (clamped * max).toInt().coerceIn(0, max)
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (target != cur) {
            runCatching {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            }
        }
        _volumeFraction.value = readCurrentVolumeFraction()
    }

    // Host actions
    fun startHostSession() = withOrchestrator { it.startHostSession() }
    fun refreshHostQrAndPin() = withOrchestrator { it.refreshHostQrAndPin() }
    fun setJoinWindowOpen(open: Boolean) = withOrchestrator { it.setJoinWindowOpen(open) }
    fun loadHostSafAudioFile(uri: Uri) = withOrchestrator { it.loadHostSafAudioFile(uri) }
    fun approveJoinRequest(request: PairingRequest) = withOrchestrator { it.approveJoinRequest(request) }
    fun rejectJoinRequest(request: PairingRequest) = withOrchestrator { it.rejectJoinRequest(request) }
    fun kickPeer(deviceId: String) = withOrchestrator { it.kickPeer(deviceId) }
    fun canHostStartPlayback(forceStartAnyway: Boolean = false): Boolean =
        (activeOrchestrator ?: MisuPlaybackService.sharedOrchestratorFlow.value)
            ?.canHostStartPlayback(forceStartAnyway) == true

    // Playback actions
    fun hostPlaySynchronized(forceStartAnyway: Boolean = false) =
        withOrchestrator { it.hostPlaySynchronized(forceStartAnyway) }
    fun hostPauseSynchronized() = withOrchestrator { it.hostPauseSynchronized() }
    fun hostSeekSynchronized(positionMs: Long) = withOrchestrator { it.hostSeekSynchronized(positionMs) }
    fun hostSkipPrevious() = withOrchestrator { it.hostSkipPreviousOrRestart() }
    fun hostSkipNext() = withOrchestrator { it.hostSkipNext() }
    fun hostCycleRepeatMode() = withOrchestrator { it.hostCycleRepeatMode() }
    fun hostSetRepeatMode(mode: RepeatMode) = withOrchestrator { it.hostSetRepeatMode(mode) }
    fun triggerManualSync() = withOrchestrator { it.triggerManualSync() }
    fun endOrLeaveSession() = withOrchestrator { it.endOrLeaveSession() }

    // Client Join actions
    fun startClientNsdDiscovery() = withOrchestrator { it.startClientNsdDiscovery() }
    fun stopClientNsdDiscovery() = withOrchestrator { it.stopClientNsdDiscovery() }
    fun joinSessionWithQr(qr: QrPairingPayload) = withOrchestrator { it.joinSessionWithQr(qr) }
    fun joinSessionWithManualPin(hostIp: String, port: Int, pin: String) =
        withOrchestrator { it.joinSessionWithManualPin(hostIp, port, pin) }
    fun runClientClockSyncBurst() = withOrchestrator { it.triggerManualSync() }

    // Settings actions
    fun setLatencyOffsetMs(offsetMs: Int) {
        viewModelScope.launch {
            settingsRepository.setLatencyOffsetMs(offsetMs)
        }
    }

    fun playHardwareTestBeep() {
        HardwareTestBeepGenerator.playTestBeep(
            scope = viewModelScope,
            latencyOffsetMs = settingsState.value.manualLatencyOffsetMs
        )
    }

    fun setThemePreference(theme: ThemePreference) {
        viewModelScope.launch {
            settingsRepository.setThemePreference(theme)
        }
    }

    fun setKeepScreenOn(keepOn: Boolean) {
        viewModelScope.launch {
            settingsRepository.setKeepScreenOn(keepOn)
        }
    }

    fun setLanguage(language: AppLanguage) {
        viewModelScope.launch {
            settingsRepository.setLanguage(language)
        }
    }

    fun refreshSystemStatus() {
        withOrchestrator {
            val (wifiHeld, wakeHeld) = MisuPlaybackService.instance?.getLockStatus()
                ?: (_sessionState.value.wifiLockHeld to _sessionState.value.wakeLockHeld)
            it.refreshSystemStatus(
                wifiLockHeld = wifiHeld,
                wakeLockHeld = wakeHeld
            )
        }
    }

    fun clearDebugLogs() {
        MisuLogger.clear()
    }
}

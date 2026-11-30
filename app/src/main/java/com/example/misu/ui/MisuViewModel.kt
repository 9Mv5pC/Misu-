package com.example.misu.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.misu.data.PersistedSettings
import com.example.misu.data.SettingsRepository
import com.example.misu.model.AppLanguage
import com.example.misu.model.PairingRequest
import com.example.misu.model.QrPairingPayload
import com.example.misu.model.SessionState
import com.example.misu.model.ThemePreference
import com.example.misu.player.MisuPlaybackService
import com.example.misu.player.MisuSessionOrchestrator
import com.example.misu.util.HardwareTestBeepGenerator
import com.example.misu.util.MisuLogEntry
import com.example.misu.util.MisuLogger
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

    // Reuse MisuPlaybackService orchestrator if already initialized, or fallback until service starts
    private var activeOrchestrator: MisuSessionOrchestrator =
        MisuPlaybackService.sharedOrchestratorFlow.value
            ?: MisuSessionOrchestrator(appContext, viewModelScope, exoPlayerProvider = { null })

    private var stateForwardJob: Job? = null

    private val _sessionState = MutableStateFlow(activeOrchestrator.sessionState.value)
    val sessionState: StateFlow<SessionState> = _sessionState.asStateFlow()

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
        observeOrchestrator(activeOrchestrator)
        startMediaSessionService()
        viewModelScope.launch {
            MisuPlaybackService.sharedOrchestratorFlow.collect { serviceOrchestrator ->
                if (serviceOrchestrator != null && serviceOrchestrator !== activeOrchestrator) {
                    activeOrchestrator = serviceOrchestrator
                    observeOrchestrator(serviceOrchestrator)
                }
            }
        }
    }

    private fun startMediaSessionService() {
        runCatching {
            val intent = Intent(appContext, MisuPlaybackService::class.java)
            appContext.startService(intent)
        }
    }

    private fun observeOrchestrator(orchestrator: MisuSessionOrchestrator) {
        stateForwardJob?.cancel()
        stateForwardJob = viewModelScope.launch {
            orchestrator.sessionState.collect { state ->
                _sessionState.value = state
            }
        }
    }

    private fun readCurrentVolumeFraction(): Float {
        val am = audioManager ?: return 0.7f
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        return (cur.toFloat() / max.toFloat()).coerceIn(0f, 1f)
    }

    fun setDeviceVolumeFraction(fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        val am = audioManager
        if (am == null) {
            _volumeFraction.value = clamped
            return
        }
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val target = (clamped * max).toInt().coerceIn(0, max)
        val current = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (target != current) {
            runCatching {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0)
            }
        }
        _volumeFraction.value = readCurrentVolumeFraction()
    }

    // Host actions
    fun startHostSession() = activeOrchestrator.startHostSession()
    fun refreshHostQrAndPin() = activeOrchestrator.refreshHostQrAndPin()
    fun setJoinWindowOpen(open: Boolean) = activeOrchestrator.setJoinWindowOpen(open)
    fun loadHostSafAudioFile(uri: Uri) = activeOrchestrator.loadHostSafAudioFile(uri)
    fun approveJoinRequest(request: PairingRequest) = activeOrchestrator.approveJoinRequest(request)
    fun rejectJoinRequest(request: PairingRequest) = activeOrchestrator.rejectJoinRequest(request)
    fun kickPeer(deviceId: String) = activeOrchestrator.kickPeer(deviceId)
    fun canHostStartPlayback(forceStartAnyway: Boolean = false): Boolean =
        activeOrchestrator.canHostStartPlayback(forceStartAnyway)

    // Playback actions
    fun hostPlaySynchronized(forceStartAnyway: Boolean = false) =
        activeOrchestrator.hostPlaySynchronized(forceStartAnyway)
    fun hostPauseSynchronized() = activeOrchestrator.hostPauseSynchronized()
    fun hostSeekSynchronized(positionMs: Long) = activeOrchestrator.hostSeekSynchronized(positionMs)
    fun hostSkipPrevious() = activeOrchestrator.hostSkipPreviousOrRestart()
    fun hostSkipNext() = activeOrchestrator.hostSkipNext()
    fun endOrLeaveSession() = activeOrchestrator.endOrLeaveSession()

    // Client Join actions
    fun startClientNsdDiscovery() = activeOrchestrator.startClientNsdDiscovery()
    fun stopClientNsdDiscovery() = activeOrchestrator.stopClientNsdDiscovery()
    fun joinSessionWithQr(qr: QrPairingPayload) = activeOrchestrator.joinSessionWithQr(qr)
    fun joinSessionWithManualPin(hostIp: String, port: Int, pin: String) =
        activeOrchestrator.joinSessionWithManualPin(hostIp, port, pin)
    fun runClientClockSyncBurst() = activeOrchestrator.startClientClockSyncBurst()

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
        activeOrchestrator.refreshSystemStatus(
            wifiLockHeld = _sessionState.value.wifiLockHeld,
            wakeLockHeld = _sessionState.value.wakeLockHeld
        )
    }

    fun clearDebugLogs() {
        MisuLogger.clear()
    }
}

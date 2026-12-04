package com.example.misu.coresync

import android.os.SystemClock
import com.example.misu.model.DriftActionReport
import com.example.misu.model.MessageType
import com.example.misu.model.ProtocolPhase
import com.example.misu.util.MisuLogger
import kotlin.math.abs

/**
 * Monotonic time source abstraction (§4).
 * Uses SystemClock.elapsedRealtimeNanos() only; injectable for unit tests
 * (the controllable test clock lives in src/test, never in production).
 */
interface MonotonicClock {
    fun elapsedRealtimeNanos(): Long
    fun elapsedRealtimeMs(): Long = elapsedRealtimeNanos() / 1_000_000L
}

object SystemMonotonicClock : MonotonicClock {
    override fun elapsedRealtimeNanos(): Long = SystemClock.elapsedRealtimeNanos()
}

/**
 * NTP-style four-timestamp ping sample (§4):
 * offset = ((t1 - t0) + (t2 - t3)) / 2
 * rtt    = (t3 - t0) - (t2 - t1)
 */
data class PingSample(
    val t0ClientSendNanos: Long,
    val t1HostReceiveNanos: Long,
    val t2HostSendNanos: Long,
    val t3ClientReceiveNanos: Long
) {
    val offsetNanos: Long
        get() = ((t1HostReceiveNanos - t0ClientSendNanos) + (t2HostSendNanos - t3ClientReceiveNanos)) / 2L

    val rttNanos: Long
        get() = (t3ClientReceiveNanos - t0ClientSendNanos) - (t2HostSendNanos - t1HostReceiveNanos)

    val offsetMs: Double
        get() = offsetNanos / 1_000_000.0

    val rttMs: Double
        get() = rttNanos / 1_000_000.0
}

/**
 * ClockSyncEngine (§4):
 * Collects 15 ping samples, keeps the lowest-RTT sample, and re-syncs every 30s.
 */
class ClockSyncEngine(
    private val clock: MonotonicClock = SystemMonotonicClock,
    private val maxWindowSize: Int = 15
) {
    private val samples = ArrayDeque<PingSample>(maxWindowSize)
    var lastSyncTimestampNanos: Long = 0L
        private set

    @Synchronized
    fun recordSample(sample: PingSample): PingSample {
        val isValidSample = sample.t0ClientSendNanos >= 0L &&
            sample.t1HostReceiveNanos >= 0L &&
            sample.t2HostSendNanos >= sample.t1HostReceiveNanos &&
            sample.t3ClientReceiveNanos >= sample.t0ClientSendNanos &&
            sample.rttNanos >= 0L
        if (isValidSample) {
            if (samples.size >= maxWindowSize) {
                samples.removeFirst()
            }
            samples.addLast(sample)
            lastSyncTimestampNanos = clock.elapsedRealtimeNanos()
        }
        return bestSample() ?: sample
    }

    @Synchronized
    fun bestSample(): PingSample? = samples.minByOrNull { it.rttNanos }

    @Synchronized
    fun currentOffsetNanos(): Long = bestSample()?.offsetNanos ?: 0L

    @Synchronized
    fun currentOffsetMs(): Double = bestSample()?.offsetMs ?: 0.0

    @Synchronized
    fun minRttMs(): Double = bestSample()?.rttMs ?: 0.0

    @Synchronized
    fun sampleCount(): Int = samples.size

    @Synchronized
    fun clear() {
        samples.clear()
        lastSyncTimestampNanos = 0L
    }

    /**
     * Converts a scheduled Host monotonic timestamp to local Client monotonic time:
     * localTargetNanos = startAtHostTime - offset - (hardwareLatency + manualLatency)
     */
    @Synchronized
    fun hostTimeToLocalTargetNanos(
        startAtHostTimeNanos: Long,
        hardwareOutputLatencyMs: Int = 0,
        manualLatencyOffsetMs: Int = 0
    ): Long {
        val totalLatencyNanos = (hardwareOutputLatencyMs + manualLatencyOffsetMs) * 1_000_000L
        return startAtHostTimeNanos - currentOffsetNanos() - totalLatencyNanos
    }

    @Synchronized
    fun needsPeriodicResync(nowNanos: Long = clock.elapsedRealtimeNanos()): Boolean {
        if (samples.isEmpty()) return true
        return (nowNanos - lastSyncTimestampNanos) >= 30_000_000_000L
    }
}

/**
 * DriftController (§4):
 * - Under 20 ms: ignore (1.00f), with hysteresis exit threshold at 10 ms
 * - 20..200 ms: adjust speed within 0.99f..1.01f
 * - Over 200 ms: trigger hard seek
 */
class DriftController(
    private val enterCorrectionThresholdMs: Double = 20.0,
    private val exitHysteresisThresholdMs: Double = 10.0,
    private val hardSeekThresholdMs: Double = 200.0
) {
    var isCurrentlyAdjustingSpeed: Boolean = false
        private set

    fun reset() {
        isCurrentlyAdjustingSpeed = false
    }

    fun evaluateDrift(
        expectedHostPositionMs: Double,
        actualClientPositionMs: Double
    ): DriftActionReport {
        val driftMs = expectedHostPositionMs - actualClientPositionMs
        val absDrift = abs(driftMs)

        if (absDrift > hardSeekThresholdMs) {
            isCurrentlyAdjustingSpeed = false
            return DriftActionReport(
                driftMs = driftMs,
                actionTaken = "HARD_SEEK (>200ms)",
                targetSpeed = 1.00f,
                triggeredHardSeek = true
            )
        }

        val threshold = if (isCurrentlyAdjustingSpeed) {
            exitHysteresisThresholdMs
        } else {
            enterCorrectionThresholdMs
        }

        return if (absDrift >= threshold) {
            isCurrentlyAdjustingSpeed = true
            val speed = if (driftMs > 0) 1.01f else 0.99f
            DriftActionReport(
                driftMs = driftMs,
                actionTaken = if (driftMs > 0) "SPEED_UP_1.01x" else "SLOW_DOWN_0.99x",
                targetSpeed = speed,
                triggeredHardSeek = false
            )
        } else {
            isCurrentlyAdjustingSpeed = false
            DriftActionReport(
                driftMs = driftMs,
                actionTaken = "SYNCED (<20ms)",
                targetSpeed = 1.00f,
                triggeredHardSeek = false
            )
        }
    }
}

/**
 * Explicit Protocol State Machine (§5):
 * Idle -> Pairing -> Loading -> Ready -> Playing/Paused -> Error
 * Rejects illegal transitions and ignores duplicate/old sequence numbers or epochs.
 */
class MisuProtocolStateMachine(initialPhase: ProtocolPhase = ProtocolPhase.IDLE) {
    var currentPhase: ProtocolPhase = initialPhase
        private set

    var currentEpoch: Int = 1
        private set

    var lastProcessedSequence: Long = 0L
        private set

    @Synchronized
    fun transitionTo(next: ProtocolPhase): Boolean {
        if (currentPhase == next) return true
        val allowed = when (currentPhase) {
            ProtocolPhase.IDLE -> next in setOf(ProtocolPhase.PAIRING, ProtocolPhase.LOADING, ProtocolPhase.ERROR)
            ProtocolPhase.PAIRING -> next in setOf(ProtocolPhase.LOADING, ProtocolPhase.READY, ProtocolPhase.IDLE, ProtocolPhase.ERROR)
            ProtocolPhase.LOADING -> next in setOf(ProtocolPhase.READY, ProtocolPhase.ERROR, ProtocolPhase.IDLE)
            ProtocolPhase.READY -> next in setOf(ProtocolPhase.PLAYING, ProtocolPhase.PAUSED, ProtocolPhase.LOADING, ProtocolPhase.ERROR, ProtocolPhase.IDLE)
            ProtocolPhase.PLAYING -> next in setOf(ProtocolPhase.PAUSED, ProtocolPhase.READY, ProtocolPhase.LOADING, ProtocolPhase.ERROR, ProtocolPhase.IDLE)
            ProtocolPhase.PAUSED -> next in setOf(ProtocolPhase.PLAYING, ProtocolPhase.READY, ProtocolPhase.LOADING, ProtocolPhase.ERROR, ProtocolPhase.IDLE)
            ProtocolPhase.ERROR -> next in setOf(ProtocolPhase.IDLE, ProtocolPhase.PAIRING, ProtocolPhase.LOADING)
        }
        val fromName = currentPhase.name
        if (allowed) {
            currentPhase = next
        }
        MisuLogger.logState(fromName, next.name, allowed)
        return allowed
    }

    @Synchronized
    fun acceptMessage(sequenceNumber: Long, sessionEpoch: Int, type: MessageType): Boolean {
        if (sessionEpoch < currentEpoch) {
            MisuLogger.logSecurity(false, "EPOCH_CHECK", "Rejected old epoch $sessionEpoch < $currentEpoch")
            return false
        }
        if (sessionEpoch > currentEpoch) {
            currentEpoch = sessionEpoch
            lastProcessedSequence = 0L
        }
        if (sequenceNumber <= lastProcessedSequence) {
            MisuLogger.logSecurity(false, "SEQ_CHECK", "Rejected duplicate/old seq $sequenceNumber <= $lastProcessedSequence")
            return false
        }
        lastProcessedSequence = sequenceNumber

        return when (type) {
            MessageType.PAIR_QR_CHALLENGE,
            MessageType.PAIR_PAKE_INIT -> transitionTo(ProtocolPhase.PAIRING)
            MessageType.LOAD -> transitionTo(ProtocolPhase.LOADING)
            MessageType.READY -> transitionTo(ProtocolPhase.READY)
            MessageType.PLAY -> {
                if (currentPhase == ProtocolPhase.READY || currentPhase == ProtocolPhase.PAUSED || currentPhase == ProtocolPhase.PLAYING) {
                    transitionTo(ProtocolPhase.PLAYING)
                } else {
                    MisuLogger.logState(currentPhase.name, ProtocolPhase.PLAYING.name, false)
                    false
                }
            }
            MessageType.PAUSE -> {
                if (currentPhase == ProtocolPhase.PLAYING || currentPhase == ProtocolPhase.PAUSED) {
                    transitionTo(ProtocolPhase.PAUSED)
                } else {
                    MisuLogger.logState(currentPhase.name, ProtocolPhase.PAUSED.name, false)
                    false
                }
            }
            MessageType.KICK -> transitionTo(ProtocolPhase.IDLE)
            MessageType.ERROR -> transitionTo(ProtocolPhase.ERROR)
            else -> true
        }
    }

    @Synchronized
    fun rotateEpoch(): Int {
        currentEpoch += 1
        lastProcessedSequence = 0L
        return currentEpoch
    }

    @Synchronized
    fun syncEpoch(newEpoch: Int): Int {
        if (newEpoch > currentEpoch) {
            currentEpoch = newEpoch
            lastProcessedSequence = 0L
        }
        return currentEpoch
    }

    @Synchronized
    fun reset() {
        currentPhase = ProtocolPhase.IDLE
        currentEpoch = 1
        lastProcessedSequence = 0L
    }
}

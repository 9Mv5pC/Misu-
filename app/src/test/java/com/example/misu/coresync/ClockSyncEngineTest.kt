package com.example.misu.coresync

import com.example.misu.model.MessageType
import com.example.misu.model.ProtocolPhase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ClockSyncEngineTest {

    @Test
    fun `rejects invalid or negative timestamps and keeps valid lowest RTT sample`() {
        val clock = FakeMonotonicClock(initialNanos = 5_000_000_000L)
        val engine = ClockSyncEngine(clock = clock, maxWindowSize = 15)

        // Invalid: t2 < t1 (host clock went backwards)
        engine.recordSample(
            PingSample(
                t0ClientSendNanos = 1_000_000_000L,
                t1HostReceiveNanos = 1_050_000_000L,
                t2HostSendNanos = 1_040_000_000L,
                t3ClientReceiveNanos = 1_100_000_000L
            )
        )
        assertEquals(0, engine.sampleCount())
        assertNull(engine.bestSample())

        // Invalid: t3 < t0 (negative RTT)
        engine.recordSample(
            PingSample(
                t0ClientSendNanos = 1_000_000_000L,
                t1HostReceiveNanos = 1_010_000_000L,
                t2HostSendNanos = 1_012_000_000L,
                t3ClientReceiveNanos = 999_000_000L
            )
        )
        assertEquals(0, engine.sampleCount())

        // Valid sample: true offset = +25 ms, RTT = 4 ms
        engine.recordSample(
            PingSample(
                t0ClientSendNanos = 2_000_000_000L,
                t1HostReceiveNanos = 2_027_000_000L,
                t2HostSendNanos = 2_028_000_000L,
                t3ClientReceiveNanos = 2_005_000_000L
            )
        )
        assertEquals(1, engine.sampleCount())
        assertEquals(4.0, engine.minRttMs(), 0.001)
        assertEquals(25.0, engine.currentOffsetMs(), 0.001)
    }

    @Test
    fun `sliding window evicts oldest samples when exceeding maxWindowSize`() {
        val clock = FakeMonotonicClock(initialNanos = 1_000_000_000L)
        val engine = ClockSyncEngine(clock = clock, maxWindowSize = 15)

        // First sample has super-low RTT = 1ms, offset = +100ms
        engine.recordSample(
            PingSample(
                t0ClientSendNanos = 100_000_000L,
                t1HostReceiveNanos = 200_500_000L,
                t2HostSendNanos = 201_000_000L,
                t3ClientReceiveNanos = 101_500_000L
            )
        )
        assertEquals(100.0, engine.currentOffsetMs(), 0.001)

        // Push 15 newer samples with RTT = 10ms, offset = +40ms -> evicts sample #0
        repeat(15) { idx ->
            val t0 = (idx + 2) * 100_000_000L
            engine.recordSample(
                PingSample(
                    t0ClientSendNanos = t0,
                    t1HostReceiveNanos = t0 + 45_000_000L,
                    t2HostSendNanos = t0 + 46_000_000L,
                    t3ClientReceiveNanos = t0 + 11_000_000L
                )
            )
        }
        assertEquals(15, engine.sampleCount())
        assertEquals(10.0, engine.minRttMs(), 0.001)
        assertEquals(40.0, engine.currentOffsetMs(), 0.001)
    }

    @Test
    fun `hostTimeToLocalTargetNanos accounts for offset, hardware latency, and manual offset`() {
        val clock = FakeMonotonicClock(initialNanos = 10_000_000_000L)
        val engine = ClockSyncEngine(clock = clock)

        // Host clock is +50 ms ahead of Client clock (offset = +50_000_000 ns)
        engine.recordSample(
            PingSample(
                t0ClientSendNanos = 1_000_000_000L,
                t1HostReceiveNanos = 1_052_000_000L,
                t2HostSendNanos = 1_053_000_000L,
                t3ClientReceiveNanos = 1_005_000_000L
            )
        )
        assertEquals(50_000_000L, engine.currentOffsetNanos())

        // Scheduled Host playback time = 10_300 ms
        // Local equivalent without latency = 10_300 - 50 = 10_250 ms
        // With hardwareLatency=20ms and manualOffset=+15ms -> local target = 10_215 ms
        val localTargetNanos = engine.hostTimeToLocalTargetNanos(
            startAtHostTimeNanos = 10_300_000_000L,
            hardwareOutputLatencyMs = 20,
            manualLatencyOffsetMs = 15
        )
        assertEquals(10_215_000_000L, localTargetNanos)

        // With negative manual offset (-20ms) cancelling hardware latency (20ms) -> 10_250 ms
        val cancelledTargetNanos = engine.hostTimeToLocalTargetNanos(
            startAtHostTimeNanos = 10_300_000_000L,
            hardwareOutputLatencyMs = 20,
            manualLatencyOffsetMs = -20
        )
        assertEquals(10_250_000_000L, cancelledTargetNanos)
    }

    @Test
    fun `needsPeriodicResync fires at exactly 30 seconds and resets after clear`() {
        val clock = FakeMonotonicClock(initialNanos = 1_000_000_000L)
        val engine = ClockSyncEngine(clock = clock)

        assertTrue(engine.needsPeriodicResync())

        engine.recordSample(
            PingSample(
                t0ClientSendNanos = 1_000_000_000L,
                t1HostReceiveNanos = 1_001_000_000L,
                t2HostSendNanos = 1_002_000_000L,
                t3ClientReceiveNanos = 1_003_000_000L
            )
        )
        assertFalse(engine.needsPeriodicResync())

        clock.advanceByMs(29_999L)
        assertFalse(engine.needsPeriodicResync())

        clock.advanceByMs(1L)
        assertTrue(engine.needsPeriodicResync())

        engine.clear()
        assertEquals(0, engine.sampleCount())
        assertTrue(engine.needsPeriodicResync())
    }

    @Test
    fun `driftController reset clears hysteresis state and stateMachine syncEpoch handles multi-step jumps`() {
        val drift = DriftController()
        val r1 = drift.evaluateDrift(expectedHostPositionMs = 10_040.0, actualClientPositionMs = 10_000.0)
        assertEquals(1.01f, r1.targetSpeed, 0.0001f)
        assertTrue(drift.isCurrentlyAdjustingSpeed)

        drift.reset()
        assertFalse(drift.isCurrentlyAdjustingSpeed)

        // Now +15ms is below 20ms entry threshold -> stays 1.00f
        val r2 = drift.evaluateDrift(expectedHostPositionMs = 10_015.0, actualClientPositionMs = 10_000.0)
        assertEquals(1.00f, r2.targetSpeed, 0.0001f)

        val sm = MisuProtocolStateMachine(ProtocolPhase.READY)
        assertTrue(sm.acceptMessage(sequenceNumber = 10L, sessionEpoch = 1, type = MessageType.PLAY))
        assertEquals(3, sm.syncEpoch(3))
        assertEquals(0L, sm.lastProcessedSequence)
        // Sequence 1 in epoch 3 is accepted even though previous epoch was at seq 10
        assertTrue(sm.acceptMessage(sequenceNumber = 1L, sessionEpoch = 3, type = MessageType.PAUSE))
        // Epoch 2 is older than current epoch 3 and must be rejected
        assertFalse(sm.acceptMessage(sequenceNumber = 2L, sessionEpoch = 2, type = MessageType.PLAY))

        // Late-joiner READY -> PAUSED -> PLAYING transitions must succeed
        val lateJoinSm = MisuProtocolStateMachine(ProtocolPhase.READY)
        assertTrue(lateJoinSm.transitionTo(ProtocolPhase.PAUSED))
        assertEquals(ProtocolPhase.PAUSED, lateJoinSm.currentPhase)
        assertTrue(lateJoinSm.acceptMessage(sequenceNumber = 1L, sessionEpoch = 1, type = MessageType.PLAY))
        assertEquals(ProtocolPhase.PLAYING, lateJoinSm.currentPhase)
    }

    @Test
    fun `clockSyncEngine is thread-safe under concurrent reads and writes`() {
        val clock = FakeMonotonicClock(initialNanos = 1_000_000_000L)
        val engine = ClockSyncEngine(clock = clock, maxWindowSize = 15)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val writer = pool.submit {
                repeat(500) { i ->
                    val base = (i + 1) * 1_000_000L
                    engine.recordSample(
                        PingSample(
                            t0ClientSendNanos = base,
                            t1HostReceiveNanos = base + 5_000_000L,
                            t2HostSendNanos = base + 5_500_000L,
                            t3ClientReceiveNanos = base + 2_500_000L
                        )
                    )
                }
            }
            val reader = pool.submit {
                repeat(500) {
                    engine.hostTimeToLocalTargetNanos(5_000_000_000L, 20, 0)
                    engine.needsPeriodicResync(clock.elapsedRealtimeNanos())
                    engine.currentOffsetMs()
                }
            }
            writer.get(5, TimeUnit.SECONDS)
            reader.get(5, TimeUnit.SECONDS)
            assertEquals(15, engine.sampleCount())
        } finally {
            pool.shutdownNow()
        }
    }
}

package com.flamors.tx

import com.flamors.protocol.OpticalSignalDecoder
import com.flamors.protocol.PacketFramer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TxLoopEngineTest {

    private class FakeClock(var nowNs: Long = 0L) : TxLoopEngine.TxClock {
        override fun nanoTime(): Long = nowNs

        override fun waitUntilNanoTime(targetNs: Long, isCancelled: () -> Boolean) {
            if (!isCancelled() && targetNs > nowNs) {
                nowNs = targetNs
            }
        }
    }

    private class RecordingTorch(private val clock: FakeClock) : TxLoopEngine.TorchBackend {
        val transitions = mutableListOf<Pair<Long, Boolean>>()
        var currentState: Boolean = false
            private set

        override fun setTorch(enabled: Boolean) {
            currentState = enabled
            transitions.add(clock.nowNs to enabled)
        }
    }

    @Test
    fun singleShotTransmitsOnceSkipsRedundantCallsAndTurnsTorchOff() {
        val clock = FakeClock()
        val torch = RecordingTorch(clock)
        val engine = TxLoopEngine(torch, clock)
        val packet = PacketFramer.encodeMessage("OK")
        val states = mutableListOf<FlashlightTransmitter.TxState>()

        val result = engine.execute(
            packet = packet,
            bitDurationMs = 100,
            repeatLoop = false,
            isCancelled = { false },
            onStateChanged = { states.add(it) }
        )

        assertTrue(result.completedSuccessfully)
        assertEquals(1, result.completedCycles)
        assertNull(result.errorMessage)
        assertFalse("Torch must be OFF after transmission", torch.currentState)
        assertEquals("TRANSMITTED", states.last().currentPhase)
        assertFalse(states.last().isTransmitting)
        assertFalse(states.last().isLooping)

        // Verify no two consecutive torch calls (after initial dark baseline) have identical state
        val activeTransitions = torch.transitions.drop(1) // drop initial pre-sync setTorchSafe(false)
        for (i in 1 until activeTransitions.size) {
            if (i < activeTransitions.lastIndex) {
                assertTrue(
                    "Redundant torch transition at index $i",
                    activeTransitions[i].second != activeTransitions[i - 1].second
                )
            }
        }
    }

    @Test
    fun loopModeRepeatsWithInterFrameDarkPauseUntilCancelled() {
        val clock = FakeClock()
        val torch = RecordingTorch(clock)
        val engine = TxLoopEngine(torch, clock)
        val packet = PacketFramer.encodeMessage("SOS")
        val states = mutableListOf<FlashlightTransmitter.TxState>()
        var cancelled = false
        val completedCycleCallbacks = mutableListOf<Int>()

        val result = engine.execute(
            packet = packet,
            bitDurationMs = 100,
            repeatLoop = true,
            interFramePauseMs = 500L,
            isCancelled = { cancelled },
            onStateChanged = { states.add(it) },
            onCycleCompleted = { count ->
                completedCycleCallbacks.add(count)
                if (count >= 3) {
                    cancelled = true
                }
            }
        )

        assertTrue(result.completedSuccessfully)
        assertEquals(3, result.completedCycles)
        assertEquals(listOf(1, 2, 3), completedCycleCallbacks)
        assertFalse("Torch must be OFF after loop stop", torch.currentState)

        val pauseStates = states.filter { it.currentPhase == "PAUSE" }
        assertEquals("Should have 2 inter-frame pauses between 3 cycles", 2, pauseStates.size)
        assertTrue(pauseStates.all { !it.torchOn && it.isLooping })

        val finalState = states.last()
        assertEquals("STOPPED", finalState.currentPhase)
        assertFalse(finalState.isTransmitting)
        assertFalse(finalState.isLooping)
        assertEquals(3, finalState.completedCycles)
    }

    @Test
    fun cancelMidFrameAbortsCleanlyAndTurnsTorchOff() {
        val clock = FakeClock()
        val torch = RecordingTorch(clock)
        val engine = TxLoopEngine(torch, clock)
        val packet = PacketFramer.encodeMessage("ABORT TEST")
        val states = mutableListOf<FlashlightTransmitter.TxState>()
        var cancelled = false

        val result = engine.execute(
            packet = packet,
            bitDurationMs = 100,
            repeatLoop = true,
            isCancelled = { cancelled },
            onStateChanged = { st ->
                states.add(st)
                if (st.currentPhase == "PAYLOAD") {
                    cancelled = true
                }
            }
        )

        assertFalse(result.completedSuccessfully)
        assertEquals(0, result.completedCycles)
        assertFalse("Torch must be OFF after mid-frame abort", torch.currentState)
        assertEquals("ABORTED", states.last().currentPhase)
        assertFalse(states.last().isTransmitting)
    }

    @Test
    fun cancelDuringInterFramePauseStopsWithoutStartingNextCycle() {
        val clock = FakeClock()
        val torch = RecordingTorch(clock)
        val engine = TxLoopEngine(torch, clock)
        val packet = PacketFramer.encodeMessage("HI")
        val states = mutableListOf<FlashlightTransmitter.TxState>()
        var cancelled = false

        val result = engine.execute(
            packet = packet,
            bitDurationMs = 100,
            repeatLoop = true,
            interFramePauseMs = 500L,
            isCancelled = { cancelled },
            onStateChanged = { st ->
                states.add(st)
                if (st.currentPhase == "PAUSE" && st.completedCycles == 2) {
                    cancelled = true
                }
            }
        )

        assertTrue(result.completedSuccessfully)
        assertEquals(2, result.completedCycles)
        assertEquals(2, states.last().currentCycle)
        assertEquals("STOPPED", states.last().currentPhase)
        assertFalse(torch.currentState)
    }

    @Test
    fun loopModeOutputDecodesMultiplePacketsCleanlyInOpticalSignalDecoder() {
        val message = "BEACON 42"
        val clock = FakeClock()
        val torch = RecordingTorch(clock)
        val engine = TxLoopEngine(torch, clock)
        val packet = PacketFramer.encodeMessage(message)
        var cancelled = false

        val result = engine.execute(
            packet = packet,
            bitDurationMs = 100,
            repeatLoop = true,
            interFramePauseMs = 500L,
            isCancelled = { cancelled },
            onStateChanged = {},
            onCycleCompleted = { count ->
                if (count >= 3) cancelled = true
            }
        )
        assertEquals(3, result.completedCycles)

        // Replay the recorded torch timeline at 60 FPS through OpticalSignalDecoder
        val decoder = OpticalSignalDecoder()
        val received = mutableListOf<String>()
        val endNs = clock.nowNs + 200_000_000L
        val framePeriodNs = 16_666_667L

        var transIdx = 0
        var torchOn = false
        var ts = 0L
        while (ts <= endNs) {
            while (transIdx < torch.transitions.size && torch.transitions[transIdx].first <= ts) {
                torchOn = torch.transitions[transIdx].second
                transIdx++
            }
            val luma = if (torchOn) 235f else 6f
            val res = decoder.processSample(ts, luma)
            for (event in res.events) {
                if (event is OpticalSignalDecoder.Event.PacketReceived) {
                    received.add(event.message)
                }
            }
            ts += framePeriodNs
        }

        assertEquals(listOf(message, message, message), received)
    }
}

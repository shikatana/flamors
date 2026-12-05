package com.flamors.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class OpticalSignalDecoderTest {

    private data class SimConfig(
        val bitDurationMs: Int = 100,
        val txBitDurationMs: Double = bitDurationMs.toDouble(),
        val fps: Double = 60.0,
        val baseLuma: Float = 4f,
        val torchDeltaLuma: Float = 180f,
        val ambientDriftAmplitude: Float = 0f,
        val noiseAmplitude: Float = 0f,
        val seed: Int = 42,
        val leadingDarkMs: Long = 350L,
        val trailingDarkMs: Long = 450L
    )

    private fun simulatePacket(
        halfBits: BooleanArray,
        config: SimConfig,
        decoder: OpticalSignalDecoder = OpticalSignalDecoder(bitDurationMs = config.bitDurationMs),
        startTimeNs: Long = 1_000_000_000L
    ): List<OpticalSignalDecoder.Event> {
        val random = Random(config.seed)
        val halfBitNs = (config.txBitDurationMs * 500_000.0).toLong()
        val framePeriodNs = (1_000_000_000.0 / config.fps).toLong()
        val txStartNs = startTimeNs + config.leadingDarkMs * 1_000_000L
        val txEndNs = txStartNs + halfBits.size * halfBitNs
        val simEndNs = txEndNs + config.trailingDarkMs * 1_000_000L

        val allEvents = mutableListOf<OpticalSignalDecoder.Event>()
        var t = startTimeNs
        while (t <= simEndNs) {
            val isTorchOn = if (t in txStartNs until txEndNs) {
                val chipIndex = ((t - txStartNs) / halfBitNs).toInt().coerceIn(0, halfBits.lastIndex)
                halfBits[chipIndex]
            } else {
                false
            }

            val elapsedSec = (t - startTimeNs) / 1_000_000_000.0
            val drift = config.ambientDriftAmplitude * sin(2.0 * PI * 0.15 * elapsedSec).toFloat()
            val noise = if (config.noiseAmplitude > 0f) {
                (random.nextFloat() * 2f - 1f) * config.noiseAmplitude
            } else {
                0f
            }

            val luma = (config.baseLuma + drift + (if (isTorchOn) config.torchDeltaLuma else 0f) + noise)
                .coerceIn(0f, 255f)

            val res = decoder.processSample(t, luma)
            allEvents.addAll(res.events)
            t += framePeriodNs
        }
        return allEvents
    }

    @Test
    fun decodesMessageAtDefault100msAnd60Fps() {
        val message = "FLAMORS OK"
        val packet = PacketFramer.encodeMessage(message)
        val events = simulatePacket(packet.manchesterHalfBits, SimConfig(bitDurationMs = 100, fps = 60.0))

        val received = events.filterIsInstance<OpticalSignalDecoder.Event.PacketReceived>()
        assertEquals(1, received.size)
        assertEquals(message, received.first().message)
    }

    @Test
    fun decodesMessageAt30FpsFallback() {
        val message = "NIGHT 30FPS"
        val packet = PacketFramer.encodeMessage(message)
        val events = simulatePacket(packet.manchesterHalfBits, SimConfig(bitDurationMs = 100, fps = 30.0))

        val received = events.filterIsInstance<OpticalSignalDecoder.Event.PacketReceived>()
        assertEquals(1, received.size)
        assertEquals(message, received.first().message)
    }

    @Test
    fun decodesAcrossFullConfigurableBitDurationRange() {
        val durations = listOf(50, 75, 100, 150, 250)
        for (bitMs in durations) {
            val msg = "RATE-$bitMs"
            val packet = PacketFramer.encodeMessage(msg)
            val events = simulatePacket(
                packet.manchesterHalfBits,
                SimConfig(bitDurationMs = bitMs, fps = 60.0)
            )
            val received = events.filterIsInstance<OpticalSignalDecoder.Event.PacketReceived>()
            assertEquals("Failed at bitDurationMs=$bitMs", 1, received.size)
            assertEquals(msg, received.first().message)
        }
    }

    @Test
    fun decodesUnderAmbientLightDriftAndSensorNoise() {
        val message = "DISTANT BEACON 42"
        val packet = PacketFramer.encodeMessage(message)
        val events = simulatePacket(
            packet.manchesterHalfBits,
            SimConfig(
                bitDurationMs = 100,
                fps = 60.0,
                baseLuma = 35f,
                torchDeltaLuma = 32f,
                ambientDriftAmplitude = 20f,
                noiseAmplitude = 3.5f
            )
        )

        val received = events.filterIsInstance<OpticalSignalDecoder.Event.PacketReceived>()
        assertEquals(1, received.size)
        assertEquals(message, received.first().message)
    }

    @Test
    fun pllToleratesTenPercentClockDrift() {
        val message = "PLL SYNC"
        val packet = PacketFramer.encodeMessage(message)

        // +10% slower TX (110 ms/bit vs 100 ms/bit RX)
        val slowEvents = simulatePacket(
            packet.manchesterHalfBits,
            SimConfig(bitDurationMs = 100, txBitDurationMs = 110.0, fps = 60.0)
        )
        assertEquals(
            message,
            slowEvents.filterIsInstance<OpticalSignalDecoder.Event.PacketReceived>().single().message
        )

        // -10% faster TX (90 ms/bit vs 100 ms/bit RX)
        val fastEvents = simulatePacket(
            packet.manchesterHalfBits,
            SimConfig(bitDurationMs = 100, txBitDurationMs = 90.0, fps = 60.0)
        )
        assertEquals(
            message,
            fastEvents.filterIsInstance<OpticalSignalDecoder.Event.PacketReceived>().single().message
        )
    }

    @Test
    fun decodesUnicodeAndBothTrailingBitPolarities() {
        // Test multiple messages so CRC-8 ends in both 0 and 1 bits
        val messages = listOf("", "A", "B", "C", "Merhaba 🌙", "SOS 123")
        for (msg in messages) {
            val packet = PacketFramer.encodeMessage(msg)
            val events = simulatePacket(packet.manchesterHalfBits, SimConfig(bitDurationMs = 100, fps = 60.0))
            val received = events.filterIsInstance<OpticalSignalDecoder.Event.PacketReceived>()
            assertEquals("Failed for message '$msg'", 1, received.size)
            assertEquals(msg, received.first().message)
        }
    }

    @Test
    fun emitsCrcErrorWhenPayloadBitIsCorrupted() {
        val packet = PacketFramer.encodeMessage("SECRET")
        val corruptedRaw = packet.rawFrameBytes.copyOf()
        // Flip a payload bit without updating CRC
        corruptedRaw[3] = (corruptedRaw[3].toInt() xor 0x04).toByte()
        val corruptedHalfBits = ManchesterCodec.encodeBytes(corruptedRaw)

        val events = simulatePacket(corruptedHalfBits, SimConfig(bitDurationMs = 100, fps = 60.0))

        assertTrue(events.filterIsInstance<OpticalSignalDecoder.Event.PacketReceived>().isEmpty())
        assertEquals(1, events.filterIsInstance<OpticalSignalDecoder.Event.CrcError>().size)
    }

    @Test
    fun decodesBackToBackPacketsOnSameDecoderInstance() {
        val decoder = OpticalSignalDecoder(bitDurationMs = 100)
        val p1 = PacketFramer.encodeMessage("FIRST")
        val p2 = PacketFramer.encodeMessage("SECOND")

        val events1 = simulatePacket(
            p1.manchesterHalfBits,
            SimConfig(bitDurationMs = 100, fps = 60.0),
            decoder = decoder,
            startTimeNs = 1_000_000_000L
        )
        val events2 = simulatePacket(
            p2.manchesterHalfBits,
            SimConfig(bitDurationMs = 100, fps = 60.0),
            decoder = decoder,
            startTimeNs = 20_000_000_000L
        )

        assertEquals("FIRST", events1.filterIsInstance<OpticalSignalDecoder.Event.PacketReceived>().single().message)
        assertEquals("SECOND", events2.filterIsInstance<OpticalSignalDecoder.Event.PacketReceived>().single().message)
    }

    @Test
    fun autoBaudDecodesMultipleSpeedsWithoutManualConfiguration() {
        val speedsMs = listOf(50, 75, 100, 150, 200, 250)
        for (txBitMs in speedsMs) {
            // Default decoder with NO manual bitDurationMs matching
            val decoder = OpticalSignalDecoder()
            val message = "AUTO-$txBitMs-MS"
            val packet = PacketFramer.encodeMessage(message)

            val events = simulatePacket(
                packet.manchesterHalfBits,
                SimConfig(bitDurationMs = 100, txBitDurationMs = txBitMs.toDouble(), fps = 60.0),
                decoder = decoder
            )

            val syncLocked = events.filterIsInstance<OpticalSignalDecoder.Event.SyncLocked>()
            assertEquals("Expected SyncLocked at txBitMs=$txBitMs", 1, syncLocked.size)
            assertEquals(
                "Detected bit duration mismatch at txBitMs=$txBitMs",
                txBitMs.toFloat(),
                syncLocked.first().detectedBitDurationMs,
                txBitMs * 0.12f
            )

            val received = events.filterIsInstance<OpticalSignalDecoder.Event.PacketReceived>()
            assertEquals("Expected PacketReceived at txBitMs=$txBitMs", 1, received.size)
            assertEquals(message, received.first().message)
            assertEquals(
                txBitMs.toFloat(),
                received.first().detectedBitDurationMs,
                txBitMs * 0.12f
            )
        }
    }

    @Test
    fun autoBaudSwitchesSpeedsBackToBackOnSameDecoder() {
        val decoder = OpticalSignalDecoder()
        val sequence = listOf(
            50 to "FAST 20BPS",
            200 to "SLOW 5BPS",
            100 to "MID 10BPS",
            250 to "LONG RANGE 4BPS"
        )

        var startNs = 1_000_000_000L
        for ((txBitMs, message) in sequence) {
            val packet = PacketFramer.encodeMessage(message)
            val events = simulatePacket(
                packet.manchesterHalfBits,
                SimConfig(bitDurationMs = 100, txBitDurationMs = txBitMs.toDouble(), fps = 60.0),
                decoder = decoder,
                startTimeNs = startNs
            )
            val received = events.filterIsInstance<OpticalSignalDecoder.Event.PacketReceived>()
            assertEquals("Failed back-to-back auto-baud at ${txBitMs}ms", 1, received.size)
            assertEquals(message, received.first().message)
            assertEquals(
                txBitMs.toFloat(),
                received.first().detectedBitDurationMs,
                txBitMs * 0.12f
            )
            // Advance timestamp well past previous packet + idle gap
            startNs += (packet.estimatedDurationMs(txBitMs) + 2_000L) * 1_000_000L
        }
    }

    @Test
    fun autoBaudDecodesLongPayloadWithLengthMsbOne() {
        // 140 bytes -> LENGTH = 0x8C (MSB = 1), so SFD trailing HIGH merges with LENGTH first HIGH (2T)
        val longMessage = "F".repeat(140)
        val packet = PacketFramer.encodeMessage(longMessage)
        val decoder = OpticalSignalDecoder()

        val events = simulatePacket(
            packet.manchesterHalfBits,
            SimConfig(bitDurationMs = 100, txBitDurationMs = 160.0, fps = 60.0),
            decoder = decoder
        )

        val received = events.filterIsInstance<OpticalSignalDecoder.Event.PacketReceived>()
        assertEquals(1, received.size)
        assertEquals(longMessage, received.first().message)
        assertEquals(160f, received.first().detectedBitDurationMs, 16f)
    }

    @Test
    fun autoBaudHandlesAsymmetricTorchTurnOffLag() {
        val message = "ASYM TORCH"
        val packet = PacketFramer.encodeMessage(message)
        val decoder = OpticalSignalDecoder()
        val txBitMs = 100.0
        val halfBitNs = (txBitMs * 500_000.0).toLong()
        val framePeriodNs = (1_000_000_000.0 / 60.0).toLong()
        val torchOffLagNs = 8_000_000L // 8 ms slower turn-off than turn-on
        val startTimeNs = 1_000_000_000L
        val txStartNs = startTimeNs + 350_000_000L
        val txEndNs = txStartNs + packet.manchesterHalfBits.size * halfBitNs
        val simEndNs = txEndNs + 450_000_000L

        val events = mutableListOf<OpticalSignalDecoder.Event>()
        var t = startTimeNs
        while (t <= simEndNs) {
            // Evaluate torch state with asymmetric lag: ON immediately, OFF delayed by torchOffLagNs
            fun idealTorchAt(ns: Long): Boolean {
                if (ns !in txStartNs until txEndNs) return false
                val idx = ((ns - txStartNs) / halfBitNs).toInt().coerceIn(0, packet.manchesterHalfBits.lastIndex)
                return packet.manchesterHalfBits[idx]
            }
            val torchOn = idealTorchAt(t) || idealTorchAt(t - torchOffLagNs)
            val luma = if (torchOn) 190f else 4f
            events.addAll(decoder.processSample(t, luma).events)
            t += framePeriodNs
        }

        val received = events.filterIsInstance<OpticalSignalDecoder.Event.PacketReceived>()
        assertEquals(1, received.size)
        assertEquals(message, received.first().message)
    }

    @Test
    fun reportsSignalActivityAndStateTransitionsEndToEnd() {
        val message = "STATUS OK"
        val packet = PacketFramer.encodeMessage(message)
        val decoder = OpticalSignalDecoder()
        val halfBitNs = 50_000_000L // 100 ms/bit
        val framePeriodNs = 16_666_667L
        val startTimeNs = 1_000_000_000L
        val txStartNs = startTimeNs + 300_000_000L
        val txEndNs = txStartNs + packet.manchesterHalfBits.size * halfBitNs
        val simEndNs = txEndNs + 300_000_000L

        var sawIdle = false
        var sawSyncing = false
        var sawReceiving = false
        var decodedText: String? = null
        var detectedBps: Float? = null

        var t = startTimeNs
        while (t <= simEndNs) {
            val isOn = if (t in txStartNs until txEndNs) {
                val idx = ((t - txStartNs) / halfBitNs).toInt().coerceIn(0, packet.manchesterHalfBits.lastIndex)
                packet.manchesterHalfBits[idx]
            } else {
                false
            }
            val res = decoder.processSample(t, if (isOn) 180f else 5f)
            if (res.state == OpticalSignalDecoder.State.SEARCHING_SYNC && !res.signalActive) {
                sawIdle = true
            }
            if (res.state == OpticalSignalDecoder.State.SEARCHING_SYNC && res.signalActive) {
                sawSyncing = true
            }
            if (res.state != OpticalSignalDecoder.State.SEARCHING_SYNC) {
                sawReceiving = true
            }
            res.events.filterIsInstance<OpticalSignalDecoder.Event.PacketReceived>().firstOrNull()?.let {
                decodedText = it.message
                detectedBps = res.detectedBps
            }
            t += framePeriodNs
        }

        assertTrue("Expected IDLE phase before signal", sawIdle)
        assertTrue("Expected SYNCING phase during preamble", sawSyncing)
        assertTrue("Expected RECEIVING phase after SFD lock", sawReceiving)
        assertEquals(message, decodedText)
        assertTrue("Expected detectedBps near 10.0, got $detectedBps", detectedBps != null && detectedBps!! in 9.0f..11.0f)
    }

    @Test
    fun decodesNoisyAsymmetricRiseFallAcross50_100_200msAt60Fps() {
        // Simulates realistic phone LED turn-on vs. slower turn-off lag + exponential decay + noise
        // sampled at strictly quantized 60 FPS hardware timestamps (16_666_666 ns).
        val cases = listOf(
            Triple(50, 4_000_000L, "FAST 50MS"),
            Triple(100, 12_000_000L, "MID 100MS ASYM"),
            Triple(200, 18_000_000L, "SLOW 200MS LINK")
        )

        val framePeriodNs = 16_666_666L
        for ((bitMs, turnOffLagNs, message) in cases) {
            val packet = PacketFramer.encodeMessage(message)
            val decoder = OpticalSignalDecoder()
            val random = Random(1000 + bitMs)
            val halfBitNs = bitMs * 500_000L
            val startTimeNs = 2_000_000_000L
            val txStartNs = startTimeNs + 350_000_000L
            val txEndNs = txStartNs + packet.manchesterHalfBits.size * halfBitNs
            val simEndNs = txEndNs + 500_000_000L

            // Asymmetric analog LED envelope: fast rise (tau ~2.5 ms), slower fall-off (tau ~5.5 ms)
            val riseAlpha = 1f - kotlin.math.exp((-16.666 / 2.5)).toFloat()
            val fallAlpha = 1f - kotlin.math.exp((-16.666 / 5.5)).toFloat()
            var ledBrightness = 0f

            val events = mutableListOf<OpticalSignalDecoder.Event>()
            var lastResult: OpticalSignalDecoder.ProcessResult? = null
            var t = startTimeNs
            while (t <= simEndNs) {
                fun idealTorchAt(ns: Long): Boolean {
                    if (ns !in txStartNs until txEndNs) return false
                    val idx = ((ns - txStartNs) / halfBitNs).toInt().coerceIn(0, packet.manchesterHalfBits.lastIndex)
                    return packet.manchesterHalfBits[idx]
                }

                // Asymmetric driver lag: turns ON immediately, turns OFF delayed by turnOffLagNs
                val targetOn = idealTorchAt(t) || idealTorchAt(t - turnOffLagNs)
                val targetVal = if (targetOn) 1f else 0f
                val alpha = if (targetVal > ledBrightness) riseAlpha else fallAlpha
                ledBrightness += (targetVal - ledBrightness) * alpha

                val noise = (random.nextFloat() * 2f - 1f) * 4.5f
                val luma = (8f + ledBrightness * 175f + noise).coerceIn(0f, 255f)
                val res = decoder.processSample(t, luma)
                events.addAll(res.events)
                lastResult = res
                t += framePeriodNs
            }

            val received = events.filterIsInstance<OpticalSignalDecoder.Event.PacketReceived>()
            assertEquals("Expected decoded packet at ${bitMs}ms with asymmetric LED", 1, received.size)
            assertEquals(message, received.first().message)
            assertEquals(
                "Detected bit duration mismatch at ${bitMs}ms",
                bitMs.toFloat(),
                received.first().detectedBitDurationMs,
                bitMs * 0.15f
            )
            assertEquals(OpticalSignalDecoder.FailureReason.NONE, lastResult?.lastFailureReason)
            assertTrue("Expected positive raw bit count", (lastResult?.lastRawBitCount ?: 0) >= 16)
        }
    }

    @Test
    fun schmittTriggerSuppressesChatterOnSlowNoisyLedFallOff() {
        val threshold = AdaptiveThreshold(
            minContrast = 8f,
            decayTauMs = 1800f,
            highThresholdFraction = 0.60f,
            lowThresholdFraction = 0.40f
        )
        val dtNs = 16_666_666L
        var t = 1_000_000_000L

        // Establish 10..210 peak-to-peak range (highThreshold ~130, lowThreshold ~90)
        threshold.process(t, 10f); t += dtNs
        val rising = threshold.process(t, 210f); t += dtNs
        assertTrue("Expected rising edge above 60% highThreshold", rising.edgeDetected && rising.digitalState)
        assertTrue(rising.highThreshold > rising.lowThreshold)

        // Slow noisy fall-off hovering inside the 40%..60% hysteresis band (95..125): must NOT chatter
        val noisyBandSamples = floatArrayOf(125f, 112f, 120f, 104f, 116f, 98f, 109f, 96f)
        for (luma in noisyBandSamples) {
            val s = threshold.process(t, luma)
            t += dtNs
            assertTrue("Expected state to remain HIGH inside hysteresis band", s.digitalState)
            assertTrue("Expected no false edge inside hysteresis band", !s.edgeDetected)
        }

        // Cross below 40% lowThreshold -> single clean falling edge
        val falling = threshold.process(t, 60f)
        assertTrue("Expected single falling edge below 40% lowThreshold", falling.edgeDetected && !falling.digitalState)
    }

    @Test
    fun reportsFailureReasonsAndRawBitCountTelemetry() {
        val framePeriodNs = 16_666_666L

        // 1. CRC_FAIL on corrupted payload bit
        val crcDecoder = OpticalSignalDecoder()
        val packet = PacketFramer.encodeMessage("TELEM")
        val corrupted = packet.rawFrameBytes.copyOf()
        corrupted[3] = (corrupted[3].toInt() xor 0x08).toByte()
        simulatePacket(
            ManchesterCodec.encodeBytes(corrupted),
            SimConfig(bitDurationMs = 100, fps = 60.0),
            decoder = crcDecoder
        )
        assertEquals(OpticalSignalDecoder.FailureReason.CRC_FAIL, crcDecoder.getLastFailureReason())
        assertEquals((1 + 5 + 1) * 8, crcDecoder.getLastRawBitCount())

        // 2. NO_PREAMBLE on short irregular non-preamble burst (varying cycle periods then idle)
        val noPreDecoder = OpticalSignalDecoder()
        var t = 1_000_000_000L
        repeat(2) {
            noPreDecoder.processSample(t, 5f)
            t += framePeriodNs
        }
        val chaoticFramesPerPulse = intArrayOf(2, 2, 20, 2, 2, 2)
        for (pulse in chaoticFramesPerPulse.indices) {
            val luma = if (pulse % 2 == 0) 190f else 5f
            repeat(chaoticFramesPerPulse[pulse]) {
                noPreDecoder.processSample(t, luma)
                t += framePeriodNs
            }
        }
        repeat(55) {
            noPreDecoder.processSample(t, 5f)
            t += framePeriodNs
        }
        assertEquals(OpticalSignalDecoder.FailureReason.NO_PREAMBLE, noPreDecoder.getLastFailureReason())
        assertTrue(noPreDecoder.getLastRawBitCount() >= 4)

        // 3. SFD_FAIL on valid 0xAA preamble followed by wrong SFD (0x00)
        val sfdDecoder = OpticalSignalDecoder()
        val badSfdHalfBits = ManchesterCodec.encodeBytes(
            byteArrayOf(PacketFramer.PREAMBLE_BYTE, 0x00, 0x01, 0x41, 0x00)
        )
        simulatePacket(
            badSfdHalfBits,
            SimConfig(bitDurationMs = 100, fps = 60.0, trailingDarkMs = 800L),
            decoder = sfdDecoder
        )
        assertEquals(OpticalSignalDecoder.FailureReason.SFD_FAIL, sfdDecoder.getLastFailureReason())
        assertTrue(sfdDecoder.getLastRawBitCount() >= 18)

        // 4. LENGTH_ERR when signal drops out mid-length byte right after SFD lock
        val lenErrDecoder = OpticalSignalDecoder()
        val truncatedHalfBits = packet.manchesterHalfBits.copyOfRange(0, 36) // Preamble(16) + SFD(16) + 2 bits of LENGTH
        simulatePacket(
            truncatedHalfBits,
            SimConfig(bitDurationMs = 100, fps = 60.0, trailingDarkMs = 800L),
            decoder = lenErrDecoder
        )
        assertEquals(OpticalSignalDecoder.FailureReason.LENGTH_ERR, lenErrDecoder.getLastFailureReason())
    }
}

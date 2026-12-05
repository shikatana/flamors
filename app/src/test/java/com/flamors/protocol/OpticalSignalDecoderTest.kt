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
}

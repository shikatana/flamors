package com.flamors.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PacketFramerTest {

    @Test
    fun buildsExactPacketStructure() {
        val packet = PacketFramer.encodeMessage("SOS")
        val raw = packet.rawFrameBytes

        assertEquals(7, raw.size) // 1 Preamble + 1 SFD + 1 Len + 3 Payload + 1 CRC
        assertEquals(PacketFramer.PREAMBLE_BYTE, raw[0])
        assertEquals(PacketFramer.SFD_BYTE, raw[1])
        assertEquals(3.toByte(), raw[2])
        assertEquals('S'.code.toByte(), raw[3])
        assertEquals('O'.code.toByte(), raw[4])
        assertEquals('S'.code.toByte(), raw[5])
        assertEquals(Crc8.compute(raw, offset = 2, length = 4), raw[6])

        assertEquals(raw.size * 16, packet.manchesterHalfBits.size)
        assertEquals("SOS", PacketFramer.decodeRawFrame(raw).getOrThrow())
    }

    @Test
    fun roundTripsEmptyUnicodeAndMaxPayload() {
        val samples = listOf(
            "",
            "A",
            "HELLO NIGHT",
            "Merhaba dünya! ğüşıöç ĞÜŞİÖÇ",
            "Beacon OK 🔦🌙",
            "X".repeat(PacketFramer.MAX_PAYLOAD_BYTES)
        )

        for (msg in samples) {
            val packet = PacketFramer.encodeMessage(msg)
            val decodedBytes = ManchesterCodec.decodeToBytes(packet.manchesterHalfBits)!!
            val result = PacketFramer.decodeRawFrame(decodedBytes)
            assertTrue("Should decode '$msg'", result.isSuccess)
            assertEquals(msg, result.getOrThrow())
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsPayloadOver255Utf8Bytes() {
        PacketFramer.encodeMessage("A".repeat(256))
    }

    @Test
    fun rejectsCorruptedFrameFields() {
        val valid = PacketFramer.encodeMessage("TEST").rawFrameBytes

        // Corrupt preamble
        val badPreamble = valid.copyOf().apply { this[0] = 0x55 }
        assertTrue(PacketFramer.decodeRawFrame(badPreamble).isFailure)

        // Corrupt SFD
        val badSfd = valid.copyOf().apply { this[1] = 0x00 }
        assertTrue(PacketFramer.decodeRawFrame(badSfd).isFailure)

        // Corrupt payload byte
        val badPayload = valid.copyOf().apply { this[3] = (this[3].toInt() xor 0x01).toByte() }
        assertTrue(PacketFramer.decodeRawFrame(badPayload).isFailure)

        // Corrupt CRC byte
        val badCrc = valid.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 0x80).toByte() }
        assertTrue(PacketFramer.decodeRawFrame(badCrc).isFailure)
    }
}

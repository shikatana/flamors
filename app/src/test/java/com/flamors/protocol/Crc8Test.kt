package com.flamors.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class Crc8Test {

    @Test
    fun standardSmbusCheckVector() {
        val data = "123456789".toByteArray(Charsets.US_ASCII)
        val crc = Crc8.compute(data)
        assertEquals(0xF4.toByte(), crc)
        assertTrue(Crc8.verify(data, 0xF4.toByte()))
    }

    @Test
    fun emptyInputReturnsZero() {
        assertEquals(0x00.toByte(), Crc8.compute(ByteArray(0)))
    }

    @Test
    fun detectsEverySingleBitFlip() {
        val payload = "FLAMORS-NIGHT-OPTICAL-LINK".toByteArray(Charsets.UTF_8)
        val expectedCrc = Crc8.compute(payload)

        for (byteIdx in payload.indices) {
            for (bit in 0 until 8) {
                val corrupted = payload.copyOf()
                corrupted[byteIdx] = (corrupted[byteIdx].toInt() xor (1 shl bit)).toByte()
                assertFalse(
                    "CRC-8 must detect bit flip at byte=$byteIdx bit=$bit",
                    Crc8.verify(corrupted, expectedCrc)
                )
            }
        }
    }

    @Test
    fun sliceComputationMatchesFullCopy() {
        val frame = byteArrayOf(0xAA.toByte(), 0x7E.toByte(), 0x03, 0x41, 0x42, 0x43, 0x00)
        val sliceCrc = Crc8.compute(frame, offset = 2, length = 4)
        val copyCrc = Crc8.compute(frame.copyOfRange(2, 6))
        assertEquals(copyCrc, sliceCrc)
    }
}

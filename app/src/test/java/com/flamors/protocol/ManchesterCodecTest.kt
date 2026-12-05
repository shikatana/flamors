package com.flamors.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ManchesterCodecTest {

    @Test
    fun encodesIndividualBitsWithGeThomasConvention() {
        val encoded = ManchesterCodec.encodeBits(booleanArrayOf(true, false, true, true, false))
        val expected = booleanArrayOf(
            true, false,  // 1 -> HIGH, LOW
            false, true,  // 0 -> LOW, HIGH
            true, false,  // 1 -> HIGH, LOW
            true, false,  // 1 -> HIGH, LOW
            false, true   // 0 -> LOW, HIGH
        )
        assertArrayEquals(expected, encoded)
    }

    @Test
    fun roundTripsAll256ByteValues() {
        val allBytes = ByteArray(256) { it.toByte() }
        val encoded = ManchesterCodec.encodeBytes(allBytes)
        assertEquals(256 * 16, encoded.size)

        // Verify strict DC balance: equal count of HIGH and LOW half-bits
        val highCount = encoded.count { it }
        assertEquals(encoded.size / 2, highCount)

        val decoded = ManchesterCodec.decodeToBytes(encoded)
        assertArrayEquals(allBytes, decoded)
    }

    @Test
    fun rejectsManchesterViolationsAndOddLengths() {
        assertNull(ManchesterCodec.decodeHalfBitPair(true, true))
        assertNull(ManchesterCodec.decodeHalfBitPair(false, false))
        assertNull(ManchesterCodec.decodeHalfBits(booleanArrayOf(true, false, true)))
        assertNull(ManchesterCodec.decodeHalfBits(booleanArrayOf(true, false, true, true)))
        assertNull(ManchesterCodec.decodeToBytes(booleanArrayOf(true, false, false, true)))
    }
}

package com.flamors.protocol

/**
 * Manchester line encoder/decoder using the G.E. Thomas convention:
 *  - Logical `1` (`true`)  -> `[HIGH, LOW]`  (`true`, `false`)
 *  - Logical `0` (`false`) -> `[LOW, HIGH]`  (`false`, `true`)
 *
 * Every bit contains a guaranteed mid-bit transition, providing DC balance,
 * immunity to slow ambient light fluctuations, and unambiguous clock recovery.
 */
object ManchesterCodec {

    /**
     * Converts a byte array into a logical bit array (MSB-first per byte).
     */
    fun bytesToBits(bytes: ByteArray): BooleanArray {
        val bits = BooleanArray(bytes.size * 8)
        for (byteIndex in bytes.indices) {
            val value = bytes[byteIndex].toInt() and 0xFF
            for (bitPos in 0 until 8) {
                bits[byteIndex * 8 + bitPos] = ((value ushr (7 - bitPos)) and 1) == 1
            }
        }
        return bits
    }

    /**
     * Packs a logical bit array (MSB-first per byte) into a byte array.
     * Length must be a multiple of 8.
     */
    fun bitsToBytes(bits: BooleanArray): ByteArray {
        require(bits.size % 8 == 0) { "Bit count must be a multiple of 8, got ${bits.size}" }
        val byteCount = bits.size / 8
        val bytes = ByteArray(byteCount)
        for (byteIndex in 0 until byteCount) {
            var value = 0
            for (bitPos in 0 until 8) {
                value = value shl 1
                if (bits[byteIndex * 8 + bitPos]) {
                    value = value or 1
                }
            }
            bytes[byteIndex] = value.toByte()
        }
        return bytes
    }

    /**
     * Encodes logical bits into Manchester half-bits (chips).
     * Output length is strictly `2 * bits.size`.
     */
    fun encodeBits(bits: BooleanArray): BooleanArray {
        val halfBits = BooleanArray(bits.size * 2)
        for (i in bits.indices) {
            if (bits[i]) {
                halfBits[i * 2] = true
                halfBits[i * 2 + 1] = false
            } else {
                halfBits[i * 2] = false
                halfBits[i * 2 + 1] = true
            }
        }
        return halfBits
    }

    /**
     * Encodes bytes (MSB-first) directly into Manchester half-bits.
     */
    fun encodeBytes(bytes: ByteArray): BooleanArray = encodeBits(bytesToBits(bytes))

    /**
     * Decodes a single Manchester half-bit pair into a logical bit.
     * Returns `null` if the pair violates Manchester coding (`[HIGH, HIGH]` or `[LOW, LOW]`).
     */
    fun decodeHalfBitPair(firstHalf: Boolean, secondHalf: Boolean): Boolean? {
        return when {
            firstHalf && !secondHalf -> true
            !firstHalf && secondHalf -> false
            else -> null
        }
    }

    /**
     * Decodes a complete Manchester half-bit array back into logical bits.
     * Returns `null` if [halfBits] has odd length or contains any Manchester violation.
     */
    fun decodeHalfBits(halfBits: BooleanArray): BooleanArray? {
        if (halfBits.size % 2 != 0) return null
        val bitCount = halfBits.size / 2
        val bits = BooleanArray(bitCount)
        for (i in 0 until bitCount) {
            val decoded = decodeHalfBitPair(halfBits[i * 2], halfBits[i * 2 + 1]) ?: return null
            bits[i] = decoded
        }
        return bits
    }

    /**
     * Decodes a complete Manchester half-bit array into bytes.
     * Returns `null` if length is not a multiple of 16 or if any pair violates Manchester coding.
     */
    fun decodeToBytes(halfBits: BooleanArray): ByteArray? {
        if (halfBits.size % 16 != 0) return null
        val bits = decodeHalfBits(halfBits) ?: return null
        return bitsToBytes(bits)
    }
}

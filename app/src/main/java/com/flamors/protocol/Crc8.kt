package com.flamors.protocol

/**
 * CRC-8/SMBUS implementation (polynomial 0x07: x^8 + x^2 + x + 1, init 0x00, no reflection).
 *
 * Standard verification vector: "123456789" (ASCII) -> 0xF4.
 */
object Crc8 {
    private const val POLYNOMIAL = 0x07

    private val lookupTable = IntArray(256) { index ->
        var crc = index
        repeat(8) {
            crc = if ((crc and 0x80) != 0) {
                ((crc shl 1) xor POLYNOMIAL) and 0xFF
            } else {
                (crc shl 1) and 0xFF
            }
        }
        crc
    }

    fun compute(data: ByteArray, offset: Int = 0, length: Int = data.size - offset): Byte {
        require(offset >= 0 && length >= 0 && offset + length <= data.size) {
            "Invalid range: offset=$offset, length=$length, size=${data.size}"
        }
        var crc = 0
        for (i in offset until offset + length) {
            crc = lookupTable[(crc xor (data[i].toInt() and 0xFF)) and 0xFF]
        }
        return crc.toByte()
    }

    fun verify(data: ByteArray, expectedCrc: Byte, offset: Int = 0, length: Int = data.size - offset): Boolean {
        return compute(data, offset, length) == expectedCrc
    }
}

package com.flamors.protocol

/**
 * Packet framer for the Flamors optical communication protocol.
 *
 * Wire format (MSB-first per byte, Manchester-encoded):
 * `[PREAMBLE: 1B (0xAA = 10101010)]`
 * `+ [SFD: 1B (0x7E = 01111110)]`
 * `+ [LENGTH: 1B (0..255 UTF-8 bytes)]`
 * `+ [UTF-8 PAYLOAD: LENGTH bytes]`
 * `+ [CRC-8: 1B over (LENGTH || PAYLOAD)]`
 */
object PacketFramer {
    const val PREAMBLE_BYTE: Byte = 0xAA.toByte() // 10101010
    const val SFD_BYTE: Byte = 0x7E.toByte()      // 01111110
    const val MAX_PAYLOAD_BYTES: Int = 255
    const val MIN_FRAME_BYTES: Int = 4            // Preamble + SFD + Length + CRC-8

    /**
     * 24-chip sync signature: trailing 4 bits of Preamble (`1010`) + full 8-bit SFD (`01111110`).
     * Allows the first 4 bits of the preamble (400 ms at 100 ms/bit) to serve as AGC/threshold
     * warmup while still providing 24 chips of strict Manchester synchronization.
     */
    val SYNC_HALF_BITS: BooleanArray = ManchesterCodec.encodeBits(
        booleanArrayOf(
            // Trailing nibble of 0xAA (1010)
            true, false, true, false,
            // Full SFD 0x7E (01111110)
            false, true, true, true, true, true, true, false
        )
    )

    data class FramedPacket(
        val message: String,
        val payloadBytes: ByteArray,
        val lengthByte: Byte,
        val crc8: Byte,
        val rawFrameBytes: ByteArray,
        val manchesterHalfBits: BooleanArray
    ) {
        val totalLogicalBits: Int get() = rawFrameBytes.size * 8
        val totalHalfBits: Int get() = manchesterHalfBits.size

        fun estimatedDurationMs(bitDurationMs: Int): Long {
            return totalLogicalBits.toLong() * bitDurationMs.toLong()
        }

        fun hexSummary(): String {
            val preambleHex = "%02X".format(PREAMBLE_BYTE.toInt() and 0xFF)
            val sfdHex = "%02X".format(SFD_BYTE.toInt() and 0xFF)
            val lenHex = "%02X".format(lengthByte.toInt() and 0xFF)
            val crcHex = "%02X".format(crc8.toInt() and 0xFF)
            return "PRE:$preambleHex SFD:$sfdHex LEN:$lenHex(${payloadBytes.size}B) CRC:$crcHex"
        }

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is FramedPacket) return false
            return message == other.message &&
                payloadBytes.contentEquals(other.payloadBytes) &&
                lengthByte == other.lengthByte &&
                crc8 == other.crc8 &&
                rawFrameBytes.contentEquals(other.rawFrameBytes) &&
                manchesterHalfBits.contentEquals(other.manchesterHalfBits)
        }

        override fun hashCode(): Int {
            var result = message.hashCode()
            result = 31 * result + payloadBytes.contentHashCode()
            result = 31 * result + lengthByte.hashCode()
            result = 31 * result + crc8.hashCode()
            result = 31 * result + rawFrameBytes.contentHashCode()
            result = 31 * result + manchesterHalfBits.contentHashCode()
            return result
        }
    }

    /**
     * Frames and Manchester-encodes a UTF-8 message ready for optical transmission.
     * @throws IllegalArgumentException if the UTF-8 byte length exceeds [MAX_PAYLOAD_BYTES].
     */
    fun encodeMessage(message: String): FramedPacket {
        val payload = message.toByteArray(Charsets.UTF_8)
        require(payload.size <= MAX_PAYLOAD_BYTES) {
            "UTF-8 payload length ${payload.size} exceeds maximum $MAX_PAYLOAD_BYTES bytes"
        }

        val lengthByte = payload.size.toByte()
        val rawFrame = ByteArray(MIN_FRAME_BYTES + payload.size)
        rawFrame[0] = PREAMBLE_BYTE
        rawFrame[1] = SFD_BYTE
        rawFrame[2] = lengthByte
        payload.copyInto(rawFrame, destinationOffset = 3)

        // CRC-8 protects both the Length byte and the UTF-8 payload
        val crc = Crc8.compute(rawFrame, offset = 2, length = 1 + payload.size)
        rawFrame[3 + payload.size] = crc

        val manchesterHalfBits = ManchesterCodec.encodeBytes(rawFrame)
        return FramedPacket(
            message = message,
            payloadBytes = payload,
            lengthByte = lengthByte,
            crc8 = crc,
            rawFrameBytes = rawFrame,
            manchesterHalfBits = manchesterHalfBits
        )
    }

    /**
     * Validates and decodes an unencoded frame byte array `[PREAMBLE, SFD, LEN, PAYLOAD..., CRC8]`.
     */
    fun decodeRawFrame(frameBytes: ByteArray): Result<String> {
        if (frameBytes.size < MIN_FRAME_BYTES) {
            return Result.failure(IllegalArgumentException("Frame too short: ${frameBytes.size} bytes"))
        }
        if (frameBytes[0] != PREAMBLE_BYTE) {
            return Result.failure(IllegalArgumentException("Invalid preamble: 0x%02X".format(frameBytes[0])))
        }
        if (frameBytes[1] != SFD_BYTE) {
            return Result.failure(IllegalArgumentException("Invalid SFD: 0x%02X".format(frameBytes[1])))
        }
        val payloadLength = frameBytes[2].toInt() and 0xFF
        val expectedSize = MIN_FRAME_BYTES + payloadLength
        if (frameBytes.size != expectedSize) {
            return Result.failure(
                IllegalArgumentException("Frame length mismatch: expected $expectedSize, got ${frameBytes.size}")
            )
        }
        val receivedCrc = frameBytes[3 + payloadLength]
        val computedCrc = Crc8.compute(frameBytes, offset = 2, length = 1 + payloadLength)
        if (receivedCrc != computedCrc) {
            return Result.failure(
                IllegalArgumentException(
                    "CRC-8 mismatch: expected 0x%02X, got 0x%02X".format(computedCrc, receivedCrc)
                )
            )
        }
        val payload = frameBytes.copyOfRange(3, 3 + payloadLength)
        return Result.success(String(payload, Charsets.UTF_8))
    }
}

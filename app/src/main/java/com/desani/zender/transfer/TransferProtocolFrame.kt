package com.desani.zender.transfer

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException

/**
 * Versioned binary wire protocol for Zender offline transfers.
 * Frame Header (9 bytes):
 * - Magic Bytes: 2 bytes ('Z', 'N' -> 0x5A, 0x4E)
 * - Protocol Version: 1 byte (0x01)
 * - Frame Type: 1 byte
 * - Payload Length: 4 bytes (Big-Endian signed int32, max 1 MB per frame)
 * - Reserved/Flags: 1 byte
 */
object TransferProtocolFrame {

    const val MAGIC_BYTE_1: Byte = 0x5A // 'Z'
    const val MAGIC_BYTE_2: Byte = 0x4E // 'N'
    const val PROTOCOL_VERSION: Byte = 0x01
    const val MAX_FRAME_PAYLOAD_BYTES: Int = 512 * 1024 // 512 KB max single frame payload
    const val STREAM_CHUNK_SIZE_BYTES: Int = 256 * 1024 // 256 KB bounded streaming buffer

    enum class FrameType(val code: Byte) {
        HELLO_HANDSHAKE(0x01),
        HANDSHAKE_ACK(0x02),
        FILE_METADATA_OFFER(0x03),
        FILE_METADATA_RESPONSE(0x04), // Carries resume offset & user acceptance
        FILE_CHUNK_DATA(0x05),
        FILE_EOF_DIGEST(0x06),
        FILE_VERIFICATION_RESULT(0x07),
        PAUSE_REQUEST(0x08),
        RESUME_REQUEST(0x09),
        CANCEL_TRANSFER(0x0A),
        ERROR_ABORT(0x7F);

        companion object {
            fun fromCode(code: Byte): FrameType {
                return entries.firstOrNull { it.code == code }
                    ?: throw IOException("Unknown Zender protocol frame type: $code")
            }
        }
    }

    data class Frame(
        val type: FrameType,
        val flags: Byte = 0x00,
        val payload: ByteArray
    )

    @Throws(IOException::class)
    fun writeFrame(output: DataOutputStream, type: FrameType, payload: ByteArray, flags: Byte = 0x00) {
        if (payload.size > MAX_FRAME_PAYLOAD_BYTES) {
            throw IOException("Frame payload size ${payload.size} exceeds max bounded buffer $MAX_FRAME_PAYLOAD_BYTES")
        }
        output.writeByte(MAGIC_BYTE_1.toInt())
        output.writeByte(MAGIC_BYTE_2.toInt())
        output.writeByte(PROTOCOL_VERSION.toInt())
        output.writeByte(type.code.toInt())
        output.writeInt(payload.size)
        output.writeByte(flags.toInt())
        if (payload.isNotEmpty()) {
            output.write(payload)
        }
        output.flush()
    }

    @Throws(IOException::class)
    fun writeChunkFrame(
        output: DataOutputStream,
        chunkOffset: Long,
        buffer: ByteArray,
        length: Int
    ) {
        val totalLen = 8 + length
        output.writeByte(MAGIC_BYTE_1.toInt())
        output.writeByte(MAGIC_BYTE_2.toInt())
        output.writeByte(PROTOCOL_VERSION.toInt())
        output.writeByte(FrameType.FILE_CHUNK_DATA.code.toInt())
        output.writeInt(totalLen)
        output.writeByte(0x00)
        output.writeLong(chunkOffset)
        output.write(buffer, 0, length)
        // Do not flush every chunk. BufferedOutputStream flushes automatically
        // when full, reducing per-chunk network overhead on large transfers.
    }

    @Throws(IOException::class)
    fun readFrame(input: DataInputStream): Frame {
        val b1 = input.readByte()
        val b2 = input.readByte()
        if (b1 != MAGIC_BYTE_1 || b2 != MAGIC_BYTE_2) {
            throw IOException("Invalid Zender frame magic header: $b1, $b2")
        }
        val version = input.readByte()
        if (version != PROTOCOL_VERSION) {
            throw IOException("Unsupported Zender frame version: $version")
        }
        val typeCode = input.readByte()
        val payloadLength = input.readInt()
        val flags = input.readByte()

        if (payloadLength < 0 || payloadLength > MAX_FRAME_PAYLOAD_BYTES) {
            throw IOException("Invalid or oversized frame payload length: $payloadLength")
        }

        val payload = ByteArray(payloadLength)
        if (payloadLength > 0) {
            input.readFully(payload)
        }
        return Frame(
            type = FrameType.fromCode(typeCode),
            flags = flags,
            payload = payload
        )
    }
}

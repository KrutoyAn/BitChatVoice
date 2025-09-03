package com.bitchat.android.protocol

import android.os.Parcelable
import kotlinx.parcelize.Parcelize
import java.nio.ByteBuffer
import java.nio.ByteOrder
import android.util.Log

/**
 * Message types - exact same as iOS version with Noise Protocol support
 */
enum class MessageType(val value: UByte) {
    ANNOUNCE(0x01u),
    MESSAGE(0x02u),
    LEAVE(0x03u),
    NOISE_HANDSHAKE(0x10u),
    NOISE_ENCRYPTED(0x11u),
    FRAGMENT(0x20u),
    VOICE(0x30u);
    companion object {
        fun fromValue(value: UByte): MessageType? {
            return values().find { it.value == value }
        }
    }
}

object SpecialRecipients {
    val BROADCAST = ByteArray(8) { 0xFF.toByte() }
}

@Parcelize
data class BitchatPacket(
    val version: UByte = 1u,
    val type: UByte,
    val senderID: ByteArray,
    val recipientID: ByteArray? = null,
    val timestamp: ULong,
    val payload: ByteArray,
    var signature: ByteArray? = null,
    var ttl: UByte
) : Parcelable {

    constructor(
        type: UByte,
        ttl: UByte,
        senderID: String,
        payload: ByteArray
    ) : this(
        version = 1u,
        type = type,
        senderID = hexStringToByteArray(senderID),
        recipientID = null,
        timestamp = (System.currentTimeMillis()).toULong(),
        payload = payload,
        signature = null,
        ttl = ttl
    )

    fun toBinaryData(): ByteArray? {
        return BinaryProtocol.encode(this)
    }

    fun toBinaryDataForSigning(): ByteArray? {
        val unsignedPacket = BitchatPacket(
            version = version,
            type = type,
            senderID = senderID,
            recipientID = recipientID,
            timestamp = timestamp,
            payload = payload,
            signature = null,
            ttl = 0u
        )
        return BinaryProtocol.encode(unsignedPacket)
    }

    companion object {
        fun fromBinaryData(data: ByteArray): BitchatPacket? {
            return BinaryProtocol.decode(data)
        }

        private fun hexStringToByteArray(hexString: String): ByteArray {
            val result = ByteArray(8) { 0 }
            var tempID = hexString
            var index = 0
            while (tempID.length >= 2 && index < 8) {
                val hexByte = tempID.substring(0, 2)
                val byte = hexByte.toIntOrNull(16)?.toByte()
                if (byte != null) {
                    result[index] = byte
                }
                tempID = tempID.substring(2)
                index++
            }
            return result
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (javaClass != other?.javaClass) return false
        other as BitchatPacket
        if (version != other.version) return false
        if (type != other.type) return false
        if (!senderID.contentEquals(other.senderID)) return false
        if (recipientID != null) {
            if (other.recipientID == null) return false
            if (!recipientID.contentEquals(other.recipientID)) return false
        } else if (other.recipientID != null) return false
        if (timestamp != other.timestamp) return false
        if (!payload.contentEquals(other.payload)) return false
        if (signature != null) {
            if (other.signature == null) return false
            if (!signature.contentEquals(other.signature)) return false
        } else if (other.signature != null) return false
        if (ttl != other.ttl) return false
        return true
    }

    override fun hashCode(): Int {
        var result = version.hashCode()
        result = 31 * result + type.hashCode()
        result = 31 * result + senderID.contentHashCode()
        result = 31 * result + (recipientID?.contentHashCode() ?: 0)
        result = 31 * result + timestamp.hashCode()
        result = 31 * result + payload.contentHashCode()
        result = 31 * result + (signature?.contentHashCode() ?: 0)
        result = 31 * result + ttl.hashCode()
        return result
    }
}

object BinaryProtocol {
    private const val HEADER_SIZE = 13
    private const val SENDER_ID_SIZE = 8
    private const val RECIPIENT_ID_SIZE = 8
    private const val SIGNATURE_SIZE = 64

    object Flags {
        const val HAS_RECIPIENT: UByte = 0x01u
        const val HAS_SIGNATURE: UByte = 0x02u
        const val IS_COMPRESSED: UByte = 0x04u
    }

    fun encode(packet: BitchatPacket): ByteArray? {
        try {
            var payload = packet.payload
            var originalPayloadSize: UShort? = null
            var isCompressed = false

            if (CompressionUtil.shouldCompress(payload)) {
                CompressionUtil.compress(payload)?.let { compressedPayload ->
                    originalPayloadSize = payload.size.toUShort()
                    payload = compressedPayload
                    isCompressed = true
                }
            }

            val buffer = ByteBuffer.allocate(4096).apply { order(ByteOrder.BIG_ENDIAN) }

            buffer.put(packet.version.toByte())
            buffer.put(packet.type.toByte())
            buffer.put(packet.ttl.toByte())
            buffer.putLong(packet.timestamp.toLong())

            var flags: UByte = 0u
            if (packet.recipientID != null) flags = flags or Flags.HAS_RECIPIENT
            if (packet.signature != null) flags = flags or Flags.HAS_SIGNATURE
            if (isCompressed) flags = flags or Flags.IS_COMPRESSED
            buffer.put(flags.toByte())

            val payloadDataSize = payload.size + if (isCompressed) 2 else 0
            buffer.putShort(payloadDataSize.toShort())

            // SenderID exactly 8 bytes
            val senderBytes = if (packet.senderID.size >= SENDER_ID_SIZE) {
                packet.senderID.copyOfRange(0, SENDER_ID_SIZE)
            } else {
                packet.senderID + ByteArray(SENDER_ID_SIZE - packet.senderID.size)
            }
            buffer.put(senderBytes)

            packet.recipientID?.let { recipientID ->
                val recipientBytes = if (recipientID.size >= RECIPIENT_ID_SIZE) {
                    recipientID.copyOfRange(0, RECIPIENT_ID_SIZE)
                } else {
                    recipientID + ByteArray(RECIPIENT_ID_SIZE - recipientID.size)
                }
                buffer.put(recipientBytes)
            }

            if (isCompressed) {
                originalPayloadSize?.let { buffer.putShort(it.toShort()) }
            }
            buffer.put(payload)

            packet.signature?.let { signature ->
                val sig = if (signature.size >= SIGNATURE_SIZE) signature.copyOfRange(0, SIGNATURE_SIZE) else signature + ByteArray(SIGNATURE_SIZE - signature.size)
                buffer.put(sig)
            }

            val result = ByteArray(buffer.position())
            buffer.rewind()
            buffer.get(result)

            val optimalSize = MessagePadding.optimalBlockSize(result.size)
            val paddedData = MessagePadding.pad(result, optimalSize)

            return paddedData

        } catch (e: Exception) {
            Log.e("BinaryProtocol", "Error encoding packet type ${packet.type}: ${e.message}")
            return null
        }
    }

    fun decode(data: ByteArray): BitchatPacket? {
        decodeCore(data)?.let { return it }
        val unpadded = MessagePadding.unpad(data)
        if (unpadded.contentEquals(data)) return null
        return decodeCore(unpadded)
    }

    private fun decodeCore(raw: ByteArray): BitchatPacket? {
        try {
            if (raw.size < HEADER_SIZE + SENDER_ID_SIZE) return null
            val buffer = ByteBuffer.wrap(raw).apply { order(ByteOrder.BIG_ENDIAN) }

            val version = buffer.get().toUByte()
            if (version != 1u.toUByte()) return null

            val type = buffer.get().toUByte()
            val ttl = buffer.get().toUByte()
            val timestamp = buffer.getLong().toULong()
            val flags = buffer.get().toUByte()
            val hasRecipient = (flags and Flags.HAS_RECIPIENT) != 0u.toUByte()
            val hasSignature = (flags and Flags.HAS_SIGNATURE) != 0u.toUByte()
            val isCompressed = (flags and Flags.IS_COMPRESSED) != 0u.toUByte()
            val payloadLength = buffer.getShort().toUShort()

            var expectedSize = HEADER_SIZE + SENDER_ID_SIZE + payloadLength.toInt()
            if (hasRecipient) expectedSize += RECIPIENT_ID_SIZE
            if (hasSignature) expectedSize += SIGNATURE_SIZE
            if (raw.size < expectedSize) return null

            val senderID = ByteArray(SENDER_ID_SIZE)
            buffer.get(senderID)

            val recipientID = if (hasRecipient) {
                val recipientBytes = ByteArray(RECIPIENT_ID_SIZE)
                buffer.get(recipientBytes)
                recipientBytes
            } else null

            val payload = if (isCompressed) {
                if (payloadLength.toInt() < 2) return null
                val originalSize = buffer.getShort().toInt()
                val compressedPayload = ByteArray(payloadLength.toInt() - 2)
                buffer.get(compressedPayload)
                CompressionUtil.decompress(compressedPayload, originalSize) ?: return null
            } else {
                val payloadBytes = ByteArray(payloadLength.toInt())
                buffer.get(payloadBytes)
                payloadBytes
            }

            val signature = if (hasSignature) {
                val signatureBytes = ByteArray(SIGNATURE_SIZE)
                buffer.get(signatureBytes)
                signatureBytes
            } else null

            val packet = BitchatPacket(
                version = version,
                type = type,
                senderID = senderID,
                recipientID = recipientID,
                timestamp = timestamp,
                payload = payload,
                signature = signature,
                ttl = ttl
            )

            if (packet.type == MessageType.VOICE.value) {
                Log.d("BinaryProtocol", "VOICE packet received - payload ${packet.payload.size} bytes")
                try {
                    val frame = VoiceFrame.fromBytes(packet.payload)
                    Log.d("BinaryProtocol", "VoiceFrame decoded: seq=${frame.seq}, dataSize=${frame.data.size}")

                } catch (e: Exception) {
                    Log.e("BinaryProtocol", "Failed to decode VoiceFrame: ${e.message}")
                }
            }

            return packet

        } catch (e: Exception) {
            Log.e("BinaryProtocol", "Error decoding packet: ${e.message}")
            return null
        }
    }
}

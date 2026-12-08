package io.encryptedcicada.rakulens.protocol

import java.nio.ByteBuffer
import java.nio.ByteOrder
import okio.ByteString
import okio.ByteString.Companion.toByteString
import proto.v1.ControlMessage
import proto.v1.MediaFormat

/**
 * Byte framing for the AOA bulk pipe (Wire Protocol v1, see rakulens-proto/README.md).
 *
 * Each direction is a plain byte stream: one USB transfer may carry half a message or several,
 * so every unit is wrapped in an envelope that says which channel it belongs to and how long it
 * is. Everything here is pure: bytes in, values out, and back.
 *
 * ```
 * Envelope (little-endian):       chan u8 | length u32 | payload
 *   chan 0x00 control  -> one protobuf ControlMessage
 *   chan 0x01 media    -> MediaHeader (16 bytes) + codec bytes
 *   chan 0x02..0x0F    -> reserved, skipped by length
 * ```
 */
object Framing {
    /** Sent in Hello. Major = breaking change, minor = additive. */
    const val PROTOCOL_VERSION_MAJOR = 1
    const val PROTOCOL_VERSION_MINOR = 0

    const val ENVELOPE_HEADER_LEN = 5
    const val MEDIA_HEADER_LEN = 16

    /** Payload limit until Hello negotiates real ones (1 MiB): any control message and a
     * generous media fragment fit, a corrupted length can't make us buffer gigabytes. */
    const val DEFAULT_MAX_PAYLOAD = 1 shl 20

    /** One envelope around [payload]. */
    fun encodeEnvelope(channel: Channel, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(ENVELOPE_HEADER_LEN + payload.size)
            .order(ByteOrder.LITTLE_ENDIAN)
            .put(channel.id.toByte())
            .putInt(payload.size)
            .put(payload)
            .array()

    /** A control-channel envelope carrying [message]. */
    fun encodeControl(message: ControlMessage): ByteArray =
        encodeEnvelope(Channel.Control, ControlMessage.ADAPTER.encode(message))

    /** Decodes the payload of a control-channel envelope. */
    fun decodeControl(payload: ByteString): ControlMessage = ControlMessage.ADAPTER.decode(payload)

    /** A media-channel envelope: [header] followed by `data[offset until offset + length]`. */
    fun encodeMedia(header: MediaHeader, data: ByteArray, offset: Int = 0, length: Int = data.size): ByteArray {
        val payloadLength = MEDIA_HEADER_LEN + length
        val buffer = ByteBuffer.allocate(ENVELOPE_HEADER_LEN + payloadLength).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(Channel.Media.id.toByte()).putInt(payloadLength)
        header.writeTo(buffer)
        buffer.put(data, offset, length)
        return buffer.array()
    }
}

/** Framing violation. USB delivers reliably and in order, so this means a bug or a version
 * mismatch: the session is torn down, never resynced. */
class ProtocolException(message: String) : Exception(message)

/** Logical channel of an envelope. */
sealed class Channel(val id: Int) {
    data object Control : Channel(0x00)
    data object Media : Channel(0x01)

    /** 0x02..0x0F: skipped so newer peers can add channels without breaking us. */
    data class Reserved(val reservedId: Int) : Channel(reservedId)

    companion object {
        fun fromId(id: Int): Channel = when (id) {
            0x00 -> Control
            0x01 -> Media
            in 0x02..0x0F -> Reserved(id)
            else -> throw ProtocolException("unknown channel id 0x%02X".format(id))
        }
    }
}

/** One decoded unit of the stream. */
data class Envelope(val channel: Channel, val payload: ByteString)

/** Bit flags of [MediaHeader.flags]. */
object MediaFlags {
    /** Last fragment of a frame. */
    const val END_OF_FRAME = 1 shl 0
    /** Keyframe (IDR): decoding can (re)start here. */
    const val KEYFRAME = 1 shl 1
    /** Codec configuration (H.264 SPS/PPS), not a picture. */
    const val CODEC_CONFIG = 1 shl 2
    /** New stream or reset: the receiver drops partial frames and waits for a keyframe. */
    const val DISCONTINUITY = 1 shl 3
}

/**
 * Fixed 16-byte header at the start of every media payload (little-endian):
 * `seq u16 | flags u16 | ptsNs u64 | format u8 | reserved u8 | fragmentIndex u16`.
 */
data class MediaHeader(
    /** Per-fragment counter for the whole session, wraps at 65535. */
    val seq: Int,
    val flags: Int,
    /** Capture time in nanoseconds, the same for every fragment of a frame. */
    val ptsNs: Long,
    val format: MediaFormat,
    val fragmentIndex: Int,
) {
    fun has(flag: Int): Boolean = flags and flag == flag

    fun writeTo(buffer: ByteBuffer) {
        buffer.order(ByteOrder.LITTLE_ENDIAN)
            .putShort(seq.toShort())
            .putShort(flags.toShort())
            .putLong(ptsNs)
            // Same numbering as the proto enum, so no separate table can drift.
            .put(format.value.toByte())
            .put(0) // reserved
            .putShort(fragmentIndex.toShort())
    }

    companion object {
        /** Splits the header off [payload]; returns it with the remaining codec bytes. */
        fun parse(payload: ByteString): Pair<MediaHeader, ByteString> {
            if (payload.size < Framing.MEDIA_HEADER_LEN) {
                throw ProtocolException("media payload of ${payload.size} bytes is shorter than its header")
            }
            val buffer = ByteBuffer.wrap(payload.substring(0, Framing.MEDIA_HEADER_LEN).toByteArray())
                .order(ByteOrder.LITTLE_ENDIAN)
            val seq = buffer.short.toInt() and 0xFFFF
            val flags = buffer.short.toInt() and 0xFFFF
            val ptsNs = buffer.long
            val formatByte = buffer.get().toInt() and 0xFF
            buffer.get() // reserved
            val fragmentIndex = buffer.short.toInt() and 0xFFFF
            val format = MediaFormat.fromValue(formatByte)
                ?: throw ProtocolException("unknown media format $formatByte")
            return MediaHeader(seq, flags, ptsNs, format, fragmentIndex) to
                payload.substring(Framing.MEDIA_HEADER_LEN)
        }
    }
}

/**
 * Incremental envelope parser: push bytes as they arrive, pull complete envelopes.
 *
 * The header is validated as soon as its 5 bytes are present, so a bad channel or an oversized
 * length fails immediately instead of after buffering the bogus payload.
 */
class EnvelopeDecoder(private var maxPayload: Int = Framing.DEFAULT_MAX_PAYLOAD) {
    private var buffer = ByteArray(64 * 1024)
    private var start = 0
    private var end = 0

    /** Bytes received but not yet returned as envelopes. */
    val bufferedLength: Int get() = end - start

    /** Updates the payload limit, e.g. after Hello advertised the peer's sizes. */
    fun setMaxPayload(max: Int) {
        maxPayload = max
    }

    fun push(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
        ensureCapacity(length)
        System.arraycopy(bytes, offset, buffer, end, length)
        end += length
    }

    /** The next complete envelope, or null if more bytes are needed. */
    fun next(): Envelope? {
        if (bufferedLength < Framing.ENVELOPE_HEADER_LEN) return null

        val channel = Channel.fromId(buffer[start].toInt() and 0xFF)
        val length = ByteBuffer.wrap(buffer, start + 1, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFF_FFFFL
        if (length > maxPayload) {
            throw ProtocolException("envelope payload of $length bytes exceeds the limit of $maxPayload")
        }
        val total = Framing.ENVELOPE_HEADER_LEN + length.toInt()
        if (bufferedLength < total) return null

        val payload = buffer.copyOfRange(start + Framing.ENVELOPE_HEADER_LEN, start + total).toByteString()
        start += total
        if (start == end) {
            start = 0
            end = 0
        }
        return Envelope(channel, payload)
    }

    /** Makes room for [extra] more bytes, compacting before growing. */
    private fun ensureCapacity(extra: Int) {
        if (end + extra <= buffer.size) return
        System.arraycopy(buffer, start, buffer, 0, bufferedLength)
        end -= start
        start = 0
        if (end + extra > buffer.size) {
            buffer = buffer.copyOf(maxOf(buffer.size * 2, end + extra))
        }
    }
}

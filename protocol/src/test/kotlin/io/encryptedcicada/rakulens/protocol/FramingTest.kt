package io.encryptedcicada.rakulens.protocol

import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import okio.ByteString.Companion.toByteString
import proto.v1.ControlMessage
import proto.v1.MediaFormat
import proto.v1.Ping

/**
 * Framing against the golden vectors in rakulens-proto/testdata, shared with the Rust host.
 * If one of these fails, the protocol changed (see testdata/README.md).
 */
class FramingTest {
    private fun vector(name: String): ByteArray =
        File(System.getProperty("rakulens.testdata"), name).readBytes()

    private val ping = ControlMessage(ping = Ping(nonce = 1))

    private val goldenMediaHeader = MediaHeader(
        seq = 0x0102,
        flags = MediaFlags.END_OF_FRAME or MediaFlags.KEYFRAME,
        ptsNs = 0x0807_0605_0403_0201L,
        format = MediaFormat.MEDIA_FORMAT_H264,
        fragmentIndex = 5,
    )

    @Test
    fun `ping encodes to the golden bytes`() {
        assertContentEquals(vector("control_ping.bin"), Framing.encodeControl(ping))
    }

    @Test
    fun `golden ping decodes back`() {
        val decoder = EnvelopeDecoder()
        decoder.push(vector("control_ping.bin"))
        val envelope = decoder.next()!!
        assertEquals(Channel.Control, envelope.channel)
        assertEquals(ping, Framing.decodeControl(envelope.payload))
        assertNull(decoder.next())
    }

    @Test
    fun `media fragment encodes to the golden bytes`() {
        val data = byteArrayOf(0xAA.toByte(), 0xBB.toByte())
        assertContentEquals(vector("media_single_fragment.bin"), Framing.encodeMedia(goldenMediaHeader, data))
    }

    @Test
    fun `golden media fragment parses into header and data`() {
        val decoder = EnvelopeDecoder()
        decoder.push(vector("media_single_fragment.bin"))
        val envelope = decoder.next()!!
        assertEquals(Channel.Media, envelope.channel)
        val (header, data) = MediaHeader.parse(envelope.payload)
        assertEquals(goldenMediaHeader, header)
        assertTrue(header.has(MediaFlags.KEYFRAME))
        assertContentEquals(byteArrayOf(0xAA.toByte(), 0xBB.toByte()), data.toByteArray())
    }

    @Test
    fun `two fragment vector joins into one keyframe`() {
        val decoder = EnvelopeDecoder()
        decoder.push(vector("media_two_fragments.bin"))
        val parts = generateSequence { decoder.next() }.map { MediaHeader.parse(it.payload) }.toList()

        assertEquals(listOf(7, 8), parts.map { it.first.seq })
        assertEquals(listOf(0, 1), parts.map { it.first.fragmentIndex })
        assertTrue(parts[0].first.has(MediaFlags.KEYFRAME))
        assertTrue(parts[1].first.has(MediaFlags.END_OF_FRAME))
        assertTrue(parts.all { it.first.ptsNs == 1000L })
        val joined = parts.joinToString("") { it.second.utf8() }
        assertEquals("KEY-FRAME", joined)
    }

    @Test
    fun `reserved channel is passed through for skipping`() {
        val decoder = EnvelopeDecoder()
        decoder.push(vector("reserved_channel.bin"))
        val envelope = decoder.next()!!
        assertEquals(Channel.Reserved(0x02), envelope.channel)
        assertEquals(byteArrayOf(0xFF.toByte()).toByteString(), envelope.payload)
    }

    @Test
    fun `byte by byte input completes only on the last byte`() {
        val bytes = vector("control_ping.bin")
        val decoder = EnvelopeDecoder()
        bytes.forEachIndexed { index, byte ->
            decoder.push(byteArrayOf(byte))
            assertEquals(index == bytes.lastIndex, decoder.next() != null)
        }
    }

    @Test
    fun `coalesced envelopes are split`() {
        val decoder = EnvelopeDecoder()
        decoder.push(vector("control_ping.bin") + vector("media_single_fragment.bin"))
        assertEquals(Channel.Control, decoder.next()!!.channel)
        assertEquals(Channel.Media, decoder.next()!!.channel)
        assertNull(decoder.next())
        assertEquals(0, decoder.bufferedLength)
    }

    @Test
    fun `invalid channel fails fast`() {
        val decoder = EnvelopeDecoder()
        decoder.push(byteArrayOf(0x10, 0, 0, 0, 0))
        assertFailsWith<ProtocolException> { decoder.next() }
    }

    @Test
    fun `oversized payload fails before it is buffered`() {
        val decoder = EnvelopeDecoder(maxPayload = 8)
        decoder.push(byteArrayOf(0x01, 0x09, 0, 0, 0))
        assertFailsWith<ProtocolException> { decoder.next() }
    }

    @Test
    fun `short media payload is rejected`() {
        assertFailsWith<ProtocolException> { MediaHeader.parse(ByteArray(15).toByteString()) }
    }

    @Test
    fun `decoder grows for envelopes larger than its initial buffer`() {
        val big = ByteArray(200 * 1024) { (it % 251).toByte() }
        val decoder = EnvelopeDecoder()
        decoder.push(Framing.encodeEnvelope(Channel.Media, big))
        assertContentEquals(big, decoder.next()!!.payload.toByteArray())
    }
}

package io.encryptedcicada.rakulens.core

import io.encryptedcicada.rakulens.protocol.Channel
import io.encryptedcicada.rakulens.protocol.EnvelopeDecoder
import io.encryptedcicada.rakulens.protocol.Framing
import io.encryptedcicada.rakulens.protocol.MediaFlags
import io.encryptedcicada.rakulens.protocol.MediaFragmenter
import io.encryptedcicada.rakulens.protocol.MediaHeader
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import proto.v1.CommitRequest
import proto.v1.ControlMessage
import proto.v1.FormatProposal
import proto.v1.Hello
import proto.v1.Ping
import proto.v1.ProbeRequest
import proto.v1.ProtocolVersion
import proto.v1.Role
import proto.v1.StreamStart

/** Plays the host against the real transport + session over piped streams. */
class TransportTest {
    /** Backend that, on start, sends fixed frames from its own thread like an encoder would. */
    private class ScriptedFrames(private val frames: List<Triple<ByteArray, Boolean, Boolean>>) : MediaBackend {
        private var worker: Thread? = null
        override fun prepare(format: FormatProposal) = Prepared()
        override fun start(sink: SharedWriter) {
            sink.beginStream()
            worker = thread {
                frames.forEachIndexed { i, (data, keyframe, config) ->
                    sink.sendFrame(data, 0, data.size, i * 33_000_000L, keyframe, config)
                }
            }
        }
        override fun stop() {
            worker?.join(1000)
        }
        override fun requestKeyframe() = Unit
    }

    /** The host's side of the pipe pair. */
    private class FakeHost(backend: MediaBackend, silenceTimeoutMs: Long = Transport.HOST_SILENCE_TIMEOUT_MS) {
        private val toPhone = PipedOutputStream()
        private val phoneIn = PipedInputStream(toPhone, 1 shl 20)
        private val phoneOut = PipedOutputStream()
        private val fromPhone = PipedInputStream(phoneOut, 1 shl 20)
        private val decoder = EnvelopeDecoder()
        val stop = AtomicBoolean(false)

        val session = AccessorySession("Pipe Phone", "test", testPhone(), backend)
        val phone = thread(name = "fake-phone") {
            runCatching { Transport.serve(phoneIn, phoneOut, session, stop, silenceTimeoutMs) }
            phoneOut.close()
        }

        fun send(vararg messages: ControlMessage) {
            messages.forEach { toPhone.write(Framing.encodeControl(it)) }
            toPhone.flush()
        }

        /** Reads envelopes until [count] arrived. */
        fun receive(count: Int): List<io.encryptedcicada.rakulens.protocol.Envelope> {
            val received = mutableListOf<io.encryptedcicada.rakulens.protocol.Envelope>()
            val buffer = ByteArray(64 * 1024)
            while (received.size < count) {
                decoder.next()?.let { received += it; continue }
                val n = fromPhone.read(buffer)
                check(n >= 0) { "phone closed the stream after ${received.size} envelopes" }
                decoder.push(buffer, 0, n)
            }
            return received
        }

        fun close() {
            toPhone.close()
            phone.join(TimeUnit.SECONDS.toMillis(2))
        }
    }

    private val hello = ControlMessage(
        hello = Hello(protocol_version = ProtocolVersion(major = 1), role = Role.ROLE_HOST),
    )

    @Test
    fun `hello and ping are answered over the transport`() {
        val host = FakeHost(NoMedia)
        host.send(hello, ControlMessage(ping = Ping(nonce = 3)))
        val replies = host.receive(4).map { Framing.decodeControl(it.payload) }
        assertEquals("Pipe Phone", replies[0].hello?.device_id)
        assertTrue(replies[1].camera_list != null && replies[2].capability_list != null)
        assertEquals(3L, replies[3].pong?.nonce)
        host.close()
        assertTrue(!host.phone.isAlive, "transport ends when the host closes the stream")
    }

    @Test
    fun `frames bigger than a fragment arrive fragmented after a commit`() {
        val bigKeyframe = ByteArray(MediaFragmenter.DEFAULT_MAX_FRAGMENT_DATA + 1000) { (it % 251).toByte() }
        val host = FakeHost(
            ScriptedFrames(
                listOf(
                    Triple("SPSPPS".toByteArray(), false, true),
                    Triple(bigKeyframe, true, false),
                ),
            ),
        )
        val proposal = h264("", 1280, 720, 30)
        host.send(hello)
        host.receive(3)
        host.send(ControlMessage(probe_request = ProbeRequest(proposal = proposal)))
        val offer = Framing.decodeControl(host.receive(1).single().payload).probe_response!!.achievable!!
        host.send(ControlMessage(commit_request = CommitRequest(proposal = offer)))
        host.receive(1) // CommitAck
        host.send(ControlMessage(stream_start = StreamStart()))

        // Codec config (1 fragment) + keyframe (2 fragments).
        val media = host.receive(3).map {
            assertEquals(Channel.Media, it.channel)
            MediaHeader.parse(it.payload)
        }
        assertTrue(media[0].first.has(MediaFlags.CODEC_CONFIG) && media[0].first.has(MediaFlags.DISCONTINUITY))
        assertEquals(listOf(1, 2), media.drop(1).map { it.first.seq })
        assertTrue(media[2].first.has(MediaFlags.END_OF_FRAME) && media[1].first.has(MediaFlags.KEYFRAME))
        val joined = media.drop(1).fold(ByteArray(0)) { acc, part -> acc + part.second.toByteArray() }
        assertContentEquals(bigKeyframe, joined)
        host.close()
    }

    /** Counts stop() calls, i.e. how often capture was released. */
    private class CountingBackend : MediaBackend by NoMedia {
        @Volatile var stops = 0
        override fun stop() {
            stops++
        }
    }

    @Test
    fun `a silent host stops capture and a new hello starts over`() {
        val backend = CountingBackend()
        val host = FakeHost(backend, silenceTimeoutMs = 200)
        host.send(hello)
        host.receive(3)
        val proposal = h264("", 1280, 720, 30)
        host.send(ControlMessage(probe_request = ProbeRequest(proposal = proposal)))
        val offer = Framing.decodeControl(host.receive(1).single().payload).probe_response!!.achievable!!
        host.send(ControlMessage(commit_request = CommitRequest(proposal = offer)))
        host.receive(1)
        host.send(ControlMessage(stream_start = StreamStart()))

        // The host "dies": no more bytes, the stream stays open.
        val deadline = System.currentTimeMillis() + 2000
        while (host.session.isEstablished && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertTrue(!host.session.isEstablished, "watchdog noticed the silence")
        assertTrue(!host.session.isStreaming && host.session.committed == null)
        assertTrue(host.phone.isAlive, "transport keeps waiting for the next host")

        // A new host process says Hello on the same link.
        host.send(hello)
        assertEquals("Pipe Phone", Framing.decodeControl(host.receive(3)[0].payload).hello?.device_id)
        assertTrue(host.session.isEstablished)
        host.close()
    }
}

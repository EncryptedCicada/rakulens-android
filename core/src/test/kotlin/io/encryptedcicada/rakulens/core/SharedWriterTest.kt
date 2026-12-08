package io.encryptedcicada.rakulens.core

import io.encryptedcicada.rakulens.protocol.Channel
import io.encryptedcicada.rakulens.protocol.EnvelopeDecoder
import io.encryptedcicada.rakulens.protocol.Framing
import io.encryptedcicada.rakulens.protocol.MediaHeader
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import proto.v1.ControlMessage
import proto.v1.Pong

class SharedWriterTest {
    /** A host that stops reading: the first write blocks until [release]. */
    private class StalledHost : OutputStream() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val written = ByteArrayOutputStream()

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            entered.countDown()
            release.await()
            synchronized(written) { written.write(b, off, len) }
        }
    }

    private fun frame(size: Int, fill: Int) = ByteArray(size) { fill.toByte() }

    @Test
    fun `a stalled host never blocks callers and dropped deltas wait for a keyframe`() {
        val host = StalledHost()
        val writer = SharedWriter(host, maxQueuedMediaBytes = 10_000)
        val started = System.nanoTime()

        writer.beginStream()
        assertTrue(writer.sendFrame(frame(4000, 1), 0, 4000, 0, keyframe = true, codecConfig = false))
        assertTrue(host.entered.await(1, TimeUnit.SECONDS), "writer thread is now stuck in write()")
        assertTrue(writer.sendFrame(frame(4000, 2), 0, 4000, 1, keyframe = false, codecConfig = false))
        assertTrue(writer.sendFrame(frame(4000, 3), 0, 4000, 2, keyframe = false, codecConfig = false))
        // Queue full: dropped, and so is the next delta even though it would fit.
        assertFalse(writer.sendFrame(frame(4000, 4), 0, 4000, 3, keyframe = false, codecConfig = false))
        assertFalse(writer.sendFrame(frame(100, 5), 0, 100, 4, keyframe = false, codecConfig = false))
        // Codec config passes, and a keyframe resumes the stream.
        writer.discardMedia()
        assertTrue(writer.sendFrame(frame(100, 6), 0, 100, 5, keyframe = false, codecConfig = true))
        assertTrue(writer.sendFrame(frame(1000, 7), 0, 1000, 6, keyframe = true, codecConfig = false))
        writer.sendControl(listOf(ControlMessage(pong = Pong(nonce = 9))))

        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(elapsedMs < 1000, "callers returned without waiting for the host (${elapsedMs} ms)")

        host.release.countDown()
        assertTrue(writer.awaitIdle(2000))
        writer.close()

        val decoder = EnvelopeDecoder()
        decoder.push(host.written.toByteArray(), 0, host.written.size())
        val envelopes = generateSequence { decoder.next() }.toList()
        // The frame already being written, then control ahead of the queued video.
        assertEquals(listOf(Channel.Media, Channel.Control, Channel.Media, Channel.Media), envelopes.map { it.channel })
        assertEquals(9L, Framing.decodeControl(envelopes[1].payload).pong?.nonce)
        val media = envelopes.filter { it.channel == Channel.Media }.map { MediaHeader.parse(it.payload) }
        // Dropped frames spent no sequence numbers; discarded ones did (the host resyncs on
        // the keyframe either way).
        assertEquals(listOf(1, 6, 7), media.map { it.second.toByteArray().first().toInt() })
        assertTrue(media[2].first.seq > media[1].first.seq)
    }

    @Test
    fun `a write failure is reported and stops further queueing`() {
        val broken = object : OutputStream() {
            override fun write(b: Int) = throw java.io.IOException("gone")
            override fun write(b: ByteArray, off: Int, len: Int) = throw java.io.IOException("gone")
        }
        val writer = SharedWriter(broken)
        writer.sendControl(listOf(ControlMessage(pong = Pong(nonce = 1))))
        writer.awaitIdle(1000)
        assertTrue(writer.failure != null)
        assertFalse(writer.sendFrame(frame(10, 1), 0, 10, 0, keyframe = true, codecConfig = false))
        writer.close()
    }
}

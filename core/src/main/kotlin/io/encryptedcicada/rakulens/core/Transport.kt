package io.encryptedcicada.rakulens.core

import io.encryptedcicada.rakulens.protocol.Channel
import io.encryptedcicada.rakulens.protocol.EnvelopeDecoder
import io.encryptedcicada.rakulens.protocol.Framing
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Logger

/**
 * Blocking read loop over the accessory streams.
 *
 * Plain InputStream/OutputStream, so tests run it over piped streams instead of USB.
 */
object Transport {
    /**
     * Size of every `read()` on the accessory.
     *
     * NOTE: Must stay >= 16 KiB. The kernel's accessory driver (f_accessory) receives up to
     * 16 KiB per USB request and copies at most the length we ask for into our buffer,
     * silently **dropping the rest**. A smaller read buffer loses protocol bytes.
     */
    const val ACCESSORY_READ_SIZE = 16 * 1024

    /**
     * Silence after which the host counts as gone. The host pings every second, so 3 s means
     * three missed pings (the host uses the same timeout for our pongs).
     */
    const val HOST_SILENCE_TIMEOUT_MS = 3_000L

    private val log: Logger = Logger.getLogger("rakulens.transport")

    /**
     * Runs [session] until the host disconnects (end of stream), [stop] is set, or a protocol
     * or I/O error occurs (thrown). Capture is always stopped when this returns.
     *
     * [output] becomes the session's [SharedWriter]: control replies (this thread) and video
     * (the media backend's thread) share it.
     *
     * NOTE: `read()` blocks, so a stop request is noticed on the next incoming bytes. The host
     * pings every second while a session is up, so that's at most ~1 s.
     *
     * A host that vanishes without the cable being unplugged (process killed) leaves `read()`
     * blocked forever: no end of stream arrives. A watchdog thread notices the silence after
     * [silenceTimeoutMs] and stops capture ([AccessorySession.onHostSilent]); the read keeps
     * waiting for the next host's Hello.
     */
    fun serve(
        input: InputStream,
        output: OutputStream,
        session: AccessorySession,
        stop: AtomicBoolean,
        silenceTimeoutMs: Long = HOST_SILENCE_TIMEOUT_MS,
    ) {
        val writer = SharedWriter(output)
        session.attachWriter(writer)
        val lastReceived = AtomicLong(System.nanoTime())
        val watchdog = Thread({ watch(session, lastReceived, silenceTimeoutMs) }, "rakulens-host-watchdog").apply {
            isDaemon = true
            start()
        }
        try {
            loop(input, writer, session, stop, lastReceived)
        } finally {
            watchdog.interrupt()
            session.shutdown()
            writer.close()
        }
    }

    /** Reports silence once per quiet spell (new bytes re-arm it). */
    private fun watch(session: AccessorySession, lastReceived: AtomicLong, timeoutMs: Long) {
        var reportedFor = -1L
        try {
            while (true) {
                Thread.sleep(minOf(500L, timeoutMs / 4).coerceAtLeast(10L))
                val last = lastReceived.get()
                val silentMs = (System.nanoTime() - last) / 1_000_000
                if (silentMs >= timeoutMs && last != reportedFor && session.isEstablished) {
                    reportedFor = last
                    session.onHostSilent()
                }
            }
        } catch (_: InterruptedException) {
            // Transport ended.
        }
    }

    private fun loop(
        input: InputStream,
        writer: SharedWriter,
        session: AccessorySession,
        stop: AtomicBoolean,
        lastReceived: AtomicLong,
    ) {
        val decoder = EnvelopeDecoder()
        val buffer = ByteArray(ACCESSORY_READ_SIZE)
        log.info("Accessory transport started.")

        while (!stop.get()) {
            val read = input.read(buffer)
            if (read < 0) {
                log.info("Host closed the accessory stream.")
                return
            }
            if (read == 0) continue
            lastReceived.set(System.nanoTime())
            decoder.push(buffer, 0, read)

            val replies = buildList {
                while (true) {
                    val envelope = decoder.next() ?: break
                    when (envelope.channel) {
                        Channel.Control -> addAll(session.handle(Framing.decodeControl(envelope.payload)))
                        // The host never sends media; reserved channels are skipped by design.
                        else -> log.fine("Skipping envelope on ${envelope.channel}.")
                    }
                }
            }
            // One write per batch of replies.
            writer.sendControl(replies)
            writer.failure?.let { throw it }
        }
        log.info("Stop requested.")
    }
}

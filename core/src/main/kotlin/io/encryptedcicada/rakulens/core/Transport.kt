package io.encryptedcicada.rakulens.core

import io.encryptedcicada.rakulens.protocol.Channel
import io.encryptedcicada.rakulens.protocol.EnvelopeDecoder
import io.encryptedcicada.rakulens.protocol.Framing
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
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
     */
    // TODO: [feature] Notice a silently vanished host (no ping for N seconds) without relying on
    // the cable being unplugged.
    fun serve(input: InputStream, output: OutputStream, session: AccessorySession, stop: AtomicBoolean) {
        val writer = SharedWriter(output)
        session.attachWriter(writer)
        try {
            loop(input, writer, session, stop)
        } finally {
            session.shutdown()
        }
    }

    private fun loop(input: InputStream, writer: SharedWriter, session: AccessorySession, stop: AtomicBoolean) {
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
        }
        log.info("Stop requested.")
    }
}

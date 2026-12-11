package io.encryptedcicada.rakulens.core

import io.encryptedcicada.rakulens.protocol.Framing
import io.encryptedcicada.rakulens.protocol.MediaFragmenter
import java.io.IOException
import java.io.OutputStream
import java.util.logging.Logger
import proto.v1.ControlMessage
import proto.v1.ErrorCode
import proto.v1.FormatProposal

/**
 * The one write path to the host. The session thread queues control replies, the encoder
 * thread queues video, and a dedicated writer thread does the actual (blocking) writes.
 *
 * Callers never block on the host: if it stops reading (process died, laptop asleep) the
 * writer thread blocks alone. Control replies and capture teardown carry on, and video is
 * dropped once [maxQueuedMediaBytes] are waiting.
 *
 * Control messages jump ahead of queued video; envelopes are never interleaved. Each control
 * batch and each media fragment is a single `write` + `flush`: the kernel's accessory driver
 * splits it into USB packets and terminates it properly.
 */
class SharedWriter(
    private val output: OutputStream,
    /** Video waiting beyond this is dropped (~1.5 s of 720p30 at the default bitrate). */
    private val maxQueuedMediaBytes: Int = DEFAULT_MAX_QUEUED_MEDIA_BYTES,
) {
    private val lock = Object()
    private val fragmenter = MediaFragmenter()
    private val control = ArrayDeque<ByteArray>()
    private val media = ArrayDeque<ByteArray>()
    private var queuedMediaBytes = 0
    private var closed = false

    /** The writer thread is in the middle of a write (for [awaitIdle]). */
    private var writing = false

    /** Set after video was dropped; only a keyframe can resume the stream. */
    private var awaitingKeyframe = false

    /** First write failure, if any. Once set, everything queued is discarded. */
    @Volatile var failure: IOException? = null
        private set

    private val thread = Thread(::writeLoop, "rakulens-writer").apply {
        isDaemon = true
        start()
    }

    /** Queues control messages as one batch. Never blocks. */
    fun sendControl(messages: List<ControlMessage>) {
        if (messages.isEmpty()) return
        val bytes = messages.fold(ByteArray(0)) { acc, message -> acc + Framing.encodeControl(message) }
        synchronized(lock) {
            if (closed || failure != null) return
            control.addLast(bytes)
            lock.notifyAll()
        }
    }

    /** The next frame starts a new stream: its first fragment carries DISCONTINUITY. */
    fun beginStream() {
        synchronized(lock) {
            fragmenter.beginStream()
            awaitingKeyframe = false
        }
    }

    /**
     * Queues one encoded frame as fragments. Never blocks.
     *
     * Returns `false` if the frame was dropped: the host isn't keeping up, or an earlier drop
     * left the decoder needing a keyframe. The caller should then ask the encoder for one.
     *
     * NOTE: A frame is dropped whole, before fragmenting, so no `seq` is spent on it. Every
     * delta after a drop is dropped too (it references the lost frame) until a keyframe fits.
     */
    fun sendFrame(
        data: ByteArray,
        offset: Int,
        length: Int,
        ptsNs: Long,
        keyframe: Boolean,
        codecConfig: Boolean,
    ): Boolean = synchronized(lock) {
        if (closed || failure != null) return false
        val fits = queuedMediaBytes + length <= maxQueuedMediaBytes
        // SPS/PPS alone don't resume the stream, but are harmless (and small) to send.
        val usable = keyframe || codecConfig || !awaitingKeyframe
        if (!fits || !usable) {
            if (!codecConfig) awaitingKeyframe = true
            return false
        }
        if (keyframe) awaitingKeyframe = false

        // Fragmenting under the lock keeps `seq` consistent with the queue order.
        for (fragment in fragmenter.fragment(data, ptsNs, keyframe, codecConfig, offset, length)) {
            media.addLast(fragment)
            queuedMediaBytes += fragment.size
        }
        lock.notifyAll()
        true
    }

    /** Drops queued video, e.g. when capture stops or a new host session begins. */
    fun discardMedia() {
        synchronized(lock) {
            media.clear()
            queuedMediaBytes = 0
        }
    }

    /**
     * Stops the writer thread once it finishes the write in progress. Doesn't wait: a write
     * blocked on a vanished host only ends when the accessory is closed.
     */
    fun close() {
        synchronized(lock) {
            closed = true
            control.clear()
            discardMedia()
            lock.notifyAll()
        }
    }

    /** Waits until everything queued so far is written (tests). */
    fun awaitIdle(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            while ((control.isNotEmpty() || media.isNotEmpty() || writing) && failure == null) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) return false
                lock.wait(left)
            }
        }
        return true
    }

    private fun writeLoop() {
        while (true) {
            val next = synchronized(lock) {
                while (!closed && control.isEmpty() && media.isEmpty()) lock.wait()
                if (closed) return
                writing = true
                control.removeFirstOrNull()
                    ?: media.removeFirst().also { queuedMediaBytes -= it.size }
            }
            try {
                output.write(next)
                output.flush()
            } catch (e: IOException) {
                log.warning("Write to the host failed: $e")
                synchronized(lock) {
                    failure = e
                    control.clear()
                    discardMedia()
                    writing = false
                    lock.notifyAll()
                }
                return
            }
            synchronized(lock) {
                writing = false
                lock.notifyAll()
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_QUEUED_MEDIA_BYTES = 512 * 1024
        private val log: Logger = Logger.getLogger("rakulens.writer")
    }
}

/** What a successful [MediaBackend.prepare] tells the host along with CommitAck. */
data class Prepared(
    /** Clockwise rotation for an upright picture ([Orientation.rotationDegrees]). */
    val rotationDegrees: Int = 0,
)

/** Why the backend couldn't do what the session asked. [code] goes to the host verbatim. */
class BackendException(val code: ErrorCode, message: String) : Exception(message)

/**
 * Capture + encode, driven by the session. The camera implements it in the app; tests use
 * [NoMedia] or scripted fakes.
 */
interface MediaBackend {
    /** Gets ready to stream [format] (open camera, configure encoder). Called on CommitRequest;
     * throwing [BackendException] refuses the commit, so failures stay negotiation failures. */
    fun prepare(format: FormatProposal): Prepared

    /** Starts producing frames into [sink] (StreamStart). Requires a successful [prepare].
     * When [SharedWriter.sendFrame] returns false, the backend should request a keyframe. */
    fun start(sink: SharedWriter)

    /** Stops streaming and releases camera and encoder. Safe to call any time. */
    fun stop()

    /** Asks the encoder for an IDR frame as soon as possible. */
    fun requestKeyframe()
}

/** Backend that accepts everything and never produces frames (control path only). */
object NoMedia : MediaBackend {
    override fun prepare(format: FormatProposal) = Prepared()
    override fun start(sink: SharedWriter) = Unit
    override fun stop() = Unit
    override fun requestKeyframe() = Unit
}

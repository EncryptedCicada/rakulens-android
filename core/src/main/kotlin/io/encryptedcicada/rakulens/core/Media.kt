package io.encryptedcicada.rakulens.core

import io.encryptedcicada.rakulens.protocol.Framing
import io.encryptedcicada.rakulens.protocol.MediaFragmenter
import java.io.OutputStream
import proto.v1.ControlMessage
import proto.v1.ErrorCode
import proto.v1.FormatProposal

/**
 * The one write path to the host. The session thread writes control replies through it, the
 * encoder thread writes video; the lock keeps a message from ever being interleaved with
 * another.
 *
 * Each [sendControl] batch and each media fragment is a single `write` + `flush`: the kernel's
 * accessory driver splits it into USB packets and terminates it properly.
 */
class SharedWriter(private val output: OutputStream) {
    private val lock = Any()
    private val fragmenter = MediaFragmenter()

    /** Writes control messages as one batch. */
    fun sendControl(messages: List<ControlMessage>) {
        if (messages.isEmpty()) return
        val bytes = messages.fold(ByteArray(0)) { acc, message -> acc + Framing.encodeControl(message) }
        synchronized(lock) {
            output.write(bytes)
            output.flush()
        }
    }

    /** The next frame starts a new stream: its first fragment carries DISCONTINUITY. */
    fun beginStream() {
        synchronized(lock) { fragmenter.beginStream() }
    }

    /**
     * Sends one encoded frame, fragment by fragment, taking the lock per fragment so control
     * replies can slip in between.
     */
    fun sendFrame(
        data: ByteArray,
        offset: Int,
        length: Int,
        ptsNs: Long,
        keyframe: Boolean,
        codecConfig: Boolean,
    ) {
        // Fragmenting under the lock keeps `seq` consistent with the write order.
        val fragments = synchronized(lock) {
            fragmenter.fragment(data, ptsNs, keyframe, codecConfig, offset, length)
        }
        for (fragment in fragments) {
            synchronized(lock) {
                output.write(fragment)
                output.flush()
            }
        }
    }
}

/** Why the backend couldn't do what the session asked. [code] goes to the host verbatim. */
class BackendException(val code: ErrorCode, message: String) : Exception(message)

/**
 * Capture + encode, driven by the session. The camera implements it in the app; tests use
 * [NoMedia] or scripted fakes.
 */
interface MediaBackend {
    /** Gets ready to stream [format] (open camera, configure encoder). Called on CommitRequest;
     * throwing [BackendException] refuses the commit, so failures stay negotiation failures. */
    fun prepare(format: FormatProposal)

    /** Starts producing frames into [sink] (StreamStart). Requires a successful [prepare]. */
    fun start(sink: SharedWriter)

    /** Stops streaming and releases camera and encoder. Safe to call any time. */
    fun stop()

    /** Asks the encoder for an IDR frame as soon as possible. */
    fun requestKeyframe()
}

/** Backend that accepts everything and never produces frames (control path only). */
object NoMedia : MediaBackend {
    override fun prepare(format: FormatProposal) = Unit
    override fun start(sink: SharedWriter) = Unit
    override fun stop() = Unit
    override fun requestKeyframe() = Unit
}

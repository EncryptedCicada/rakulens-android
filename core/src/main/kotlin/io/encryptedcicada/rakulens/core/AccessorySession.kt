package io.encryptedcicada.rakulens.core

import io.encryptedcicada.rakulens.protocol.Framing
import java.util.logging.Logger
import proto.v1.CommitAck
import proto.v1.ControlMessage
import proto.v1.ErrorCode
import proto.v1.ErrorMessage
import proto.v1.FormatProposal
import proto.v1.Hello
import proto.v1.Pong
import proto.v1.ProbeResponse
import proto.v1.ProtocolVersion
import proto.v1.Role

/**
 * Accessory (phone) side of a protocol session: control messages in, replies out. Capture is
 * delegated to a [MediaBackend]. No I/O of its own, so it is unit tested on the desktop.
 *
 * Thread-safe: the transport's read thread calls [handle], its watchdog calls [onHostSilent].
 */
class AccessorySession(
    /** Human readable phone name sent in Hello, e.g. "OnePlus CPH2649". */
    private val deviceName: String,
    private val appVersion: String,
    private val capabilities: PhoneCapabilities,
    private val backend: MediaBackend,
) {
    private enum class State {
        /** Waiting for the host's Hello. The host always speaks first. */
        AWAITING_HELLO,
        ESTABLISHED,
    }

    private var state = State.AWAITING_HELLO
    private var writer: SharedWriter? = null

    /** Format locked by the last CommitRequest (the backend is prepared for it). */
    var committed: FormatProposal? = null
        private set

    /** Whether the host asked us to stream (StreamStart without a later StreamStop). */
    var isStreaming: Boolean = false
        private set

    val isEstablished: Boolean get() = state == State.ESTABLISHED

    /** Gives the session the write path video should use. */
    fun attachWriter(writer: SharedWriter) {
        this.writer = writer
    }

    /** Stops any capture; called when the transport ends or the host restarts the session. */
    @Synchronized
    fun shutdown() {
        backend.stop()
        // Video still queued belongs to the stream that just ended.
        writer?.discardMedia()
        isStreaming = false
        committed = null
    }

    /**
     * The host stopped talking (no bytes, not even pings) while the session was up: its
     * process probably died with the cable still plugged in, which the phone can't see
     * otherwise. Stops capture and waits for a new Hello.
     *
     * NOTE: If the host was only stalled and comes back with a Ping instead of a Hello, it gets
     * a protocol error and ends its session: a visible failure rather than a silent stream
     * without video.
     */
    @Synchronized
    fun onHostSilent() {
        if (state != State.ESTABLISHED) return
        log.warning("Host went silent; stopping capture and waiting for a new Hello.")
        shutdown()
        state = State.AWAITING_HELLO
    }

    /** Handles one control message from the host and returns the replies to send, in order. */
    @Synchronized
    fun handle(message: ControlMessage): List<ControlMessage> {
        if (state == State.AWAITING_HELLO) {
            val hello = message.hello
            return if (hello != null) {
                onHostHello(hello)
            } else {
                log.warning("Message before Hello: $message")
                listOf(error(ErrorCode.ERROR_CODE_PROTOCOL_VIOLATION, "expected Hello first"))
            }
        }

        // NOTE: Locals because Kotlin can't smart-cast properties of classes from another module
        // (the Wire-generated messages live in :protocol).
        val ping = message.ping
        val hello = message.hello
        val probe = message.probe_request
        val commit = message.commit_request
        return when {
            ping != null -> listOf(ControlMessage(pong = Pong(nonce = ping.nonce)))
            message.pong != null -> emptyList()
            // The host process restarted while the cable stayed plugged in (the phone stays in
            // accessory mode, so this app keeps running). Treat it as a new session.
            hello != null -> {
                log.info("Host sent a new Hello; restarting the session.")
                state = State.AWAITING_HELLO
                shutdown()
                onHostHello(hello)
            }
            probe != null -> listOf(onProbe(probe.proposal ?: FormatProposal()))
            commit != null -> listOf(onCommit(commit.proposal ?: FormatProposal()))
            message.stream_start != null -> onStreamStart()
            message.stream_stop != null -> {
                log.info("StreamStop: stopping capture.")
                shutdown()
                emptyList()
            }
            message.request_keyframe != null -> {
                if (isStreaming) backend.requestKeyframe()
                emptyList()
            }
            // TODO: [feature] Camera controls (milestone A4). Ignored rather than answered with an
            // error: outside a negotiation the host treats an error as fatal for the session.
            message.control_set != null -> emptyList()
            else -> {
                // Unknown message type (newer peer) or something we don't expect: ignored.
                log.fine("Ignoring message: $message")
                emptyList()
            }
        }
    }

    private fun onHostHello(host: Hello): List<ControlMessage> {
        val hostMajor = host.protocol_version?.major ?: 0
        if (hostMajor != Framing.PROTOCOL_VERSION_MAJOR) {
            log.warning("Host speaks protocol v$hostMajor, we speak v${Framing.PROTOCOL_VERSION_MAJOR}.")
            return listOf(
                error(
                    ErrorCode.ERROR_CODE_VERSION_MISMATCH,
                    "accessory speaks v${Framing.PROTOCOL_VERSION_MAJOR}.${Framing.PROTOCOL_VERSION_MINOR}",
                ),
            )
        }

        log.info("Host '${host.device_id}' ${host.app_version} connected (link speed ${host.usb_link_speed}).")
        state = State.ESTABLISHED
        return listOf(
            ControlMessage(
                hello = Hello(
                    protocol_version = ProtocolVersion(
                        major = Framing.PROTOCOL_VERSION_MAJOR,
                        minor = Framing.PROTOCOL_VERSION_MINOR,
                    ),
                    role = Role.ROLE_ACCESSORY,
                    device_id = deviceName,
                    app_version = appVersion,
                    max_control_message_size = MAX_CONTROL_MESSAGE_SIZE,
                    max_media_fragment_size = Framing.DEFAULT_MAX_PAYLOAD,
                    // Echo the host's id so both logs correlate on it.
                    session_id = host.session_id,
                ),
            ),
            ControlMessage(camera_list = capabilities.cameraList()),
            ControlMessage(capability_list = capabilities.capabilityList()),
        )
    }

    private fun onProbe(proposal: FormatProposal): ControlMessage {
        val response = when (val verdict = capabilities.evaluate(proposal)) {
            is Evaluation.Accept -> ProbeResponse(achievable = verdict.format, accepted = true)
            is Evaluation.CounterOffer -> ProbeResponse(achievable = verdict.format, accepted = false)
            Evaluation.Impossible -> ProbeResponse(achievable = null, accepted = false)
        }
        log.info("Probe $proposal -> $response")
        return ControlMessage(probe_response = response)
    }

    /**
     * Commits only what would be accepted as-is (the host commits our counter-offer, so anything
     * else means host and phone disagree). The backend is prepared here, so CommitAck means
     * "camera and encoder ready" and failures stay negotiation failures.
     */
    private fun onCommit(proposal: FormatProposal): ControlMessage {
        val verdict = capabilities.evaluate(proposal)
        if (verdict !is Evaluation.Accept) {
            log.warning("Refusing to commit unsupported format $proposal")
            return error(ErrorCode.ERROR_CODE_UNSUPPORTED_FORMAT, "format not supported as-is; probe first")
        }
        // Renegotiation while streaming: release the old capture first.
        shutdown()
        val prepared = try {
            backend.prepare(verdict.format)
        } catch (e: BackendException) {
            log.warning("Couldn't prepare ${verdict.format}: ${e.message}")
            return error(e.code, e.message ?: "prepare failed")
        }
        log.info("Committed ${verdict.format}, display rotation ${prepared.rotationDegrees}°")
        committed = verdict.format
        return ControlMessage(
            commit_ack = CommitAck(committed = verdict.format, rotation_degrees = prepared.rotationDegrees),
        )
    }

    private fun onStreamStart(): List<ControlMessage> {
        if (committed == null) {
            return listOf(error(ErrorCode.ERROR_CODE_PROTOCOL_VIOLATION, "StreamStart before CommitAck"))
        }
        val sink = writer ?: run {
            log.warning("StreamStart without an attached writer; nothing to stream into.")
            return emptyList()
        }
        return try {
            backend.start(sink)
            log.info("Streaming started.")
            isStreaming = true
            emptyList()
        } catch (e: BackendException) {
            // Rare (prepare already opened everything). The host ends the session on this.
            log.warning("Couldn't start streaming: ${e.message}")
            shutdown()
            listOf(error(e.code, e.message ?: "start failed"))
        }
    }

    private fun error(code: ErrorCode, detail: String) =
        ControlMessage(error = ErrorMessage(code = code, detail = detail))

    private companion object {
        /** Largest control message we accept, advertised in our Hello. */
        const val MAX_CONTROL_MESSAGE_SIZE = 64 * 1024

        // java.util.logging: no Android dependency here; the app routes it to logcat.
        val log: Logger = Logger.getLogger("rakulens.session")
    }
}

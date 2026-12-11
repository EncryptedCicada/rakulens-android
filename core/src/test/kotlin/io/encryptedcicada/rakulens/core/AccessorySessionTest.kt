package io.encryptedcicada.rakulens.core

import java.io.ByteArrayOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import proto.v1.CommitRequest
import proto.v1.ControlMessage
import proto.v1.ErrorCode
import proto.v1.FormatProposal
import proto.v1.Hello
import proto.v1.Ping
import proto.v1.ProbeRequest
import proto.v1.ProtocolVersion
import proto.v1.Resolution
import proto.v1.Role
import proto.v1.StreamStart

class AccessorySessionTest {
    private fun session(backend: MediaBackend = NoMedia, caps: PhoneCapabilities = testPhone()) =
        AccessorySession("Test Phone", "0.1.0", caps, backend)

    private fun hostHello(major: Int = 1) = ControlMessage(
        hello = Hello(
            protocol_version = ProtocolVersion(major = major, minor = 0),
            role = Role.ROLE_HOST,
            session_id = 42,
        ),
    )

    private fun probe(p: FormatProposal) = ControlMessage(probe_request = ProbeRequest(proposal = p))
    private fun commit(p: FormatProposal) = ControlMessage(commit_request = CommitRequest(proposal = p))

    @Test
    fun `hello is answered with hello, cameras and capabilities`() {
        val s = session()
        val replies = s.handle(hostHello())
        assertTrue(s.isEstablished)
        assertEquals(3, replies.size)
        val hello = assertNotNull(replies[0].hello)
        assertEquals(Role.ROLE_ACCESSORY, hello.role)
        assertEquals(42L, hello.session_id)
        assertEquals("Test Phone", hello.device_id)
        assertEquals(2, replies[1].camera_list?.cameras?.size)
        assertEquals(2, replies[2].capability_list?.entries?.size)
    }

    @Test
    fun `ping before hello is a protocol violation`() {
        val s = session()
        val replies = s.handle(ControlMessage(ping = Ping(nonce = 1)))
        assertFalse(s.isEstablished)
        assertEquals(ErrorCode.ERROR_CODE_PROTOCOL_VIOLATION, replies.single().error?.code)
    }

    @Test
    fun `ping after hello gets a matching pong`() {
        val s = session()
        s.handle(hostHello())
        assertEquals(7L, s.handle(ControlMessage(ping = Ping(nonce = 7))).single().pong?.nonce)
    }

    @Test
    fun `a new hello restarts an established session`() {
        val s = session()
        s.handle(hostHello())
        assertNotNull(s.handle(hostHello())[0].hello)
        assertTrue(s.isEstablished)
    }

    @Test
    fun `major version mismatch is rejected`() {
        val s = session()
        assertEquals(ErrorCode.ERROR_CODE_VERSION_MISMATCH, s.handle(hostHello(major = 2)).single().error?.code)
        assertFalse(s.isEstablished)
    }

    @Test
    fun `probe counter-offers and the commit of the counter-offer is acked`() {
        val s = session()
        s.handle(hostHello())
        s.attachWriter(SharedWriter(ByteArrayOutputStream()))

        val response = assertNotNull(s.handle(probe(h264("1", 1920, 1080, 30))).single().probe_response)
        assertFalse(response.accepted)
        val offer = assertNotNull(response.achievable)
        assertEquals(Resolution(1280, 720), offer.resolution)

        assertEquals(offer, s.handle(commit(offer)).single().commit_ack?.committed)
        assertEquals(offer, s.committed)

        assertTrue(s.handle(ControlMessage(stream_start = StreamStart())).isEmpty())
        assertTrue(s.isStreaming)
    }

    @Test
    fun `commit of an unsupported format is refused`() {
        val s = session()
        s.handle(hostHello())
        assertEquals(ErrorCode.ERROR_CODE_UNSUPPORTED_FORMAT, s.handle(commit(h264("0", 3840, 2160, 60))).single().error?.code)
        assertNull(s.committed)
    }

    @Test
    fun `commit ack carries the backend's rotation`() {
        val upright = object : MediaBackend by NoMedia {
            override fun prepare(format: FormatProposal) = Prepared(rotationDegrees = 90)
        }
        val s = session(backend = upright)
        s.handle(hostHello())
        assertEquals(90, s.handle(commit(h264("0", 1280, 720, 30))).single().commit_ack?.rotation_degrees)
    }

    @Test
    fun `failed prepare refuses the commit with the backend's error`() {
        val busyCamera = object : MediaBackend by NoMedia {
            override fun prepare(format: FormatProposal) =
                throw BackendException(ErrorCode.ERROR_CODE_CAMERA_IN_USE, "camera busy")
        }
        val s = session(backend = busyCamera)
        s.handle(hostHello())
        assertEquals(ErrorCode.ERROR_CODE_CAMERA_IN_USE, s.handle(commit(h264("0", 1280, 720, 30))).single().error?.code)
        assertNull(s.committed)
    }

    @Test
    fun `stream start before commit is a protocol violation`() {
        val s = session()
        s.handle(hostHello())
        assertEquals(
            ErrorCode.ERROR_CODE_PROTOCOL_VIOLATION,
            s.handle(ControlMessage(stream_start = StreamStart())).single().error?.code,
        )
    }

    @Test
    fun `probe on a phone without cameras has no achievable format`() {
        val s = session(caps = PhoneCapabilities())
        s.handle(hostHello())
        val response = assertNotNull(s.handle(probe(h264("", 1280, 720, 30))).single().probe_response)
        assertFalse(response.accepted)
        assertNull(response.achievable)
    }
}

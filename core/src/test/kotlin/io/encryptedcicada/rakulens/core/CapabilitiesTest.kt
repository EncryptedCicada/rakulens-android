package io.encryptedcicada.rakulens.core

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import proto.v1.CameraFacing
import proto.v1.CameraInfo
import proto.v1.CapabilityEntry
import proto.v1.FormatProposal
import proto.v1.FrameRateRange
import proto.v1.MediaFormat
import proto.v1.Resolution

/** Back camera "0" (1080p/720p/480p, 15-30 fps) and front camera "1" (720p only). */
internal fun testPhone() = PhoneCapabilities(
    cameras = listOf(
        CameraInfo(id = "1", facing = CameraFacing.CAMERA_FACING_FRONT),
        CameraInfo(id = "0", facing = CameraFacing.CAMERA_FACING_BACK),
    ),
    entries = listOf(
        CapabilityEntry(
            format = MediaFormat.MEDIA_FORMAT_H264,
            supported_resolutions = listOf(Resolution(1920, 1080), Resolution(1280, 720), Resolution(640, 480)),
            frame_rate_range = FrameRateRange(min_fps = 15, max_fps = 30),
            camera_id = "0",
        ),
        CapabilityEntry(
            format = MediaFormat.MEDIA_FORMAT_H264,
            supported_resolutions = listOf(Resolution(1280, 720)),
            frame_rate_range = FrameRateRange(min_fps = 15, max_fps = 30),
            camera_id = "1",
        ),
    ),
)

internal fun h264(camera: String, width: Int, height: Int, fps: Int) = FormatProposal(
    format = MediaFormat.MEDIA_FORMAT_H264,
    resolution = Resolution(width, height),
    frame_rate_fps = fps,
    camera_id = camera,
)

class CapabilitiesTest {
    @Test
    fun `default camera is the first back camera`() {
        assertEquals("0", testPhone().defaultCameraId())
    }

    @Test
    fun `supported proposal is accepted with gaps filled`() {
        val verdict = assertIs<Evaluation.Accept>(testPhone().evaluate(h264("", 1280, 720, 30)))
        assertEquals("0", verdict.format.camera_id)
        assertTrue(verdict.format.target_bitrate_kbps >= 1000)
    }

    @Test
    fun `unsupported size gets the closest same-aspect counter-offer`() {
        val verdict = assertIs<Evaluation.CounterOffer>(testPhone().evaluate(h264("0", 2560, 1440, 30)))
        assertEquals(Resolution(1920, 1080), verdict.format.resolution)
    }

    @Test
    fun `fps is clamped into range`() {
        val verdict = assertIs<Evaluation.CounterOffer>(testPhone().evaluate(h264("0", 1280, 720, 60)))
        assertEquals(30, verdict.format.frame_rate_fps)
    }

    @Test
    fun `front camera counter-offers its only size`() {
        val verdict = assertIs<Evaluation.CounterOffer>(testPhone().evaluate(h264("1", 1920, 1080, 30)))
        assertEquals("1", verdict.format.camera_id)
        assertEquals(Resolution(1280, 720), verdict.format.resolution)
    }

    @Test
    fun `unknown camera is impossible`() {
        assertEquals(Evaluation.Impossible, testPhone().evaluate(h264("7", 1280, 720, 30)))
    }

    @Test
    fun `phone without cameras is impossible`() {
        assertEquals(Evaluation.Impossible, PhoneCapabilities().evaluate(h264("", 1280, 720, 30)))
    }

    @Test
    fun `no resolution and zero fps mean defaults`() {
        val verdict = assertIs<Evaluation.Accept>(testPhone().evaluate(FormatProposal(format = MediaFormat.MEDIA_FORMAT_H264)))
        assertEquals(Resolution(1280, 720), verdict.format.resolution)
        assertEquals(PhoneCapabilities.DEFAULT_FPS, verdict.format.frame_rate_fps)
    }

    @Test
    fun `encoder friendly sizes are filtered, deduplicated and sorted`() {
        val sizes = CameraSizes.encoderFriendly(
            listOf(1280 to 720, 3840 to 2160, 1920 to 1080, 176 to 144, 1280 to 720, 641 to 480),
        )
        assertEquals(listOf(Resolution(1920, 1080), Resolution(1280, 720)), sizes)
    }

    @Test
    fun `fps span covers all ranges`() {
        assertEquals(FrameRateRange(min_fps = 7, max_fps = 60), CameraSizes.fpsSpan(listOf(15 to 30, 30 to 30, 7 to 60)))
        assertNull(CameraSizes.fpsSpan(emptyList()))
    }

    @Test
    fun `fixed fps range is preferred`() {
        assertEquals(30 to 30, CameraSizes.pickFpsRange(listOf(15 to 30, 30 to 30), 30))
        assertEquals(24 to 30, CameraSizes.pickFpsRange(listOf(15 to 30, 24 to 30), 30))
        assertNull(CameraSizes.pickFpsRange(listOf(15 to 30), 60))
    }
}

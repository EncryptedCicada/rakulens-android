package io.encryptedcicada.rakulens.core

import proto.v1.CameraFacing
import proto.v1.CameraInfo
import proto.v1.CameraList
import proto.v1.CapabilityEntry
import proto.v1.CapabilityList
import proto.v1.FormatProposal
import proto.v1.FrameRateRange
import proto.v1.MediaFormat
import proto.v1.Resolution
import kotlin.math.abs

/**
 * What this phone can stream, and how proposals from the host are judged against it.
 *
 * Pure logic: the app fills it from Camera2, tests build one by hand.
 */
data class PhoneCapabilities(
    val cameras: List<CameraInfo> = emptyList(),
    /** One H.264 entry per camera (v1 is H.264 only). */
    val entries: List<CapabilityEntry> = emptyList(),
) {
    fun cameraList(): CameraList = CameraList(cameras = cameras)

    fun capabilityList(): CapabilityList = CapabilityList(entries = entries)

    /** Camera used when the host doesn't name one: the first back camera, else the first. */
    fun defaultCameraId(): String? =
        (cameras.firstOrNull { it.facing == CameraFacing.CAMERA_FACING_BACK } ?: cameras.firstOrNull())?.id

    /** Judges [proposal]: accept, counter-offer the closest supported format, or refuse. */
    fun evaluate(proposal: FormatProposal): Evaluation {
        val cameraId = proposal.camera_id.ifEmpty { defaultCameraId() ?: return Evaluation.Impossible }
        val entry = entries.firstOrNull {
            it.camera_id == cameraId && it.format == MediaFormat.MEDIA_FORMAT_H264
        } ?: return Evaluation.Impossible
        if (entry.supported_resolutions.isEmpty()) return Evaluation.Impossible

        val requested = proposal.resolution?.takeIf { it.width > 0 && it.height > 0 }
        val wanted = requested?.let { it.width to it.height } ?: DEFAULT_RESOLUTION
        val (width, height) = closestResolution(entry.supported_resolutions, wanted)

        val wantedFps = if (proposal.frame_rate_fps == 0) DEFAULT_FPS else proposal.frame_rate_fps
        val range = entry.frame_rate_range
        val fps = if (range != null && range.max_fps > 0) {
            wantedFps.coerceIn(maxOf(range.min_fps, 1), range.max_fps)
        } else {
            wantedFps
        }

        var bitrate = if (proposal.target_bitrate_kbps == 0) defaultBitrateKbps(width, height, fps)
        else proposal.target_bitrate_kbps
        if (entry.max_bitrate_kbps > 0) bitrate = minOf(bitrate, entry.max_bitrate_kbps)

        val achievable = FormatProposal(
            format = MediaFormat.MEDIA_FORMAT_H264,
            resolution = Resolution(width = width, height = height),
            frame_rate_fps = fps,
            camera_id = cameraId,
            target_bitrate_kbps = bitrate,
        )

        // Filling in "you choose" fields (empty camera, 0 fps/bitrate, no resolution) still
        // counts as accepting; changing anything the host asked for explicitly is a counter-offer.
        val sameFormat = proposal.format == MediaFormat.MEDIA_FORMAT_H264
        val sameSize = requested == null || (requested.width == width && requested.height == height)
        val sameFps = proposal.frame_rate_fps == 0 || proposal.frame_rate_fps == fps
        val sameBitrate = proposal.target_bitrate_kbps == 0 || proposal.target_bitrate_kbps == bitrate

        return if (sameFormat && sameSize && sameFps && sameBitrate) Evaluation.Accept(achievable)
        else Evaluation.CounterOffer(achievable)
    }

    companion object {
        /** Frame rate assumed when the host proposes 0 (= "you choose"). */
        const val DEFAULT_FPS = 30
        /** Resolution assumed when the host proposes none. */
        val DEFAULT_RESOLUTION = 1280 to 720

        /** Rough H.264 bits per pixel per frame for live video at good quality. */
        private const val BITS_PER_PIXEL = 0.1
        /** Lower bound for a chosen bitrate, so tiny resolutions still look sane. */
        private const val MIN_BITRATE_KBPS = 1_000

        /** Bitrate for live H.264 at decent quality when the host leaves the choice to us. */
        fun defaultBitrateKbps(width: Int, height: Int, fps: Int): Int =
            maxOf((width.toDouble() * height * fps * BITS_PER_PIXEL / 1000).toInt(), MIN_BITRATE_KBPS)

        /** Supported resolution closest to [wanted]: same aspect ratio first, then the
         * smallest difference in pixel count. */
        private fun closestResolution(supported: List<Resolution>, wanted: Pair<Int, Int>): Pair<Int, Int> {
            val wantedAspect = wanted.first.toDouble() / wanted.second
            val wantedArea = wanted.first.toDouble() * wanted.second
            val best = supported.minWith(
                compareBy<Resolution>(
                    { abs(it.width.toDouble() / it.height - wantedAspect) > 0.01 },
                    { abs(it.width.toDouble() * it.height - wantedArea) },
                ),
            )
            return best.width to best.height
        }
    }
}

/** Verdict on a host proposal. */
sealed interface Evaluation {
    /** Works as-is; gaps the host left to us are filled in. */
    data class Accept(val format: FormatProposal) : Evaluation

    /** Something close works; the host may commit this instead. */
    data class CounterOffer(val format: FormatProposal) : Evaluation

    /** Nothing usable (unknown camera, or no camera can do H.264). */
    data object Impossible : Evaluation
}

/**
 * Turning Camera2's raw lists into capability entries. Kept here (not in the app) so the
 * filtering is unit tested.
 */
object CameraSizes {
    /** Upper bound offered to the host: phone H.264 encoders handle 1080p30 reliably. */
    // TODO: [feature] Query real encoder limits (MediaCodecInfo) and offer 4K where supported.
    const val MAX_PIXELS = 1920 * 1080
    private const val MIN_WIDTH = 320
    private const val MIN_HEIGHT = 240

    /** Encoder-friendly output sizes (even, 320x240 .. 1080p), largest first, no duplicates. */
    fun encoderFriendly(sizes: List<Pair<Int, Int>>): List<Resolution> =
        sizes.asSequence()
            .filter { (w, h) -> w >= MIN_WIDTH && h >= MIN_HEIGHT && w * h <= MAX_PIXELS && w % 2 == 0 && h % 2 == 0 }
            .distinct()
            .sortedByDescending { (w, h) -> w * h }
            .map { (w, h) -> Resolution(width = w, height = h) }
            .toList()

    /** Overall span of the camera's AE target fps ranges (min of mins, max of maxes). */
    fun fpsSpan(ranges: List<Pair<Int, Int>>): FrameRateRange? {
        if (ranges.isEmpty()) return null
        return FrameRateRange(
            min_fps = maxOf(ranges.minOf { it.first }, 1),
            max_fps = maxOf(ranges.maxOf { it.second }, 1),
        )
    }

    /** AE target fps range for [fps]: a fixed `[fps, fps]` if offered (steady timing), else the
     * range ending at [fps] with the highest minimum. */
    fun pickFpsRange(ranges: List<Pair<Int, Int>>, fps: Int): Pair<Int, Int>? =
        ranges.firstOrNull { it.first == fps && it.second == fps }
            ?: ranges.filter { it.second == fps }.maxByOrNull { it.first }
}

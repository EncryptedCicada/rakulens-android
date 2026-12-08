package io.encryptedcicada.rakulens

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaCodec
import android.os.Build
import android.util.Log
import io.encryptedcicada.rakulens.core.CameraSizes
import io.encryptedcicada.rakulens.core.PhoneCapabilities
import proto.v1.CameraFacing
import proto.v1.CameraInfo
import proto.v1.CapabilityEntry
import proto.v1.ControlRanges
import proto.v1.FocusMode
import proto.v1.MediaFormat

/**
 * Lists the phone's cameras with Camera2 and turns them into [PhoneCapabilities].
 *
 * NOTE: Reading camera characteristics doesn't need the CAMERA permission; opening a camera
 * ([CameraBackend]) does.
 */
object CameraCatalog {
    private const val TAG = "rakulens"

    /** Every camera with encoder-friendly sizes, fps span and control ranges. Cameras whose
     * characteristics can't be read, or that offer no usable size, are skipped and logged. */
    fun enumerate(context: Context): PhoneCapabilities {
        val manager = context.getSystemService(CameraManager::class.java)
        val cameras = mutableListOf<CameraInfo>()
        val entries = mutableListOf<CapabilityEntry>()

        for (id in manager.cameraIdList) {
            val characteristics = try {
                manager.getCameraCharacteristics(id)
            } catch (e: Exception) {
                Log.w(TAG, "Skipping camera $id: $e")
                continue
            }
            val (info, entry) = describe(id, characteristics)
            Log.i(TAG, "Camera $id: ${info.label} (${entry.supported_resolutions.size} sizes, " +
                "${entry.frame_rate_range?.min_fps}-${entry.frame_rate_range?.max_fps} fps)")
            if (entry.supported_resolutions.isEmpty()) continue
            cameras += info
            entries += entry
        }
        return PhoneCapabilities(cameras, entries)
    }

    private fun describe(id: String, c: CameraCharacteristics): Pair<CameraInfo, CapabilityEntry> {
        val facing = when (c[CameraCharacteristics.LENS_FACING]) {
            CameraCharacteristics.LENS_FACING_FRONT -> CameraFacing.CAMERA_FACING_FRONT
            CameraCharacteristics.LENS_FACING_BACK -> CameraFacing.CAMERA_FACING_BACK
            CameraCharacteristics.LENS_FACING_EXTERNAL -> CameraFacing.CAMERA_FACING_EXTERNAL
            else -> CameraFacing.CAMERA_FACING_UNSPECIFIED
        }
        val label = when (facing) {
            CameraFacing.CAMERA_FACING_FRONT -> "Front camera ($id)"
            CameraFacing.CAMERA_FACING_BACK -> "Back camera ($id)"
            CameraFacing.CAMERA_FACING_EXTERNAL -> "External camera ($id)"
            else -> "Camera $id"
        }

        // Sizes the camera can deliver into a MediaCodec input surface.
        val map = c[CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP]
        val rawSizes = map?.getOutputSizes(MediaCodec::class.java).orEmpty().map { it.width to it.height }
        val sizes = CameraSizes.encoderFriendly(rawSizes)
        val fpsRanges = c[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]
            .orEmpty().map { it.lower to it.upper }
        val fpsSpan = CameraSizes.fpsSpan(fpsRanges)
        val estimatedBytesPerSec = sizes.firstOrNull()?.let { largest ->
            PhoneCapabilities.defaultBitrateKbps(largest.width, largest.height, fpsSpan?.max_fps ?: 30) * 1000 / 8
        } ?: 0

        val info = CameraInfo(
            id = id,
            facing = facing,
            sensor_orientation_degrees = c[CameraCharacteristics.SENSOR_ORIENTATION] ?: 0,
            label = label,
            control_ranges = controlRanges(c),
        )
        val entry = CapabilityEntry(
            format = MediaFormat.MEDIA_FORMAT_H264,
            supported_resolutions = sizes,
            frame_rate_range = fpsSpan,
            estimated_bytes_per_sec = estimatedBytesPerSec,
            camera_id = id,
        )
        return info to entry
    }

    private fun controlRanges(c: CameraCharacteristics): ControlRanges {
        val zoom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) c[CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE] else null
        val exposure = c[CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE]
        val step = c[CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP]
        val minFocus = c[CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE] ?: 0f
        val afModes = c[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES]?.toSet().orEmpty()

        val focusModes = buildList {
            if (CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_VIDEO in afModes) add(FocusMode.FOCUS_MODE_CONTINUOUS)
            if (CameraCharacteristics.CONTROL_AF_MODE_AUTO in afModes) add(FocusMode.FOCUS_MODE_AUTO)
            // Manual focus needs both AF off and a lens that can actually move.
            if (CameraCharacteristics.CONTROL_AF_MODE_OFF in afModes && minFocus > 0f) add(FocusMode.FOCUS_MODE_MANUAL)
        }

        return ControlRanges(
            zoom_ratio_min = zoom?.lower ?: 1f,
            zoom_ratio_max = zoom?.upper ?: 1f,
            exposure_compensation_min = exposure?.lower ?: 0,
            exposure_compensation_max = exposure?.upper ?: 0,
            exposure_step_numerator = step?.numerator ?: 0,
            exposure_step_denominator = step?.denominator ?: 1,
            torch_available = c[CameraCharacteristics.FLASH_INFO_AVAILABLE] == true,
            focus_modes = focusModes,
            min_focus_distance_diopters = minFocus,
        )
    }
}

package io.encryptedcicada.rakulens

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.view.Surface
import io.encryptedcicada.rakulens.core.BackendException
import io.encryptedcicada.rakulens.core.CameraSizes
import io.encryptedcicada.rakulens.core.MediaBackend
import io.encryptedcicada.rakulens.core.Orientation
import io.encryptedcicada.rakulens.core.Prepared
import io.encryptedcicada.rakulens.core.SharedWriter
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import proto.v1.ErrorCode
import proto.v1.FormatProposal

/**
 * Camera -> H.264 encoder -> host.
 *
 * ```
 * CameraDevice --repeating TEMPLATE_RECORD request--> encoder input Surface
 *                                                       |  frames stay in GPU memory
 *                                          MediaCodec (video/avc, surface input)
 *                                                       |  drain thread
 *                                          SharedWriter.sendFrame --> media fragments
 * ```
 *
 * Camera callbacks run on their own HandlerThread; encoded output is drained on a dedicated
 * thread so the session thread never waits on the encoder.
 */
class CameraBackend(
    context: Context,
    /** Device rotation (clockwise degrees) when a stream is committed, see [DeviceOrientation]. */
    private val deviceRotation: () -> Int,
) : MediaBackend {
    private val cameraManager = context.getSystemService(CameraManager::class.java)
    private val cameraThread = HandlerThread("rakulens-camera").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private var pipeline: Pipeline? = null

    @Synchronized
    override fun prepare(format: FormatProposal): Prepared {
        stopLocked()
        pipeline = Pipeline.open(cameraManager, cameraHandler, format)
        return Prepared(rotationDegrees = displayRotation(format.camera_id))
    }

    /** Rotation for an upright picture, fixed for the stream (the host rotates). */
    // TODO: [feature] Tell the host when the phone is turned mid-stream (needs a protocol
    // message and a node that can change size).
    private fun displayRotation(cameraId: String): Int {
        val characteristics = cameraManager.getCameraCharacteristics(cameraId)
        val sensor = characteristics[CameraCharacteristics.SENSOR_ORIENTATION] ?: 0
        val front = characteristics[CameraCharacteristics.LENS_FACING] == CameraCharacteristics.LENS_FACING_FRONT
        val device = deviceRotation()
        return Orientation.rotationDegrees(sensor, front, device).also {
            Log.i(TAG, "Camera $cameraId: sensor $sensor°, device turned $device° -> rotate $it°.")
        }
    }

    @Synchronized
    override fun start(sink: SharedWriter) {
        val prepared = pipeline ?: throw BackendException(ErrorCode.ERROR_CODE_PROTOCOL_VIOLATION, "not prepared")
        prepared.start(sink)
    }

    @Synchronized
    override fun stop() = stopLocked()

    override fun requestKeyframe() {
        pipeline?.requestKeyframe()
    }

    /** Stops streaming and ends the camera thread; the backend can't be used afterwards. */
    fun release() {
        stop()
        cameraThread.quitSafely()
    }

    private fun stopLocked() {
        pipeline?.let {
            it.close()
            Log.i(TAG, "Capture stopped; camera and encoder released.")
        }
        pipeline = null
    }

    /** Everything needed while streaming one format. [close] tears it down in a safe order. */
    private class Pipeline(
        private val codec: MediaCodec,
        private val surface: Surface,
        private val device: CameraDevice,
        private val session: CameraCaptureSession,
        private val request: CaptureRequest,
        private val handler: Handler,
    ) {
        @Volatile private var draining = false
        private var drainThread: Thread? = null

        fun start(sink: SharedWriter) {
            sink.beginStream()
            try {
                session.setRepeatingRequest(request, null, handler)
            } catch (e: CameraAccessException) {
                throw BackendException(ErrorCode.ERROR_CODE_INTERNAL, "setRepeatingRequest: ${e.message}")
            }
            draining = true
            drainThread = Thread({ drain(sink) }, "rakulens-encoder").apply { start() }
            Log.i(TAG, "Capture started.")
        }

        /** Moves encoded buffers from the encoder to the host until stopped. */
        private fun drain(sink: SharedWriter) {
            val info = MediaCodec.BufferInfo()
            var scratch = ByteArray(256 * 1024)
            var lastKeyframeRequestNs = 0L
            while (draining) {
                val index = try {
                    codec.dequeueOutputBuffer(info, DRAIN_TIMEOUT_US)
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "Encoder stopped: $e")
                    return
                }
                if (index < 0) continue // try again later / format or buffers changed

                val buffer = codec.getOutputBuffer(index)
                if (buffer != null && info.size > 0) {
                    if (scratch.size < info.size) scratch = ByteArray(info.size)
                    buffer.position(info.offset)
                    buffer.get(scratch, 0, info.size)
                    val queued = sink.sendFrame(
                        data = scratch,
                        offset = 0,
                        length = info.size,
                        ptsNs = info.presentationTimeUs * 1000,
                        keyframe = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0,
                        codecConfig = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0,
                    )
                    // Dropped (host not keeping up): the stream resumes at the next keyframe,
                    // so ask for one early instead of waiting up to a GOP. Throttled, since
                    // every frame drops while the host is stalled.
                    val now = System.nanoTime()
                    if (!queued && now - lastKeyframeRequestNs > KEYFRAME_REQUEST_INTERVAL_NS) {
                        lastKeyframeRequestNs = now
                        requestKeyframe()
                    }
                }
                codec.releaseOutputBuffer(index, false)
            }
        }

        fun requestKeyframe() {
            try {
                codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
            } catch (e: IllegalStateException) {
                Log.w(TAG, "Keyframe request failed: $e")
            }
        }

        fun close() {
            draining = false
            drainThread?.join(1000)
            runCatching { session.stopRepeating() }
            runCatching { session.close() }
            runCatching { device.close() }
            // Camera is closed, so nothing writes into the input surface any more.
            runCatching { codec.stop() }
            runCatching { codec.release() }
            surface.release()
        }

        companion object {
            /** How long one dequeue waits before checking whether to stop. */
            private const val DRAIN_TIMEOUT_US = 10_000L
            /** At most one keyframe request per second after dropped frames. */
            private const val KEYFRAME_REQUEST_INTERVAL_NS = 1_000_000_000L
            /** Waits for camera callbacks. Below the host's 5 s negotiation timeout. */
            private const val OPEN_TIMEOUT_S = 4L

            /** Configures the encoder and opens the camera feeding it; nothing streams until
             * [start]. Blocks the calling (session) thread until ready or failed. */
            fun open(manager: CameraManager, handler: Handler, format: FormatProposal): Pipeline {
                val width = format.resolution?.width ?: 1280
                val height = format.resolution?.height ?: 720
                val fps = maxOf(format.frame_rate_fps, 1)

                val codec = configureEncoder(width, height, fps, format.target_bitrate_kbps)
                val surface = codec.createInputSurface()
                codec.start()

                val device = try {
                    openCamera(manager, handler, format.camera_id)
                } catch (e: Exception) {
                    codec.release()
                    surface.release()
                    throw e
                }
                try {
                    val session = createSession(device, surface, handler)
                    val request = buildRequest(manager, device, surface, format.camera_id, fps)
                    Log.i(TAG, "Prepared camera ${format.camera_id} -> H.264 ${width}x$height@$fps.")
                    return Pipeline(codec, surface, device, session, request, handler)
                } catch (e: Exception) {
                    device.close()
                    codec.release()
                    surface.release()
                    throw e
                }
            }

            private fun configureEncoder(width: Int, height: Int, fps: Int, bitrateKbps: Int): MediaCodec {
                val mime = MediaFormat.MIMETYPE_VIDEO_AVC
                val codec = try {
                    MediaCodec.createEncoderByType(mime)
                } catch (e: IOException) {
                    throw BackendException(ErrorCode.ERROR_CODE_ENCODER_FAILURE, "no H.264 encoder: ${e.message}")
                }
                val format = MediaFormat.createVideoFormat(mime, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, maxOf(bitrateKbps, 1) * 1000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    // A keyframe every second, so a host that joins or loses data recovers quickly.
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    // Realtime priority.
                    setInteger(MediaFormat.KEY_PRIORITY, 0)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        // No B-frames (each adds a frame of latency) and SPS/PPS repeated on every
                        // keyframe so a host can join (or rejoin) at any IDR.
                        setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
                        setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                    }
                    // Steady bitrate suits a live link, when the encoder supports it.
                    val cbr = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                    val caps = codec.codecInfo.getCapabilitiesForType(mime).encoderCapabilities
                    if (caps?.isBitrateModeSupported(cbr) == true) setInteger(MediaFormat.KEY_BITRATE_MODE, cbr)
                }
                try {
                    codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                } catch (e: Exception) {
                    codec.release()
                    throw BackendException(ErrorCode.ERROR_CODE_ENCODER_FAILURE, "configure: ${e.message}")
                }
                return codec
            }

            @SuppressLint("MissingPermission") // checked by the service; failures map to PERMISSION_DENIED
            private fun openCamera(manager: CameraManager, handler: Handler, cameraId: String): CameraDevice {
                val opened = CountDownLatch(1)
                var device: CameraDevice? = null
                var failure: BackendException? = null
                val callback = object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        device = camera
                        opened.countDown()
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        Log.w(TAG, "Camera $cameraId disconnected (taken by a higher priority client?).")
                        camera.close()
                        failure = failure ?: BackendException(ErrorCode.ERROR_CODE_CAMERA_IN_USE, "camera disconnected")
                        opened.countDown()
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        Log.e(TAG, "Camera $cameraId error $error.")
                        camera.close()
                        val code = when (error) {
                            ERROR_CAMERA_IN_USE, ERROR_MAX_CAMERAS_IN_USE -> ErrorCode.ERROR_CODE_CAMERA_IN_USE
                            ERROR_CAMERA_DISABLED -> ErrorCode.ERROR_CODE_PERMISSION_DENIED
                            else -> ErrorCode.ERROR_CODE_INTERNAL
                        }
                        failure = failure ?: BackendException(code, "camera error $error")
                        opened.countDown()
                    }
                }
                try {
                    manager.openCamera(cameraId, callback, handler)
                } catch (e: SecurityException) {
                    throw BackendException(ErrorCode.ERROR_CODE_PERMISSION_DENIED, "CAMERA permission not granted")
                } catch (e: CameraAccessException) {
                    val code = when (e.reason) {
                        CameraAccessException.CAMERA_IN_USE, CameraAccessException.MAX_CAMERAS_IN_USE ->
                            ErrorCode.ERROR_CODE_CAMERA_IN_USE
                        CameraAccessException.CAMERA_DISABLED -> ErrorCode.ERROR_CODE_PERMISSION_DENIED
                        else -> ErrorCode.ERROR_CODE_INTERNAL
                    }
                    throw BackendException(code, "openCamera: ${e.message}")
                } catch (e: IllegalArgumentException) {
                    throw BackendException(ErrorCode.ERROR_CODE_UNKNOWN_CAMERA, "unknown camera $cameraId")
                }
                if (!opened.await(OPEN_TIMEOUT_S, TimeUnit.SECONDS)) {
                    throw BackendException(ErrorCode.ERROR_CODE_INTERNAL, "camera didn't open in time")
                }
                failure?.let { throw it }
                return device ?: throw BackendException(ErrorCode.ERROR_CODE_INTERNAL, "camera open failed")
            }

            private fun createSession(device: CameraDevice, surface: Surface, handler: Handler): CameraCaptureSession {
                val configured = CountDownLatch(1)
                var session: CameraCaptureSession? = null
                val callback = object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        configured.countDown()
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        configured.countDown()
                    }
                }
                val executor = Executor { handler.post(it) }
                val config = SessionConfiguration(
                    SessionConfiguration.SESSION_REGULAR,
                    listOf(OutputConfiguration(surface)),
                    executor,
                    callback,
                )
                try {
                    device.createCaptureSession(config)
                } catch (e: CameraAccessException) {
                    throw BackendException(ErrorCode.ERROR_CODE_INTERNAL, "createCaptureSession: ${e.message}")
                }
                if (!configured.await(OPEN_TIMEOUT_S, TimeUnit.SECONDS)) {
                    throw BackendException(ErrorCode.ERROR_CODE_INTERNAL, "capture session not configured in time")
                }
                return session ?: throw BackendException(
                    ErrorCode.ERROR_CODE_UNSUPPORTED_FORMAT,
                    "camera can't feed the encoder at this size",
                )
            }

            private fun buildRequest(
                manager: CameraManager,
                device: CameraDevice,
                surface: Surface,
                cameraId: String,
                fps: Int,
            ): CaptureRequest {
                val characteristics = manager.getCameraCharacteristics(cameraId)
                return device.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                    addTarget(surface)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    val afModes = characteristics[CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES]?.toSet().orEmpty()
                    if (CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO in afModes) {
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                    }
                    val ranges = characteristics[CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES]
                        .orEmpty().map { it.lower to it.upper }
                    CameraSizes.pickFpsRange(ranges, fps)?.let { (low, high) ->
                        set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, Range(low, high))
                    }
                }.build()
            }
        }
    }

    private companion object {
        const val TAG = "rakulens"
    }
}

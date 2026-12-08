package io.encryptedcicada.rakulens.protocol

import proto.v1.MediaFormat

/**
 * Splits encoded frames into media envelopes (see rakulens-proto/README.md).
 *
 * Keeps the per-session `seq` counter and marks the first fragment after [beginStream] with
 * DISCONTINUITY so the host resets reassembly instead of treating the jump as damage.
 *
 * Not thread-safe: the caller serialises access (the shared writer holds a lock).
 */
class MediaFragmenter(private val maxFragmentData: Int = DEFAULT_MAX_FRAGMENT_DATA) {
    private var seq = 0
    private var newStream = true

    init {
        require(maxFragmentData > 0) { "fragment size must be positive" }
    }

    /** The next fragment starts a new stream (sets DISCONTINUITY on it). */
    fun beginStream() {
        newStream = true
    }

    /**
     * Envelopes for one frame (`data[offset until offset + length]`), in order. Each is written
     * separately so control replies can slip in between fragments.
     */
    fun fragment(
        data: ByteArray,
        ptsNs: Long,
        keyframe: Boolean,
        codecConfig: Boolean,
        offset: Int = 0,
        length: Int = data.size,
    ): List<ByteArray> {
        val chunkCount = if (length == 0) 1 else (length + maxFragmentData - 1) / maxFragmentData
        return List(chunkCount) { index ->
            val chunkOffset = offset + index * maxFragmentData
            val chunkLength = minOf(maxFragmentData, offset + length - chunkOffset).coerceAtLeast(0)

            var flags = 0
            if (keyframe) flags = flags or MediaFlags.KEYFRAME
            if (codecConfig) flags = flags or MediaFlags.CODEC_CONFIG
            if (index == chunkCount - 1) flags = flags or MediaFlags.END_OF_FRAME
            if (newStream) {
                flags = flags or MediaFlags.DISCONTINUITY
                newStream = false
            }

            val header = MediaHeader(
                seq = seq,
                flags = flags,
                ptsNs = ptsNs,
                format = MediaFormat.MEDIA_FORMAT_H264,
                fragmentIndex = index,
            )
            seq = (seq + 1) and 0xFFFF
            Framing.encodeMedia(header, data, chunkOffset, chunkLength)
        }
    }

    companion object {
        /** Largest media payload we send (header + data): well under the host's 1 MiB limit,
         * a 720p keyframe usually fits in one, and a control reply never waits behind more than
         * one fragment. */
        const val MAX_MEDIA_PAYLOAD = 256 * 1024
        const val DEFAULT_MAX_FRAGMENT_DATA = MAX_MEDIA_PAYLOAD - Framing.MEDIA_HEADER_LEN
    }
}

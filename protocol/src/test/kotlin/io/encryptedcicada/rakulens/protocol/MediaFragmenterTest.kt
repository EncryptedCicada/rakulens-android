package io.encryptedcicada.rakulens.protocol

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MediaFragmenterTest {
    /** Parses envelopes produced by the fragmenter back into (header, data length). */
    private fun parse(envelopes: List<ByteArray>): List<Pair<MediaHeader, Int>> =
        envelopes.map { bytes ->
            val decoder = EnvelopeDecoder()
            decoder.push(bytes)
            val (header, data) = MediaHeader.parse(decoder.next()!!.payload)
            header to data.size
        }

    @Test
    fun `large frame is fragmented with flags on the right fragments`() {
        val fragmenter = MediaFragmenter(maxFragmentData = 100)
        val parts = parse(fragmenter.fragment(ByteArray(250), ptsNs = 99, keyframe = true, codecConfig = false))

        assertEquals(3, parts.size)
        parts.forEachIndexed { i, (header, length) ->
            assertEquals(i, header.fragmentIndex)
            assertEquals(i, header.seq)
            assertEquals(99, header.ptsNs)
            assertTrue(header.has(MediaFlags.KEYFRAME))
            assertEquals(i == 2, header.has(MediaFlags.END_OF_FRAME))
            assertEquals(i == 0, header.has(MediaFlags.DISCONTINUITY))
            assertTrue(length <= 100)
        }
        assertEquals(250, parts.sumOf { it.second })
    }

    @Test
    fun `seq continues across frames and discontinuity marks new streams`() {
        val fragmenter = MediaFragmenter()
        val frame = { fragmenter.fragment(byteArrayOf(1), ptsNs = 0, keyframe = false, codecConfig = false) }
        val envelopes = frame() + frame() + run { fragmenter.beginStream(); frame() }

        val parts = parse(envelopes)
        assertEquals(listOf(0, 1, 2), parts.map { it.first.seq })
        assertEquals(listOf(true, false, true), parts.map { it.first.has(MediaFlags.DISCONTINUITY) })
    }

    @Test
    fun `seq wraps at 16 bits`() {
        val fragmenter = MediaFragmenter(maxFragmentData = 1)
        val parts = parse(fragmenter.fragment(ByteArray(65_538), ptsNs = 0, keyframe = false, codecConfig = false))
        assertEquals(65_535, parts[65_535].first.seq)
        assertEquals(0, parts[65_536].first.seq)
    }

    @Test
    fun `codec config flag is carried`() {
        val parts = parse(MediaFragmenter().fragment(byteArrayOf(1, 2), ptsNs = 0, keyframe = false, codecConfig = true))
        assertTrue(parts.single().first.has(MediaFlags.CODEC_CONFIG))
    }
}

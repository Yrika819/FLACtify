package com.flactify.audio

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.extractor.VorbisUtil
import androidx.media3.extractor.metadata.id3.InternalFrame
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import io.mockk.every
import io.mockk.mockk
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.pow

class ReplayGainAudioSinkTest {
    private var preferences = ReplayGainPreferences(enabled = true)
    private val written = mutableListOf<ByteArray>()
    private val seenBuffers = mutableListOf<ByteBuffer>()
    private var refusals = 0
    private val downstream = mockk<AudioSink>(relaxed = true) {
        every { handleBuffer(any(), any(), any()) } answers {
            val buffer = firstArg<ByteBuffer>()
            seenBuffers += buffer
            if (refusals > 0) {
                refusals--
                false
            } else {
                written += ByteArray(buffer.remaining()).also(buffer::get)
                true
            }
        }
    }
    private val sink = ReplayGainAudioSink(downstream) { preferences }

    // ── Tags travel with the stream ──────────────────────────────────────────

    @Test
    fun `gain changes exactly at the item boundary without a flush`() {
        configure(tags("REPLAYGAIN_TRACK_GAIN=-6.0206 dB", "REPLAYGAIN_TRACK_PEAK=1.0"))
        sink.write(pcm16(10_000, -10_000))
        configure(tags("REPLAYGAIN_TRACK_GAIN=+6.0206 dB", "REPLAYGAIN_TRACK_PEAK=0.25"))
        sink.write(pcm16(4_000, -4_000))
        configure(null)
        sink.write(pcm16(1_234, -1_234))

        assertArrayEquals(shortArrayOf(5_000, -5_000), written[0].shorts())
        assertArrayEquals(shortArrayOf(8_000, -8_000), written[1].shorts())
        assertArrayEquals(shortArrayOf(1_234, -1_234), written[2].shorts())
    }

    @Test
    fun `Vorbis, ID3 and MP4 tags are all understood`() {
        val formats = listOf(
            tags("replaygain_track_gain=-6.0206 dB"),
            Metadata(TextInformationFrame("TXXX", "replaygain_track_gain", listOf("-6.0206 dB"))),
            Metadata(InternalFrame("com.apple.iTunes", "replaygain_track_gain", "-6.0206 dB"))
        )
        for (metadata in formats) {
            written.clear()
            configure(metadata)
            sink.write(pcm16(10_000, 0))
            assertArrayEquals(shortArrayOf(5_000, 0), written.single().shorts())
        }
    }

    // ── Bit-exact bypass ─────────────────────────────────────────────────────

    @Test
    fun `disabled, untagged, R128 and encoded audio pass the original buffer through`() {
        val gain = tags("REPLAYGAIN_TRACK_GAIN=-6 dB")
        val cases = listOf<() -> Unit>(
            { preferences = ReplayGainPreferences(); configure(gain) },
            { configure(null) },
            { configure(tags("R128_TRACK_GAIN=-1536")) },
            { configure(gain, encoding = C.ENCODING_PCM_8BIT) },
            { sink.configure(AudioSink.AudioSinkConfig.Builder(
                Format.Builder().setSampleMimeType(MimeTypes.AUDIO_E_AC3).setMetadata(gain).build()
            ).build()) }
        )
        for (prepare in cases) {
            preferences = ReplayGainPreferences(enabled = true)
            seenBuffers.clear()
            prepare()
            val buffer = pcm16(10_000, -10_000)
            sink.handleBuffer(buffer, 0L, 1)
            assertSame(buffer, seenBuffers.single())
        }
    }

    // ── Clipping ─────────────────────────────────────────────────────────────

    @Test
    fun `boost is limited by the peak tag`() {
        configure(tags("REPLAYGAIN_TRACK_GAIN=+12 dB", "REPLAYGAIN_TRACK_PEAK=0.5"))
        sink.write(pcm16(16_383, -16_383))
        assertArrayEquals(shortArrayOf(32_766, -32_766), written.single().shorts())
    }

    @Test
    fun `boost without a peak tag is not applied while clipping prevention is on`() {
        configure(tags("REPLAYGAIN_TRACK_GAIN=+12 dB"))
        sink.write(pcm16(20_000, -20_000))
        assertArrayEquals(shortArrayOf(20_000, -20_000), written.single().shorts())
    }

    @Test
    fun `without prevention samples saturate instead of wrapping`() {
        preferences = ReplayGainPreferences(enabled = true, preventClipping = false)
        val metadata = tags("REPLAYGAIN_TRACK_GAIN=+12 dB")
        configure(metadata)
        sink.write(pcm16(20_000, -20_000))
        assertArrayEquals(shortArrayOf(Short.MAX_VALUE, Short.MIN_VALUE), written.single().shorts())

        configure(metadata, encoding = C.ENCODING_PCM_FLOAT)
        sink.write(floats(0.9f, -0.9f))
        assertArrayEquals(floatArrayOf(1f, -1f), written.last().floats(), 0f)
    }

    @Test
    fun `a corrupt gain tag cannot blast the listener`() {
        preferences = ReplayGainPreferences(enabled = true, preventClipping = false)
        val result = ReplayGainCalculator.calculate(ReplayGainTags(trackGainDb = 119.0), preferences)
        assertTrue(result.linearGain!! <= 10.0.pow(1.0))
    }

    // ── Encodings ────────────────────────────────────────────────────────────

    @Test
    fun `24 bit, 32 bit and float samples are scaled in their own encoding`() {
        val metadata = tags("REPLAYGAIN_TRACK_GAIN=-6.020599913 dB")

        configure(metadata, encoding = C.ENCODING_PCM_24BIT)
        sink.write(direct(6) { put(byteArrayOf(0, 0, 0x40)); put(byteArrayOf(0, 0, 0xC0.toByte())) })
        assertArrayEquals(byteArrayOf(0, 0, 0x20, 0, 0, 0xE0.toByte()), written.last())

        configure(metadata, encoding = C.ENCODING_PCM_32BIT)
        sink.write(direct(8) { putInt(1 shl 30); putInt(-(1 shl 30)) })
        val ints = ByteBuffer.wrap(written.last()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals((1 shl 29).toDouble(), ints.int.toDouble(), 2.0)
        assertEquals(-(1 shl 29).toDouble(), ints.int.toDouble(), 2.0)

        configure(metadata, encoding = C.ENCODING_PCM_FLOAT)
        sink.write(floats(0.5f, -0.5f))
        assertArrayEquals(floatArrayOf(0.25f, -0.25f), written.last().floats(), 1e-6f)
    }

    // ── AudioSink contract ───────────────────────────────────────────────────

    @Test
    fun `a refused buffer is retried with the same scaled data`() {
        configure(tags("REPLAYGAIN_TRACK_GAIN=-6.0206 dB"))
        refusals = 2
        val buffer = pcm16(10_000, -10_000)
        assertEquals(false, sink.handleBuffer(buffer, 7L, 1))
        assertEquals(4, buffer.remaining())
        preferences = ReplayGainPreferences()
        assertEquals(false, sink.handleBuffer(buffer, 7L, 1))
        assertEquals(true, sink.handleBuffer(buffer, 7L, 1))

        assertEquals(0, buffer.remaining())
        assertNotSame(buffer, seenBuffers[0])
        assertTrue(seenBuffers.all { it === seenBuffers[0] })
        assertArrayEquals(shortArrayOf(5_000, -5_000), written.single().shorts())
    }

    @Test
    fun `flush drops the refused buffer`() {
        configure(tags("REPLAYGAIN_TRACK_GAIN=-6.0206 dB"))
        refusals = 1
        sink.handleBuffer(pcm16(10_000, -10_000), 0L, 1)
        sink.flush()
        sink.write(pcm16(2_000, -2_000))
        assertArrayEquals(shortArrayOf(1_000, -1_000), written.single().shorts())
    }

    @Test
    fun `changing the setting mid-track ramps instead of clicking`() {
        preferences = ReplayGainPreferences()
        configure(tags("REPLAYGAIN_TRACK_GAIN=-6.0206 dB"))
        sink.write(constant(480))
        preferences = ReplayGainPreferences(enabled = true)
        sink.write(constant(480))
        sink.write(constant(960))

        val left = written.flatMap { it.shorts().filterIndexed { i, _ -> i % 2 == 0 } }
        val steps = left.zipWithNext { a, b -> a - b }
        assertTrue("monotonic", steps.all { it >= 0 })
        assertTrue("largest step ${steps.max()}", steps.max() < 20)
        assertEquals(10_000, left.first().toInt())
        assertEquals(5_000, left.last().toInt())
    }

    // ── Helpers ──────────────────────────────────────────────────────────────

    /** Goes through Media3's own comment parser, as the FLAC and Ogg extractors do. */
    private fun tags(vararg comments: String): Metadata =
        checkNotNull(VorbisUtil.parseVorbisComments(comments.toList()))

    private fun configure(metadata: Metadata?, encoding: Int = C.ENCODING_PCM_16BIT) {
        sink.configure(
            AudioSink.AudioSinkConfig.Builder(
                Format.Builder()
                    .setSampleMimeType(MimeTypes.AUDIO_RAW)
                    .setPcmEncoding(encoding)
                    .setSampleRate(48_000)
                    .setChannelCount(2)
                    .setMetadata(metadata)
                    .build()
            ).build()
        )
    }

    private fun ReplayGainAudioSink.write(buffer: ByteBuffer) =
        assertTrue(handleBuffer(buffer, 0L, 1))

    private fun direct(bytes: Int, fill: ByteBuffer.() -> Unit): ByteBuffer =
        ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder()).apply { fill(); flip() }

    private fun pcm16(vararg samples: Int) =
        direct(samples.size * 2) { samples.forEach { putShort(it.toShort()) } }

    private fun constant(frames: Int) = pcm16(*IntArray(frames * 2) { 10_000 })

    private fun floats(vararg samples: Float) =
        direct(samples.size * 4) { samples.forEach(::putFloat) }

    private fun ByteArray.shorts() = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
        .asShortBuffer().let { ShortArray(it.remaining()).also(it::get) }

    private fun ByteArray.floats() = ByteBuffer.wrap(this).order(ByteOrder.LITTLE_ENDIAN)
        .asFloatBuffer().let { FloatArray(it.remaining()).also(it::get) }
}

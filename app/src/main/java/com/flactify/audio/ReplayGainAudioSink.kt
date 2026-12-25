package com.flactify.audio

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Metadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.extractor.metadata.id3.InternalFrame
import androidx.media3.extractor.metadata.id3.TextInformationFrame
import androidx.media3.extractor.metadata.vorbis.VorbisComment
import com.flactify.viewmodel.ReplayGainTagReader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Applies ReplayGain to decoded PCM before Media3's sink and the spatial stage.
 *
 * The gain comes from the tags in the stream's own [Format]. Media3 calls [configure] between the
 * last buffer of one item and the first buffer of the next, so gapless transitions switch on the
 * exact sample without any controller, timeline, or library lookup. Encoded (passthrough and
 * offload) output and unity gain are forwarded untouched.
 *
 * All methods except the [preferences] read run on Media3's playback thread.
 */
@OptIn(UnstableApi::class)
internal class ReplayGainAudioSink(
    downstream: AudioSink,
    private val preferences: () -> ReplayGainPreferences
) : ForwardingAudioSink(downstream) {

    private var tags = ReplayGainTags.UNKNOWN
    private var encoding = C.ENCODING_INVALID
    private var channelCount = 0
    private var rampFrames = 1

    private var appliedPreferences: ReplayGainPreferences? = null
    private var gain = 1.0
    private var targetGain = 1.0
    private var gainStep = 0.0
    /** True until the first buffer of an item or after a seek: the gain then jumps, not ramps. */
    private var atDiscontinuity = true

    private var scaled: ByteBuffer = ByteBuffer.allocateDirect(0)
    /** The caller's buffer whose scaled copy the downstream sink has not fully accepted yet. */
    private var pendingSource: ByteBuffer? = null

    override fun configure(audioSinkConfig: AudioSink.AudioSinkConfig) {
        val format = audioSinkConfig.format
        super.configure(audioSinkConfig)
        encoding = if (
            format.sampleMimeType == MimeTypes.AUDIO_RAW && format.pcmEncoding in SUPPORTED_ENCODINGS
        ) format.pcmEncoding else C.ENCODING_INVALID
        channelCount = max(1, format.channelCount)
        rampFrames = max(1, format.sampleRate / RAMP_DIVISOR)
        tags = readTags(format.metadata)
        appliedPreferences = null
        atDiscontinuity = true
    }

    override fun handleBuffer(
        buffer: ByteBuffer,
        presentationTimeUs: Long,
        encodedAccessUnitCount: Int
    ): Boolean {
        if (buffer !== pendingSource) {
            pendingSource = null
            if (encoding == C.ENCODING_INVALID) {
                return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
            }
            updateTargetGain()
            if (gain == 1.0 && targetGain == 1.0) {
                return super.handleBuffer(buffer, presentationTimeUs, encodedAccessUnitCount)
            }
            scale(buffer)
            pendingSource = buffer
        }
        // The sink requires the identical buffer instance on every retry.
        if (!super.handleBuffer(scaled, presentationTimeUs, encodedAccessUnitCount)) return false
        buffer.position(buffer.limit())
        pendingSource = null
        return true
    }

    override fun flush() {
        discardPending()
        super.flush()
    }

    override fun reset() {
        discardPending()
        super.reset()
    }

    private fun discardPending() {
        pendingSource = null
        gain = targetGain
        atDiscontinuity = true
    }

    private fun updateTargetGain() {
        val current = preferences()
        if (current != appliedPreferences) {
            appliedPreferences = current
            targetGain = ReplayGainCalculator.calculate(tags, current).linearGain ?: 1.0
            gainStep = (targetGain - gain) / rampFrames
        }
        if (atDiscontinuity) {
            gain = targetGain
            atDiscontinuity = false
        }
    }

    /** Both ends of a ramp respect the peak limit, so every gain between them does too. */
    private fun advanceGain() {
        if (gain == targetGain) return
        val next = gain + gainStep
        gain = if ((gainStep > 0.0) == (next < targetGain) && gainStep != 0.0) next else targetGain
    }

    private fun scale(source: ByteBuffer) {
        val size = source.remaining()
        if (scaled.capacity() < size) scaled = ByteBuffer.allocateDirect(size)
        scaled.clear()
        scaled.order(ByteOrder.LITTLE_ENDIAN)
        val input = source.duplicate().order(ByteOrder.LITTLE_ENDIAN)
        var channel = 0
        while (input.hasRemaining()) {
            scaleSample(input)
            if (++channel == channelCount) {
                channel = 0
                advanceGain()
            }
        }
        scaled.flip()
    }

    private fun scaleSample(input: ByteBuffer) {
        when (encoding) {
            C.ENCODING_PCM_16BIT -> scaled.putShort(
                (input.short * gain).roundToInt()
                    .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            )
            C.ENCODING_PCM_24BIT -> {
                val low = input.get().toInt() and 0xFF
                val middle = input.get().toInt() and 0xFF
                val sample = (input.get().toInt() shl 16) or (middle shl 8) or low
                val value = (sample * gain).roundToInt().coerceIn(-PCM_24_LIMIT, PCM_24_LIMIT - 1)
                scaled.put(value.toByte())
                scaled.put((value shr 8).toByte())
                scaled.put((value shr 16).toByte())
            }
            C.ENCODING_PCM_32BIT -> scaled.putInt(
                (input.int * gain).roundToLong()
                    .coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
            )
            else -> {
                val value = (input.float * gain).toFloat()
                // Attenuation keeps a decoder's own over-range samples; a boost must not add any.
                scaled.putFloat(if (gain > 1.0) value.coerceIn(-1f, 1f) else value)
            }
        }
    }

    private companion object {
        val SUPPORTED_ENCODINGS = setOf(
            C.ENCODING_PCM_16BIT,
            C.ENCODING_PCM_24BIT,
            C.ENCODING_PCM_32BIT,
            C.ENCODING_PCM_FLOAT
        )
        const val PCM_24_LIMIT = 1 shl 23
        /** 1/50 second: long enough to hide a step when the setting changes mid-track. */
        const val RAMP_DIVISOR = 50

        fun readTags(metadata: Metadata?): ReplayGainTags {
            if (metadata == null) return ReplayGainTags.UNKNOWN
            val values = LinkedHashMap<String, String>()
            for (index in 0 until metadata.length()) {
                val (key, value) = when (val entry = metadata[index]) {
                    is VorbisComment -> entry.key to entry.value
                    is TextInformationFrame -> entry.description to entry.values.firstOrNull()
                    is InternalFrame -> entry.description to entry.text
                    else -> continue
                }
                if (key == null || value == null) continue
                values.getOrPut(key.trim().uppercase()) { value }
            }
            return ReplayGainTagReader.fromComments(values)
        }
    }
}

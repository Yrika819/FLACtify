package com.flactify.audio

import kotlin.math.log10
import kotlin.math.pow

/** Validated ReplayGain 1.0 metadata. Peak values are linear full-scale ratios. */
data class ReplayGainTags(
    val trackGainDb: Double? = null,
    val albumGainDb: Double? = null,
    val trackPeak: Double? = null,
    val albumPeak: Double? = null,
    val referenceLoudnessDb: Double? = null,
    /** True for Opus R128 metadata, which is not a ReplayGain dB string. */
    val r128TrackGainDb: Double? = null
) {
    val hasReplayGain: Boolean
        get() = trackGainDb != null || albumGainDb != null || trackPeak != null || albumPeak != null

    companion object {
        val UNKNOWN = ReplayGainTags()
    }
}

enum class ReplayGainSelection { TRACK, ALBUM }

/** Persisted user choices, applied to playback by [ReplayGainAudioSink]. */
data class ReplayGainPreferences(
    val enabled: Boolean = false,
    val selection: ReplayGainSelection = ReplayGainSelection.TRACK,
    val preampDb: Double = 0.0,
    val preventClipping: Boolean = true
)

/** The `DIAGNOSTIC_ONLY` names predate playback support; [label] is what the UI shows. */
enum class ReplayGainCorrectionStatus(val label: String) {
    DISABLED("オフ"),
    NO_TAG("タグなし"),
    ACTIVE_DIAGNOSTIC_ONLY("補正あり"),
    CLIPPING_GUARDED_DIAGNOSTIC_ONLY("補正あり（クリップ防止で制限）"),
    R128_ONLY("R128タグのみ（補正なし）"),
    UNSUPPORTED_FORMAT("非対応形式"),
}

/**
 * One item's correction. Diagnostics derive it from library tags, [ReplayGainAudioSink] from the
 * tags of the stream being played.
 */
data class ReplayGainCorrection(
    val status: ReplayGainCorrectionStatus = ReplayGainCorrectionStatus.DISABLED,
    val selectedGainDb: Double? = null,
    val requestedGainDb: Double? = null,
    val appliedGainDb: Double? = null,
    val linearGain: Double? = null,
    val usedPeak: Double? = null,
    val message: String? = null
) {
    companion object {
        val UNKNOWN = ReplayGainCorrection()
    }
}

/** Framework-free calculation shared by playback and diagnostics. */
object ReplayGainCalculator {
    /** Real recordings need far less; this only bounds corrupt tags. */
    private const val MAX_BOOST_DB = 20.0

    fun calculate(
        tags: ReplayGainTags,
        preferences: ReplayGainPreferences,
        formatSupported: Boolean = true
    ): ReplayGainCorrection {
        if (!preferences.enabled) {
            return ReplayGainCorrection(message = "ReplayGain is disabled")
        }
        if (!formatSupported) {
            return ReplayGainCorrection(
                status = ReplayGainCorrectionStatus.UNSUPPORTED_FORMAT,
                message = "This container is not supported for ReplayGain tag diagnostics"
            )
        }
        if (!tags.hasReplayGain && tags.r128TrackGainDb != null) {
            return ReplayGainCorrection(
                status = ReplayGainCorrectionStatus.R128_ONLY,
                selectedGainDb = tags.r128TrackGainDb,
                message = "R128 metadata is distinct from ReplayGain and is not applied"
            )
        }
        val selectedGain = when (preferences.selection) {
            ReplayGainSelection.ALBUM -> tags.albumGainDb ?: tags.trackGainDb
            ReplayGainSelection.TRACK -> tags.trackGainDb
        } ?: return ReplayGainCorrection(
            status = ReplayGainCorrectionStatus.NO_TAG,
            message = "No ReplayGain gain tag"
        )
        val selectedPeak = when (preferences.selection) {
            ReplayGainSelection.ALBUM -> tags.albumPeak ?: tags.trackPeak
            ReplayGainSelection.TRACK -> tags.trackPeak
        }
        val requested = selectedGain + preferences.preampDb
        val limit = when {
            !preferences.preventClipping -> MAX_BOOST_DB
            selectedPeak.isUsablePeak() -> minOf(MAX_BOOST_DB, -20.0 * log10(selectedPeak!!))
            // Without a peak there is no way to know that a boost is safe.
            else -> 0.0
        }
        val safe = minOf(requested, limit)
        val status = if (safe < requested) {
            ReplayGainCorrectionStatus.CLIPPING_GUARDED_DIAGNOSTIC_ONLY
        } else {
            ReplayGainCorrectionStatus.ACTIVE_DIAGNOSTIC_ONLY
        }
        return ReplayGainCorrection(
            status = status,
            selectedGainDb = selectedGain,
            requestedGainDb = requested,
            appliedGainDb = safe,
            linearGain = 10.0.pow(safe / 20.0),
            usedPeak = selectedPeak?.takeIf { it.isUsablePeak() },
            message = "ライブラリのタグから計算した値です。WAVなど、再生時にタグを読めない形式には適用されません"
        )
    }

    private fun Double?.isUsablePeak(): Boolean = this != null && isFinite() && this > 0.0
}


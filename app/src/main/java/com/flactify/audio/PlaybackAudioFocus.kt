package com.flactify.audio

import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer

/**
 * Audio-focus rules for the service, which briefly owns two players while spatial audio switches.
 *
 * Media3 requests focus per player, so a plain `play()` on the replacement sends the outgoing
 * player a permanent focus loss that clears its `playWhenReady`. If the switch then fails, the
 * restored player would stay stopped. Ownership is therefore moved explicitly.
 */
internal object PlaybackAudioFocus {
    val ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .build()

    /**
     * False while a call or a prompt has suspended playback. Only the current player will be told
     * when focus returns; a replacement would have to request it now and talk over the call.
     */
    fun canHandOver(from: ExoPlayer): Boolean = !from.playWhenReady ||
        from.playbackSuppressionReason !=
        Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS

    /** Detaches [from] from focus before [to] requests it, so [from] never observes the loss. */
    fun handOver(from: ExoPlayer, to: ExoPlayer, resume: Boolean) {
        if (!resume) return
        from.setAudioAttributes(ATTRIBUTES, false)
        to.play()
    }

    /** Undoes [handOver] once the failed replacement has been released. */
    fun takeBack(player: ExoPlayer) {
        player.setAudioAttributes(ATTRIBUTES, true)
    }
}

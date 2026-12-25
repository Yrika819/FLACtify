package com.flactify

import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Counts the plays that start without a tap: automatic advances and repeats.
 *
 * It listens to the service's own player, not to a MediaController: playback continues without a
 * screen, and a controller compares snapshots, so it can miss consecutive repeats of one track.
 *
 * A tapped track arrives as a playlist change and is already counted by the ViewModel. Next and
 * previous arrive as seeks and are not plays.
 */
internal class PlaybackPlayCounter(private val recordPlay: (String) -> Unit) : Player.Listener {
    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO &&
            reason != Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT
        ) return
        val uri = mediaItem?.localConfiguration?.uri?.toString() ?: return
        recordPlay(uri)
    }
}

/** Tells an open screen that the service recorded a play, so shown statistics can refresh. */
internal object PlaybackStatsBus {
    private val _recordedPlays = MutableStateFlow(0L)
    val recordedPlays: StateFlow<Long> = _recordedPlays.asStateFlow()

    fun notifyPlayRecorded() = _recordedPlays.update { it + 1L }
}

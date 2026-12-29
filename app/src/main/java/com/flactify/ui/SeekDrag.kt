package com.flactify.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.flactify.viewmodel.PositionState

/**
 * Where the user is dragging the seek bar to. Playback is moved once, on release: seeking on every
 * step of the drag restarted the decoder many times and made the sound stutter.
 *
 * Use one instance per track, so that a drag that outlasts its track is dropped.
 */
internal class SeekDrag {
    private var fraction by mutableStateOf<Float?>(null)

    fun moveTo(fraction: Float) {
        this.fraction = fraction.coerceIn(0f, 1f)
    }

    /** The position to show: the target while dragging, otherwise where playback is. */
    fun shownPositionMs(position: PositionState): Long =
        targetMs(position) ?: position.positionMs

    /** Ends the drag. Null when nothing was dragged or the track cannot be moved. */
    fun release(position: PositionState): Long? = targetMs(position).also { fraction = null }

    private fun targetMs(position: PositionState): Long? {
        val duration = position.seekableDurationMs ?: return null
        return fraction?.let { (it.toDouble() * duration).toLong() }
    }
}

internal val PositionState.seekableDurationMs: Long?
    get() = durationMs?.takeIf { isSeekable && it > 0L }

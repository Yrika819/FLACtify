package com.flactify.viewmodel

import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import io.mockk.every
import io.mockk.mockk

/**
 * A [MediaController] mock backed by real queue, shuffle and repeat state, so a test can assert
 * what the service ends up playing instead of which calls were made on the way there.
 */
internal class FakeMediaSession(initialItems: List<MediaItem> = emptyList()) {
    val items = initialItems.toMutableList()
    var currentIndex = 0
    var positionMs = 0L
    var playing = false
    var shuffle = false
    var repeat = Player.REPEAT_MODE_OFF
    var listener: Player.Listener? = null

    val controller: MediaController = mockk(relaxed = true)

    /** How often the current item was taken out of the queue, which is audible while playing. */
    var interruptions = 0

    val queueIds: List<String> get() = items.map(MediaItem::mediaId)
    val currentId: String? get() = items.getOrNull(currentIndex)?.mediaId

    init {
        every { controller.mediaItemCount } answers { items.size }
        every { controller.getMediaItemAt(any()) } answers { items[firstArg()] }
        every { controller.currentMediaItem } answers { items.getOrNull(currentIndex) }
        every { controller.currentMediaItemIndex } answers { currentIndex }
        every { controller.currentPosition } answers { positionMs }
        every { controller.duration } returns 180_000L
        every { controller.mediaMetadata } answers {
            items.getOrNull(currentIndex)?.mediaMetadata ?: MediaMetadata.EMPTY
        }
        every { controller.playerError } returns null
        every { controller.isPlaying } answers { playing }
        every { controller.play() } answers { playing = items.isNotEmpty() }
        every { controller.pause() } answers { playing = false }
        every { controller.clearMediaItems() } answers {
            if (playing) interruptions++
            items.clear()
            currentIndex = 0
            positionMs = 0L
            playing = false
        }
        every { controller.addMediaItems(any<List<MediaItem>>()) } answers { items.addAll(firstArg()) }
        every { controller.addMediaItems(any(), any()) } answers {
            val added = secondArg<List<MediaItem>>()
            items.addAll(firstArg(), added)
            if (firstArg<Int>() <= currentIndex && items.size > added.size) currentIndex += added.size
        }
        every { controller.removeMediaItems(any(), any()) } answers {
            val from = firstArg<Int>()
            val to = secondArg<Int>()
            check(currentIndex !in from until to) { "the current item must stay in the queue" }
            repeat(to - from) { items.removeAt(from) }
            if (to <= currentIndex) currentIndex -= to - from
        }
        every { controller.addMediaItem(any<Int>(), any()) } answers { items.add(firstArg(), secondArg()) }
        every { controller.removeMediaItem(any()) } answers { items.removeAt(firstArg()) }
        every { controller.setMediaItems(any<List<MediaItem>>(), any(), any()) } answers {
            items.clear()
            items.addAll(firstArg())
            currentIndex = secondArg()
            positionMs = thirdArg()
        }
        every { controller.seekTo(any<Int>(), any<Long>()) } answers {
            currentIndex = firstArg()
            positionMs = secondArg()
        }
        every { controller.shuffleModeEnabled } answers { shuffle }
        every { controller.shuffleModeEnabled = any() } answers {
            val enabled = firstArg<Boolean>()
            if (shuffle != enabled) {
                shuffle = enabled
                listener?.onShuffleModeEnabledChanged(enabled)
            }
        }
        every { controller.repeatMode } answers { repeat }
        every { controller.repeatMode = any() } answers {
            val mode = firstArg<Int>()
            if (repeat != mode) {
                repeat = mode
                listener?.onRepeatModeChanged(mode)
            }
        }
    }
}

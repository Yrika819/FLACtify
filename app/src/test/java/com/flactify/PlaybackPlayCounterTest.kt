package com.flactify

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackPlayCounterTest {
    private val recorded = mutableListOf<String>()
    private val counter = PlaybackPlayCounter(recorded::add)

    @Test
    fun `an automatic advance counts the new track once`() {
        counter.onMediaItemTransition(item("b"), Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)

        assertEquals(listOf("content://b"), recorded)
    }

    @Test
    fun `every repeat of one track counts`() {
        repeat(3) { counter.onMediaItemTransition(item("a"), Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) }

        assertEquals(List(3) { "content://a" }, recorded)
    }

    @Test
    fun `taps queue updates and next or previous are not counted here`() {
        counter.onMediaItemTransition(item("a"), Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED)
        counter.onMediaItemTransition(item("b"), Player.MEDIA_ITEM_TRANSITION_REASON_SEEK)
        counter.onMediaItemTransition(null, Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)

        assertTrue(recorded.isEmpty())
    }

    private fun item(id: String): MediaItem {
        val uri = mockk<Uri>(relaxed = true)
        every { uri.toString() } returns "content://$id"
        return MediaItem.Builder().setMediaId("content://$id").setUri(uri).build()
    }
}

package com.flactify.audio

import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class PlaybackAudioFocusTest {
    /**
     * Models Android's focus stack for two players of one app: a grant sends a permanent loss to
     * the other holder, which Media3 turns into playWhenReady = false.
     */
    private class FocusStack {
        var holder: FakePlayer? = null
        fun request(player: FakePlayer) {
            holder?.takeIf { it !== player }?.playing = false
            holder = player
        }
    }

    private class FakePlayer(val stack: FocusStack, var handlesFocus: Boolean = true) {
        var playing = false
        var failOnPlay = false
        val player = mockk<ExoPlayer>(relaxed = true)

        init {
            every { player.playWhenReady } answers { playing }
            every { player.playbackSuppressionReason } returns Player.PLAYBACK_SUPPRESSION_REASON_NONE
            every { player.setAudioAttributes(any(), any()) } answers {
                assertEquals(PlaybackAudioFocus.ATTRIBUTES, firstArg<AudioAttributes>())
                handlesFocus = secondArg()
                if (!handlesFocus && stack.holder === this@FakePlayer) stack.holder = null
                if (handlesFocus && playing) stack.request(this@FakePlayer)
            }
            every { player.play() } answers {
                playing = true
                if (handlesFocus) stack.request(this@FakePlayer)
                if (failOnPlay) throw IllegalStateException("synthetic")
            }
            every { player.release() } answers {
                playing = false
                if (stack.holder === this@FakePlayer) stack.holder = null
            }
        }
    }

    private val stack = FocusStack()
    private val previous = FakePlayer(stack).also { it.player.play() }
    private val replacement = FakePlayer(stack)

    @Test
    fun `playback is declared as music so Media3 can manage focus`() {
        assertEquals(C.USAGE_MEDIA, PlaybackAudioFocus.ATTRIBUTES.usage)
        assertEquals(C.AUDIO_CONTENT_TYPE_MUSIC, PlaybackAudioFocus.ATTRIBUTES.contentType)
    }

    @Test
    fun `replacement takes focus without stopping either player`() {
        PlaybackAudioFocus.handOver(previous.player, replacement.player, resume = true)

        assertTrue(replacement.playing)
        assertTrue("the outgoing player must not see a focus loss", previous.playing)
        assertEquals(replacement, stack.holder)
    }

    @Test
    fun `failed replacement gives focus back and the previous player keeps playing`() {
        replacement.failOnPlay = true
        try {
            PlaybackAudioFocus.handOver(previous.player, replacement.player, resume = true)
            fail("expected the synthetic failure")
        } catch (_: IllegalStateException) {
        }
        replacement.player.release()
        PlaybackAudioFocus.takeBack(previous.player)

        assertTrue(previous.playing)
        assertTrue(previous.handlesFocus)
        assertEquals(previous, stack.holder)
    }

    @Test
    fun `paused playback is not started by a hand over`() {
        previous.playing = false
        PlaybackAudioFocus.handOver(previous.player, replacement.player, resume = false)
        assertFalse(replacement.playing)
    }

    @Test
    fun `no swap while a call or prompt has suspended playback`() {
        every { previous.player.playbackSuppressionReason } returns
            Player.PLAYBACK_SUPPRESSION_REASON_TRANSIENT_AUDIO_FOCUS_LOSS
        assertFalse(PlaybackAudioFocus.canHandOver(previous.player))

        previous.playing = false
        assertTrue(PlaybackAudioFocus.canHandOver(previous.player))
    }
}

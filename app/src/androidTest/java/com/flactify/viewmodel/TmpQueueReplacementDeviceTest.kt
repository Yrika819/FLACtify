package com.flactify.viewmodel

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.flactify.PlaybackService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.sin

/** Temporary review evidence: the real service while the queue around the current song changes. */
@RunWith(AndroidJUnit4::class)
class TmpQueueReplacementDeviceTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context: Context get() = instrumentation.targetContext
    private lateinit var playback: PlaybackController
    private lateinit var player: MediaController
    private val events = CopyOnWriteArrayList<String>()

    @Before
    fun connect() {
        val ready = CountDownLatch(1)
        main {
            playback = PlaybackController(
                scope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
                onPlayingChanged = {}, onMetadataChanged = { _, _ -> }, onTracksChanged = { _, _ -> },
                onShuffleChanged = {}, onRepeatChanged = {}, onProgress = { _, _ -> }
            )
            playback.initialize(context, onReady = { player = it; ready.countDown() }, onFailure = {})
        }
        assertTrue(ready.await(20, TimeUnit.SECONDS))
        main {
            player.shuffleModeEnabled = false
            player.repeatMode = Player.REPEAT_MODE_OFF
            player.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) { events += "playing=$isPlaying" }
                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    events += "item=${mediaItem?.mediaId?.substringAfterLast('/')}/$reason"
                }
                override fun onPositionDiscontinuity(
                    oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int
                ) { events += "jump=$reason:${oldPosition.positionMs}->${newPosition.positionMs}" }
            })
        }
    }

    @After
    fun disconnect() {
        main {
            player.clearMediaItems()
            playback.cleanup()
            context.stopService(Intent(context, PlaybackService::class.java))
        }
        Thread.sleep(1_000)
    }

    @Test
    fun soundContinuesWhileTheQueueAroundItChanges() = checkReplacement(shuffle = false)

    @Test
    fun soundContinuesWhileTheQueueAroundItChangesInShuffle() = checkReplacement(shuffle = true)

    private fun checkReplacement(shuffle: Boolean) {
        main { load("a", "b", "c") }
        await("queue") { player.mediaItemCount == 3 }
        main { player.shuffleModeEnabled = shuffle; player.seekTo(1, 0L); player.play() }
        await("sound") { player.isPlaying && player.currentPosition > 500 }
        events.clear()
        val startedAt = SystemClock.elapsedRealtime() - main { player.currentPosition }

        // Several changes in a row: added in front and behind, removed, same size with other songs, unchanged.
        val versions = listOf(
            listOf("x", "a", "b", "c", "d"), listOf("b", "d"), listOf("b", "c"), listOf("a", "b"), listOf("a", "b", "c", "d")
        )
        var last = main { player.currentPosition }
        for (version in versions) {
            main { load(*version.toTypedArray()) }
            await("service queue $version") { ids() == version }
            Thread.sleep(400)
            val now = main { player.currentPosition }
            assertTrue("$version: $last -> $now $events", now > last)
            last = now
            assertEquals("b", main { player.currentMediaItem!!.mediaId.substringAfterLast('/') })
            assertEquals(version.indexOf("b"), main { player.currentMediaItemIndex })
        }
        assertEquals("playback was disturbed", emptyList<String>(), events.filter { !it.startsWith("item=b") && !it.startsWith("jump=1:0->0") })
        assertTrue(main { player.isPlaying })
        assertTrue(main { player.hasNextMediaItem() })

        await("the next song") { player.currentMediaItem?.mediaId?.endsWith("/b") == false && player.isPlaying }
        // The song took as long as it is, so it was neither restarted nor cut.
        val took = SystemClock.elapsedRealtime() - startedAt
        assertTrue("took $took ms, $events", took in TONE_MS - 1_000L..TONE_MS + 2_500L)
        assertTrue("$events", events.any { it.endsWith("/${Player.MEDIA_ITEM_TRANSITION_REASON_AUTO}") })
    }

    @Test
    fun oneTapPlaysAgainAfterTheEndAndAfterAStop() {
        main { load("a", "b") }
        await("queue") { player.mediaItemCount == 2 }
        main { player.seekTo(1, TONE_MS - 1_000L); player.play() }
        await("the end") { player.playbackState == Player.STATE_ENDED }
        assertTrue(main { player.playWhenReady })
        main { playback.playPause() }
        await("sound after the end") { player.isPlaying && player.currentPosition in 1L..4_000L }
        assertEquals(1, main { player.currentMediaItemIndex })

        main { player.stop() }
        await("stop") { player.playbackState == Player.STATE_IDLE }
        main { playback.playPause() }
        await("sound after a stop") { player.isPlaying }
        main { playback.playPause() }
        await("pause") { !player.isPlaying && !player.playWhenReady }
    }

    private fun ids() = (0 until player.mediaItemCount).map { player.getMediaItemAt(it).mediaId.substringAfterLast('/') }

    private fun load(vararg names: String) = playback.setPlaylist(
        tracks = names.mapIndexed { index, name ->
            TrackData(name, "Artist", originalIndex = index, uri = Uri.fromFile(tone(name)))
        },
        fileExtension = { "wav" }, mimeType = { "audio/wav" }, forceRandom = false,
        resolveTargetIndex = { _, _, _ -> 0 }
    )

    private fun tone(name: String): File {
        val file = File(context.cacheDir, name)
        if (file.length() > 0L) return file
        val rate = 44_100
        val count = (rate * TONE_MS / 1_000).toInt()
        val data = ByteBuffer.allocate(44 + count * 2).order(ByteOrder.LITTLE_ENDIAN)
        data.put("RIFF".toByteArray()).putInt(36 + count * 2).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(count * 2)
        repeat(count) { data.putShort((sin(2 * Math.PI * (300 + name[0].code) * it / rate) * 2_000).toInt().toShort()) }
        return file.apply { writeBytes(data.array()) }
    }

    private fun <T> main(action: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(action) }
        return result!!.getOrThrow()
    }

    private fun await(label: String, condition: () -> Boolean) {
        val end = SystemClock.elapsedRealtime() + 30_000
        while (SystemClock.elapsedRealtime() < end) {
            if (main(condition)) return
            Thread.sleep(40)
        }
        throw AssertionError("Timed out waiting for $label: ${main { "${player.playbackState} ${ids()} ${player.currentPosition}" }} $events")
    }

    private companion object { const val TONE_MS = 12_000L }
}

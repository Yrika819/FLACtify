package com.flactify.viewmodel

import android.net.Uri
import androidx.media3.session.MediaController
import androidx.media3.common.Player
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.SettableFuture
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.Job
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackControllerTest {
    @Test
    fun `playPause pauses when playback is requested during buffering`() {
        val player = mockk<MediaController>(relaxed = true)
        every { player.playbackState } returns Player.STATE_BUFFERING
        every { player.isPlaying } returns false
        every { player.playWhenReady } returns true
        val controller = newController(player)

        controller.playPause()

        verify(exactly = 1) { player.pause() }
        verify(exactly = 0) { player.play() }
    }

    @Test
    fun `previous only changes the track near its start and with a track before it`() {
        val player = mockk<MediaController>(relaxed = true)
        val controller = newController(player)
        every { player.maxSeekToPreviousPosition } returns 3_000L
        fun changes(hasPrevious: Boolean, position: Long): Boolean {
            every { player.hasPreviousMediaItem() } returns hasPrevious
            every { player.currentPosition } returns position
            return controller.seekToPreviousChangesTrack()
        }

        assertTrue(changes(hasPrevious = true, position = 3_000L))
        assertTrue(!changes(hasPrevious = true, position = 3_001L))
        assertTrue(!changes(hasPrevious = false, position = 0L))
    }

    @Test
    fun `playPause starts playback when there is no outstanding play request`() {
        val player = mockk<MediaController>(relaxed = true)
        every { player.isPlaying } returns false
        every { player.playWhenReady } returns false
        val controller = newController(player)

        controller.playPause()

        verify(exactly = 1) { player.play() }
        verify(exactly = 0) { player.pause() }
    }

    @Test
    fun `playPause starts playback after the queue ended or was stopped`() {
        listOf(Player.STATE_ENDED, Player.STATE_IDLE).forEach { state ->
            val player = mockk<MediaController>(relaxed = true)
            every { player.playbackState } returns state
            every { player.playWhenReady } returns true
            val controller = newController(player)

            controller.playPause()

            verify(exactly = 1) { player.play() }
            verify(exactly = 0) { player.pause() }
        }
    }

    @Test
    fun `queue adjacency checks follow Media3 boundary state`() {
        val player = mockk<MediaController>(relaxed = true)
        every { player.hasNextMediaItem() } returns false
        every { player.hasPreviousMediaItem() } returns true
        val controller = newController(player)

        assertTrue(!controller.hasNextMediaItem())
        assertTrue(controller.hasPreviousMediaItem())
    }

    @Test
    fun `enqueue next inserts after current without replacing playback`() {
        val player = mockk<MediaController>(relaxed = true)
        every { player.currentMediaItemIndex } returns 1
        every { player.mediaItemCount } returns 3
        val controller = newController(player)

        assertEquals(
            QueueActionResult.SUCCESS,
            controller.enqueueNext(track("next", "content://next"), { "flac" }, { "audio/flac" })
        )
        verify(exactly = 1) { player.addMediaItem(2, any()) }
        verify(exactly = 0) { player.setMediaItems(any<List<androidx.media3.common.MediaItem>>(), any(), any()) }
    }

    @Test
    fun `enqueue end appends without replacing playback`() {
        val player = mockk<MediaController>(relaxed = true)
        every { player.mediaItemCount } returns 3
        val controller = newController(player)

        assertEquals(
            QueueActionResult.SUCCESS,
            controller.enqueueAtEnd(track("last", "content://last"), { "flac" }, { "audio/flac" })
        )
        verify(exactly = 1) { player.addMediaItem(3, any()) }
        verify(exactly = 0) { player.prepare() }
    }

    @Test
    fun `shuffle next is rejected instead of guessing at raw queue order`() {
        val player = mockk<MediaController>(relaxed = true)
        every { player.shuffleModeEnabled } returns true
        val controller = newController(player)

        assertEquals(
            QueueActionResult.SHUFFLE_NEXT_UNAVAILABLE,
            controller.enqueueNext(track("next", "content://next"), { "flac" }, { "audio/flac" })
        )
        verify(exactly = 0) { player.addMediaItem(any<Int>(), any()) }
    }

    @Test
    fun `current item cannot be removed but another item can`() {
        val player = mockk<MediaController>(relaxed = true)
        every { player.mediaItemCount } returns 3
        every { player.currentMediaItemIndex } returns 1
        val controller = newController(player)

        assertEquals(QueueActionResult.CURRENT_ITEM_PROTECTED, controller.removeQueueItem(1))
        assertEquals(QueueActionResult.SUCCESS, controller.removeQueueItem(2))
        verify(exactly = 1) { player.removeMediaItem(2) }
    }

    @Test
    fun `reorder is disabled while shuffle owns playback order`() {
        val player = mockk<MediaController>(relaxed = true)
        every { player.shuffleModeEnabled } returns true
        every { player.mediaItemCount } returns 3
        val controller = newController(player)

        assertEquals(
            QueueActionResult.SHUFFLE_REORDER_UNAVAILABLE,
            controller.moveQueueItem(0, 1)
        )
        verify(exactly = 0) { player.moveMediaItem(any(), any()) }
    }

    @Test
    fun `turning shuffle off updates the published queue`() {
        val session = FakeMediaSession(listOf(mediaItemFor(track("A", "content://a"))))
        val published = mutableListOf<PlaybackQueueSnapshot>()
        val controller = observingController(onQueue = published::add)
        setPlayer(controller, session.controller)
        session.listener = controller.createControllerListener(session.controller)

        session.controller.shuffleModeEnabled = true
        assertEquals(true, published.last().shuffleEnabled)
        session.controller.shuffleModeEnabled = false
        assertEquals(false, published.last().shuffleEnabled)
        session.controller.repeatMode = Player.REPEAT_MODE_ONE
        assertEquals(Player.REPEAT_MODE_ONE, published.last().repeatMode)
    }

    @Test
    fun `the next track reuses the queue and a changed queue is read again`() {
        val session = FakeMediaSession(
            listOf(mediaItemFor(track("A", "content://a")), mediaItemFor(track("B", "content://b")))
        )
        var timeline = mockk<androidx.media3.common.Timeline>()
        every { session.controller.currentTimeline } answers { timeline }
        val published = mutableListOf<PlaybackQueueSnapshot>()
        val controller = observingController(onQueue = published::add)
        setPlayer(controller, session.controller)
        val listener = controller.createControllerListener(session.controller)
        listener.onTimelineChanged(timeline, Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED)

        session.currentIndex = 1
        listener.onMediaItemTransition(session.items[1], Player.MEDIA_ITEM_TRANSITION_REASON_AUTO)

        assertEquals(1, published.last().currentIndex)
        assertEquals(listOf("A", "B"), published.last().items.map { it.title })
        verify(exactly = 2) { session.controller.getMediaItemAt(any()) }

        session.items[0] = mediaItemFor(track("Renamed", "content://a"))
        timeline = mockk()
        listener.onTimelineChanged(timeline, Player.TIMELINE_CHANGE_REASON_PLAYLIST_CHANGED)
        assertEquals(listOf("Renamed", "B"), published.last().items.map { it.title })
    }

    @Test
    fun `position updates slow down while hidden and resume at once`() = runTest {
        val session = FakeMediaSession(listOf(mediaItemFor(track("A", "content://a")))).apply { playing = true }
        var updates = 0
        val controller = observingController(backgroundScope, onProgress = { updates++ })
        setPlayer(controller, session.controller)
        controller.createControllerListener(session.controller).onIsPlayingChanged(true)
        advanceTimeBy(10_001L)
        assertEquals(41, updates)

        controller.setUiVisible(false)
        advanceTimeBy(250L)
        updates = 0
        advanceTimeBy(10_000L)
        assertEquals(4, updates)

        controller.setUiVisible(true)
        updates = 0
        runCurrent()
        assertEquals(1, updates)
        advanceTimeBy(1_001L)
        assertEquals(5, updates)
    }

    @Test
    fun `pausing while hidden reports the position before it is saved`() {
        val session = FakeMediaSession(listOf(mediaItemFor(track("A", "content://a")))).apply {
            playing = false
            positionMs = 12_345L
        }
        val events = mutableListOf<String>()
        val controller = PlaybackController(
            scope = CoroutineScope(Dispatchers.Unconfined),
            onPlayingChanged = { events += "playing=$it" },
            onMetadataChanged = { _, _ -> },
            onTracksChanged = { _, _ -> },
            onShuffleChanged = {},
            onRepeatChanged = {},
            onProgress = { position, _ -> events += "position=$position" }
        )
        setPlayer(controller, session.controller)
        val listener = controller.createControllerListener(session.controller)

        every { session.controller.playbackState } returns Player.STATE_READY
        listener.onIsPlayingChanged(false)
        assertEquals(listOf("position=12345", "playing=false"), events)

        // A stopped or emptied player no longer owns a position.
        events.clear()
        every { session.controller.playbackState } returns Player.STATE_IDLE
        listener.onIsPlayingChanged(false)
        assertEquals(listOf("playing=false"), events)
    }

    private fun observingController(
        scope: CoroutineScope = CoroutineScope(Dispatchers.Unconfined),
        onProgress: () -> Unit = {},
        onQueue: (PlaybackQueueSnapshot) -> Unit = {}
    ) = PlaybackController(
        scope = scope,
        onPlayingChanged = {},
        onMetadataChanged = { _, _ -> },
        onTracksChanged = { _, _ -> },
        onShuffleChanged = {},
        onRepeatChanged = {},
        onProgress = { _, _ -> onProgress() },
        onQueueChanged = onQueue
    )

    @Test
    fun `callbacks from replaced controller are ignored`() {
        val oldController = mockk<MediaController>(relaxed = true)
        val activeController = mockk<MediaController>(relaxed = true)
        val shuffleUpdates = mutableListOf<Boolean>()
        val controller = PlaybackController(
            scope = CoroutineScope(Dispatchers.Unconfined),
            onPlayingChanged = {},
            onMetadataChanged = { _, _ -> },
            onTracksChanged = { _, _ -> },
            onShuffleChanged = shuffleUpdates::add,
            onRepeatChanged = {},
            onProgress = { _, _ -> }
        )
        setPlayer(controller, oldController)
        val staleListener = controller.createControllerListener(oldController)
        setPlayer(controller, activeController)

        staleListener.onShuffleModeEnabledChanged(true)

        assertTrue(shuffleUpdates.isEmpty())
    }

    @Test
    fun `idle callback retains error state while Media3 reports player error`() {
        val player = mockk<MediaController>(relaxed = true)
        every { player.playerError } returns mockk(relaxed = true)
        val playbackUpdates = mutableListOf<Pair<Int, Boolean>>()
        val controller = PlaybackController(
            scope = CoroutineScope(Dispatchers.Unconfined),
            onPlayingChanged = {},
            onMetadataChanged = { _, _ -> },
            onTracksChanged = { _, _ -> },
            onShuffleChanged = {},
            onRepeatChanged = {},
            onProgress = { _, _ -> },
            onPlaybackStateChanged = { state, hasError -> playbackUpdates += state to hasError }
        )
        setPlayer(controller, player)

        controller.createControllerListener(player).onPlaybackStateChanged(Player.STATE_IDLE)

        assertEquals(listOf(Player.STATE_IDLE to true), playbackUpdates)
    }

    @Test
    fun `playTracks builds media items and starts playback`() {
        val player = mockk<MediaController>(relaxed = true)
        every { player.currentMediaItem } returns null
        val controller = PlaybackController(
            scope = CoroutineScope(Dispatchers.Unconfined),
            onPlayingChanged = {},
            onMetadataChanged = { _, _ -> },
            onTracksChanged = { _, _ -> },
            onShuffleChanged = {},
            onRepeatChanged = {},
            onProgress = { _, _ -> }
        )
        setPlayer(controller, player)
        val tracks = listOf(track("One", "content://one"), track("Two", "content://two"))

        controller.playTracks(tracks, 1, { "flac" }, { "audio/flac" })

        verify(exactly = 1) { player.setMediaItems(any<List<androidx.media3.common.MediaItem>>(), 1, 0L) }
        verify(exactly = 1) { player.prepare() }
        verify(exactly = 1) { player.play() }
    }

    @Test
    fun `enabling shuffle waits for the service instead of sending a duplicate round command`() {
        val player = mockk<MediaController>(relaxed = true)
        val controller = newController(player)

        controller.setShuffle(true)

        verify { player.shuffleModeEnabled = true }
        // PlaybackService.onShuffleModeEnabledChanged owns the round. Sending a second command
        // here made the service rebuild the same round twice.
        verify(exactly = 0) { player.sendCustomCommand(any(), any()) }
    }

    @Test
    fun `disabling shuffle keeps the queue order`() {
        val player = mockk<MediaController>(relaxed = true)
        val controller = newController(player)

        controller.setShuffle(false)

        verify { player.shuffleModeEnabled = false }
        verify(exactly = 0) { player.sendCustomCommand(any(), any()) }
    }

    @Test
    fun `playTracks starts a shuffle round for the new queue`() {
        val player = mockk<MediaController>(relaxed = true)
        every { player.currentMediaItem } returns null
        val controller = newController(player)

        controller.playTracks(
            listOf(track("One", "content://one"), track("Two", "content://two")),
            1,
            { "flac" },
            { "audio/flac" }
        )

        verify(exactly = 1) {
            player.sendCustomCommand(
                match {
                    it.customAction == com.flactify.PlaybackService.SESSION_COMMAND_START_SHUFFLE_ROUND
                },
                any()
            )
        }
    }

    @Test
    fun `setPlaylist does not rebuild the round for an unchanged queue`() {
        val tracks = listOf(track("One", "content://one"), track("Two", "content://two"))
        val player = mediaControllerWithQueue(tracks)
        every { player.shuffleModeEnabled } returns true
        val controller = newController(player)

        controller.setPlaylist(
            tracks, { "flac" }, { "audio/flac" }, forceRandom = false,
            resolveTargetIndex = { _, _, _ -> 0 }
        )

        // A library refresh with no queue change must not restart the active round.
        verify(exactly = 0) { player.sendCustomCommand(any(), any()) }
    }

    @Test
    fun `setPlaylist does not request a round when shuffle is explicitly off`() {
        val tracks = listOf(track("One", "content://one"), track("Two", "content://two"))
        val player = mediaControllerWithQueue(tracks)
        val controller = newController(player)

        controller.setPlaylist(
            tracks, { "flac" }, { "audio/flac" }, forceRandom = false,
            resolveTargetIndex = { _, _, _ -> 0 },
            restoreShuffle = false
        )

        verify(exactly = 0) { player.sendCustomCommand(any(), any()) }
    }

    @Test
    fun `cleanup releases player reference`() {
        val player = mockk<MediaController>(relaxed = true)
        val listener = mockk<Player.Listener>()
        val progressJob = mockk<Job>(relaxed = true)
        val future = Futures.immediateFuture(player)
        val controller = PlaybackController(
            scope = CoroutineScope(Dispatchers.Unconfined),
            onPlayingChanged = {},
            onMetadataChanged = { _, _ -> },
            onTracksChanged = { _, _ -> },
            onShuffleChanged = {},
            onRepeatChanged = {},
            onProgress = { _, _ -> }
        )
        setPlayer(controller, player)
        setPrivateField(controller, "listener", listener)
        setPrivateField(controller, "progressJob", progressJob)
        setPrivateField(controller, "controllerFuture", future)
        mockkStatic(MediaController::class)

        try {
            controller.cleanup()
            controller.cleanup()

            assertNull(controller.player)
            verify(exactly = 1) { player.removeListener(listener) }
            verify(exactly = 1) { progressJob.cancel() }
            verify(exactly = 1) { MediaController.releaseFuture(future) }
        } finally {
            unmockkStatic(MediaController::class)
        }
    }

    @Test
    fun `cleanup cancels an in-flight controller future`() {
        val future = SettableFuture.create<MediaController>()
        val controller = PlaybackController(
            scope = CoroutineScope(Dispatchers.Unconfined),
            onPlayingChanged = {},
            onMetadataChanged = { _, _ -> },
            onTracksChanged = { _, _ -> },
            onShuffleChanged = {},
            onRepeatChanged = {},
            onProgress = { _, _ -> }
        )
        setPrivateField(controller, "controllerFuture", future)
        mockkStatic(MediaController::class)

        try {
            controller.cleanup()

            assertTrue(future.isCancelled)
            verify(exactly = 1) { MediaController.releaseFuture(future) }
        } finally {
            unmockkStatic(MediaController::class)
        }
    }

    @Test
    fun `syncState reports idle state when queue is empty`() {
        val player = mockk<MediaController>(relaxed = true)
        every { player.currentMediaItem } returns null
        every { player.isPlaying } returns false
        val controller = PlaybackController(
            scope = CoroutineScope(Dispatchers.Unconfined),
            onPlayingChanged = {},
            onMetadataChanged = { _, _ -> error("metadata must not be emitted while idle") },
            onTracksChanged = { _, _ -> },
            onShuffleChanged = {},
            onRepeatChanged = {},
            onProgress = { _, _ -> }
        )
        setPlayer(controller, player)
        var idleReported = false

        controller.syncState { idleReported = true }

        assertTrue(idleReported)
    }

    @Test
    fun `setPlaylist skips rebuild when the requested queue is already loaded identically`() {
        val tracks = listOf(track("One", "content://one"), track("Two", "content://two"))
        val player = mediaControllerWithQueue(tracks)
        val controller = newController(player)

        controller.setPlaylist(tracks, { "flac" }, { "audio/flac" }, forceRandom = false, resolveTargetIndex = { _, _, _ -> 0 })

        verify(exactly = 0) { player.clearMediaItems() }
        verify(exactly = 0) { player.addMediaItems(any<List<androidx.media3.common.MediaItem>>()) }
        verify(exactly = 0) { player.prepare() }
        verify(exactly = 0) { player.seekTo(any<Int>(), any<Long>()) }
    }

    @Test
    fun `setPlaylist still applies explicit shuffle and repeat on an identical queue`() {
        val tracks = listOf(track("One", "content://one"))
        val player = mediaControllerWithQueue(tracks)
        val controller = newController(player)

        controller.setPlaylist(
            tracks, { "flac" }, { "audio/flac" }, forceRandom = false,
            resolveTargetIndex = { _, _, _ -> 0 },
            restoreShuffle = true, restoreRepeat = Player.REPEAT_MODE_ALL
        )

        verify(exactly = 1) { player.shuffleModeEnabled = true }
        verify(exactly = 1) { player.repeatMode = Player.REPEAT_MODE_ALL }
        verify(exactly = 0) { player.clearMediaItems() }
        verify(exactly = 0) { player.prepare() }
    }

    @Test
    fun `setPlaylist requests a round when restoring a shuffle queue`() {
        val tracks = listOf(track("One", "content://one"), track("Two", "content://two"))
        val player = mediaControllerWithQueue(tracks)
        every { player.currentMediaItemIndex } returns 0
        val controller = newController(player)

        controller.setPlaylist(
            tracks, { "flac" }, { "audio/flac" }, forceRandom = false,
            resolveTargetIndex = { _, _, _ -> 0 },
            restoreUri = Uri.parse("content://two"), restorePosition = 0L,
            restoreShuffle = true, restoreRepeat = Player.REPEAT_MODE_OFF
        )

        // Process regeneration restores the queue, then re-establishes the round at the resume item.
        verify(exactly = 1) { player.sendCustomCommand(any(), any()) }
    }

    @Test
    fun `setPlaylist rebuilds once when a track is added`() {
        val initial = listOf(track("One", "content://one"))
        val player = mediaControllerWithQueue(initial)
        val controller = newController(player)

        controller.setPlaylist(
            initial + track("Two", "content://two"),
            { "flac" }, { "audio/flac" }, forceRandom = false, resolveTargetIndex = { _, _, _ -> 0 }
        )

        verify(exactly = 1) { player.clearMediaItems() }
        verify(exactly = 1) { player.addMediaItems(any<List<androidx.media3.common.MediaItem>>()) }
        verify(exactly = 1) { player.prepare() }
    }

    @Test
    fun `setPlaylist rebuilds when only the metadata changes at the same count`() {
        val loaded = listOf(track("One", "content://one"), track("Two", "content://two"))
        val player = mediaControllerWithQueue(loaded)
        val controller = newController(player)

        // Same URIs and order, but the first title was edited in place.
        val relabelled = listOf(track("One (remastered)", "content://one"), track("Two", "content://two"))
        controller.setPlaylist(relabelled, { "flac" }, { "audio/flac" }, forceRandom = false, resolveTargetIndex = { _, _, _ -> 0 })

        verify(exactly = 1) { player.clearMediaItems() }
        verify(exactly = 1) { player.prepare() }
    }

    @Test
    fun `setPlaylist rebuilds when a single track is swapped at the same count`() {
        val loaded = listOf(track("One", "content://one"), track("Two", "content://two"))
        val player = mediaControllerWithQueue(loaded)
        val controller = newController(player)

        val swapped = listOf(track("One", "content://one"), track("Elsewhere", "content://elsewhere"))
        controller.setPlaylist(swapped, { "flac" }, { "audio/flac" }, forceRandom = false, resolveTargetIndex = { _, _, _ -> 0 })

        verify(exactly = 1) { player.clearMediaItems() }
        verify(exactly = 1) { player.prepare() }
    }

    @Test
    fun `seekTo publishes the requested position while playback is paused`() {
        val player = mockk<MediaController>(relaxed = true)
        every { player.duration } returns 60_000L
        val progressUpdates = mutableListOf<Pair<Long, Long?>>()
        val controller = PlaybackController(
            scope = CoroutineScope(Dispatchers.Unconfined),
            onPlayingChanged = {},
            onMetadataChanged = { _, _ -> },
            onTracksChanged = { _, _ -> },
            onShuffleChanged = {},
            onRepeatChanged = {},
            onProgress = { position, duration -> progressUpdates += position to duration }
        )
        setPlayer(controller, player)

        controller.seekTo(12_345L)

        verify(exactly = 1) { player.seekTo(12_345L) }
        assertEquals(listOf(12_345L to 60_000L), progressUpdates)
    }

    @Test
    fun `media item transition reports an unresolved duration as unknown`() {
        val player = mockk<MediaController>(relaxed = true)
        every { player.duration } returns androidx.media3.common.C.TIME_UNSET
        every { player.currentPosition } returns 0L
        val progressUpdates = mutableListOf<Pair<Long, Long?>>()
        val controller = PlaybackController(
            scope = CoroutineScope(Dispatchers.Unconfined),
            onPlayingChanged = {},
            onMetadataChanged = { _, _ -> },
            onTracksChanged = { _, _ -> },
            onShuffleChanged = {},
            onRepeatChanged = {},
            onProgress = { position, duration -> progressUpdates += position to duration }
        )
        setPlayer(controller, player)

        controller.createControllerListener(player).onMediaItemTransition(
            null,
            Player.MEDIA_ITEM_TRANSITION_REASON_AUTO
        )

        assertEquals(listOf(0L to null), progressUpdates)
    }

    @Test
    fun `ready state publishes a resolved duration while playback is paused`() {
        val player = mockk<MediaController>(relaxed = true)
        every { player.duration } returns 245_000L
        every { player.currentPosition } returns 12_000L
        every { player.isPlaying } returns false
        val progressUpdates = mutableListOf<Pair<Long, Long?>>()
        val controller = PlaybackController(
            scope = CoroutineScope(Dispatchers.Unconfined),
            onPlayingChanged = {},
            onMetadataChanged = { _, _ -> },
            onTracksChanged = { _, _ -> },
            onShuffleChanged = {},
            onRepeatChanged = {},
            onProgress = { position, duration -> progressUpdates += position to duration }
        )
        setPlayer(controller, player)

        controller.createControllerListener(player).onPlaybackStateChanged(Player.STATE_READY)

        assertEquals(listOf(12_000L to 245_000L), progressUpdates)
    }

    @Test
    fun `idle playback invalidates the resolved duration`() {
        val player = mockk<MediaController>(relaxed = true)
        var idleInvalidations = 0
        val controller = PlaybackController(
            scope = CoroutineScope(Dispatchers.Unconfined),
            onPlayingChanged = {},
            onMetadataChanged = { _, _ -> },
            onTracksChanged = { _, _ -> },
            onShuffleChanged = {},
            onRepeatChanged = {},
            onProgress = { _, _ -> },
            onPlaybackIdle = { idleInvalidations++ }
        )
        setPlayer(controller, player)

        controller.createControllerListener(player).onPlaybackStateChanged(Player.STATE_IDLE)

        assertEquals(1, idleInvalidations)
    }

    @Test
    fun `seekTo does not clamp against an unresolved duration`() {
        val player = mockk<MediaController>(relaxed = true)
        every { player.duration } returns androidx.media3.common.C.TIME_UNSET
        val progressUpdates = mutableListOf<Pair<Long, Long?>>()
        val controller = PlaybackController(
            scope = CoroutineScope(Dispatchers.Unconfined),
            onPlayingChanged = {},
            onMetadataChanged = { _, _ -> },
            onTracksChanged = { _, _ -> },
            onShuffleChanged = {},
            onRepeatChanged = {},
            onProgress = { position, duration -> progressUpdates += position to duration }
        )
        setPlayer(controller, player)

        controller.seekTo(90_000L)

        verify(exactly = 1) { player.seekTo(90_000L) }
        assertEquals(listOf(90_000L to null), progressUpdates)
    }

    @Test
    fun `media item transition reports a new URI even when metadata labels are unchanged`() {
        val uri = mockk<Uri>(relaxed = true)
        every { uri.toString() } returns "content://track/second"
        val item = androidx.media3.common.MediaItem.Builder()
            .setMediaId(uri.toString())
            .setUri(uri)
            .setMediaMetadata(
                androidx.media3.common.MediaMetadata.Builder()
                    .setTitle("Same title")
                    .setArtist("Same artist")
                    .setAlbumTitle("Same album")
                    .build()
            )
            .build()
        var transition: Pair<androidx.media3.common.MediaMetadata, Uri?>? = null
        val controller = PlaybackController(
            scope = CoroutineScope(Dispatchers.Unconfined),
            onPlayingChanged = {},
            onMetadataChanged = { _, _ -> },
            onTracksChanged = { _, _ -> },
            onShuffleChanged = {},
            onRepeatChanged = {},
            onProgress = { _, _ -> },
            onMediaItemTransition = { metadata, transitionedUri ->
                transition = metadata to transitionedUri
            }
        )

        controller.handleMediaItemTransition(item)

        assertEquals(uri, transition?.second)
        assertEquals("Same title", transition?.first?.title?.toString())
        assertEquals("Same artist", transition?.first?.artist?.toString())
    }

    @Test
    fun `a tag edit updates every queue entry of the track`() {
        val edited = track("Old", "content://edited")
        val other = track("Other", "content://other")
        val player = mediaControllerWithQueue(listOf(edited, other, edited))

        newController(player).replaceMediaItem(edited.uri, "New", "Artist", "Album")

        verify(exactly = 1) { player.replaceMediaItem(0, match { it.mediaMetadata.title == "New" }) }
        verify(exactly = 1) { player.replaceMediaItem(2, match { it.mediaMetadata.title == "New" }) }
        verify(exactly = 0) { player.replaceMediaItem(1, any()) }
    }

    private fun newController(player: MediaController): PlaybackController {
        val controller = PlaybackController(
            scope = CoroutineScope(Dispatchers.Unconfined),
            onPlayingChanged = {},
            onMetadataChanged = { _, _ -> },
            onTracksChanged = { _, _ -> },
            onShuffleChanged = {},
            onRepeatChanged = {},
            onProgress = { _, _ -> }
        )
        setPlayer(controller, player)
        return controller
    }

    private fun mediaControllerWithQueue(tracks: List<TrackData>): MediaController {
        val player = mockk<MediaController>(relaxed = true)
        every { player.currentMediaItem } returns null
        every { player.isPlaying } returns false
        every { player.mediaItemCount } returns tracks.size
        tracks.forEachIndexed { index, data ->
            every { player.getMediaItemAt(index) } returns mediaItemFor(data)
        }
        return player
    }

    private fun mediaItemFor(data: TrackData): androidx.media3.common.MediaItem =
        androidx.media3.common.MediaItem.Builder()
            .setMediaId(data.uri.toString())
            .setUri(data.uri)
            .setMimeType("audio/flac")
            .setMediaMetadata(
                androidx.media3.common.MediaMetadata.Builder()
                    .setTitle(data.title)
                    .setArtist(data.artist)
                    .setAlbumTitle(data.album)
                    .build()
            )
            .build()

    private fun setPlayer(controller: PlaybackController, player: MediaController) {
        setPrivateField(controller, "player", player)
    }

    private fun setPrivateField(controller: PlaybackController, name: String, value: Any?) {
        val field = PlaybackController::class.java.getDeclaredField(name)
        field.isAccessible = true
        field.set(controller, value)
    }

    private fun track(title: String, uri: String) = TrackData(
        title = title,
        artist = "Artist",
        album = "Album",
        originalIndex = 0,
        uri = mockk<Uri>(relaxed = true).also { every { it.toString() } returns uri }
    )
}

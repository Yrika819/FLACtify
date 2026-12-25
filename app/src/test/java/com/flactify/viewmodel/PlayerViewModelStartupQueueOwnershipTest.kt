package com.flactify.viewmodel

import android.content.ContentResolver
import android.content.Context
import android.content.SharedPreferences
import android.content.UriPermission
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import androidx.media3.common.MediaItem
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Startup may only refresh the queue startup itself loaded, never one the user is listening to. */
@OptIn(ExperimentalCoroutinesApi::class)
class PlayerViewModelStartupQueueOwnershipTest {
    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    @Test
    fun `validation refreshes the queue startup loaded and keeps the current item`() = runTest {
        val h = Harness(cached = listOf("a", "b"), validated = listOf("a", "b", "c"))
        launch { h.viewModel.performRestoreStartupLibrary(h.context, h.folder) }
        h.awaitProvisional()
        assertEquals(listOf("a", "b"), h.session.queueIds)
        h.session.currentIndex = 1
        h.session.positionMs = 42_000L
        h.session.playing = true

        h.finishValidation()
        advanceUntilIdle()

        assertEquals(listOf("a", "b", "c"), h.session.queueIds)
        assertEquals("b", h.session.currentId)
        assertEquals(42_000L, h.session.positionMs)
        assertTrue(h.session.playing)
    }

    @Test
    fun `validation keeps the queue the user picked while it was running`() = runTest {
        val h = Harness(cached = listOf("a", "b", "c"), validated = listOf("a", "b", "c", "d"))
        launch { h.viewModel.performRestoreStartupLibrary(h.context, h.folder) }
        h.awaitProvisional()
        h.viewModel.playAlbumTrack(h.context, h.tracks("b", "c"), 1)

        h.finishValidation()
        advanceUntilIdle()

        assertEquals(listOf("b", "c"), h.session.queueIds)
        assertEquals("c", h.session.currentId)
        assertTrue(h.session.playing)
        assertEquals(4, h.viewModel.trackList.value.size)
    }

    @Test
    fun `picking the whole library is still the user's queue`() = runTest {
        val h = Harness(cached = listOf("a", "b"), validated = listOf("a", "b", "c"))
        launch { h.viewModel.performRestoreStartupLibrary(h.context, h.folder) }
        h.awaitProvisional()
        h.viewModel.playAllTrack(h.context, h.tracks("a", "b"), 0)

        h.finishValidation()
        advanceUntilIdle()

        assertEquals(listOf("a", "b"), h.session.queueIds)
    }

    @Test
    fun `validation keeps a startup queue the user edited`() = runTest {
        val h = Harness(cached = listOf("a", "b"), validated = listOf("a", "b", "c"))
        launch { h.viewModel.performRestoreStartupLibrary(h.context, h.folder) }
        h.awaitProvisional()
        assertEquals(QueueActionResult.SUCCESS, h.viewModel.enqueueNext(h.tracks("b").single()))

        h.finishValidation()
        advanceUntilIdle()

        assertEquals(listOf("a", "b", "b"), h.session.queueIds)
    }

    @Test
    fun `a queue that outlived the screen is not replaced by the cached or validated library`() = runTest {
        val h = Harness(
            cached = listOf("a", "b", "c"),
            validated = listOf("a", "b", "c", "d"),
            serviceQueue = listOf("c", "b")
        )
        h.session.currentIndex = 1
        h.session.positionMs = 30_000L
        h.session.playing = true

        launch { h.viewModel.performRestoreStartupLibrary(h.context, h.folder) }
        h.awaitProvisional()
        assertEquals(listOf("c", "b"), h.session.queueIds)
        h.finishValidation()
        advanceUntilIdle()

        assertEquals(listOf("c", "b"), h.session.queueIds)
        assertEquals("b", h.session.currentId)
        assertEquals(30_000L, h.session.positionMs)
        assertTrue(h.session.playing)
    }

    @Test
    fun `choosing another folder still replaces the queue`() = runTest {
        val h = Harness(
            cached = emptyList(),
            validated = listOf("d", "e"),
            serviceQueue = listOf("a", "b")
        )
        h.gate.complete(Unit)

        h.viewModel.performDirectoryLoad(h.context, h.folder)
        advanceUntilIdle()

        assertEquals(listOf("d", "e"), h.session.queueIds)
    }

    private class Harness(
        cached: List<String>,
        validated: List<String>,
        serviceQueue: List<String> = emptyList()
    ) {
        val folder: Uri = uri("content://provider/tree/A")
        val gate = CompletableDeferred<Unit>()
        val viewModel = PlayerViewModel()
        val context = mockk<Context>(relaxed = true)
        private val uris = mutableMapOf<String, Uri>()
        val session = FakeMediaSession(
            serviceQueue.map { MediaItem.Builder().setMediaId(it).setUri(trackUri(it)).build() }
        )

        init {
            val resolver = mockk<ContentResolver>(relaxed = true)
            val permission = mockk<UriPermission>(relaxed = true)
            every { permission.uri } returns folder
            every { permission.isReadPermission } returns true
            every { resolver.persistedUriPermissions } returns listOf(permission)
            every { context.applicationContext } returns context
            every { context.contentResolver } returns resolver
            val preferences = mockk<SharedPreferences>(relaxed = true)
            every { preferences.getString(any(), null) } returns null

            val scanner = mockk<LibraryScanner>()
            coEvery { scanner.scan(any(), folder, any(), any(), any(), any()) } coAnswers {
                gate.await()
                LibraryScanResult(
                    tracks = tracks(*validated.toTypedArray()),
                    files = listOf(mockk<DocumentFile>()),
                    changed = true
                )
            }
            val playbackController = PlaybackController(
                scope = CoroutineScope(Dispatchers.Unconfined),
                onPlayingChanged = {},
                onMetadataChanged = { _, _ -> },
                onTracksChanged = { _, _ -> },
                onShuffleChanged = {},
                onRepeatChanged = {},
                onProgress = { _, _ -> }
            )
            setField(playbackController, "player", session.controller)
            setField(viewModel, "sharedPreferences", preferences)
            setField(viewModel, "libraryScanner", scanner)
            setField(viewModel, "playbackController", playbackController)

            val snapshot = cached.takeIf { it.isNotEmpty() }
                ?.let { LibraryCacheSnapshot(folder, tracks(*it.toTypedArray())) }
            setField(viewModel, "currentCacheSnapshot", snapshot)
            val preloaded = viewModel.javaClass.getDeclaredField("_preloadedCache")
                .apply { isAccessible = true }.get(viewModel)
            @Suppress("UNCHECKED_CAST")
            (preloaded as CompletableDeferred<LibraryCacheSnapshot?>).complete(snapshot)
        }

        fun tracks(vararg ids: String) = ids.mapIndexed { index, id ->
            TrackData(id, "Artist", album = "Album", originalIndex = index, uri = trackUri(id))
        }

        suspend fun awaitProvisional() = awaitLibraryState(message = "the cached library") {
            viewModel.startupState.value is StartupState.CacheRestored
        }

        suspend fun finishValidation() {
            gate.complete(Unit)
            awaitLibraryState(message = "the validated library") {
                viewModel.startupState.value is StartupState.Ready
            }
        }

        private fun trackUri(id: String): Uri = uris.getOrPut(id) { uri(id) }

        private fun uri(value: String): Uri =
            mockk<Uri>(relaxed = true).also { every { it.toString() } returns value }

        private fun setField(target: Any, name: String, value: Any?) {
            target.javaClass.getDeclaredField(name).apply { isAccessible = true; set(target, value) }
        }
    }
}

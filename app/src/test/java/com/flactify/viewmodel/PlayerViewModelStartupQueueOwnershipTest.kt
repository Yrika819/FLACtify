package com.flactify.viewmodel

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
        val h = StartupPlaybackHarness(cached = listOf("a", "b"), validated = listOf("a", "b", "c"))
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
        val h = StartupPlaybackHarness(cached = listOf("a", "b", "c"), validated = listOf("a", "b", "c", "d"))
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
        val h = StartupPlaybackHarness(cached = listOf("a", "b"), validated = listOf("a", "b", "c"))
        launch { h.viewModel.performRestoreStartupLibrary(h.context, h.folder) }
        h.awaitProvisional()
        h.viewModel.playAllTrack(h.context, h.tracks("a", "b"), 0)

        h.finishValidation()
        advanceUntilIdle()

        assertEquals(listOf("a", "b"), h.session.queueIds)
    }

    @Test
    fun `validation keeps a startup queue the user edited`() = runTest {
        val h = StartupPlaybackHarness(cached = listOf("a", "b"), validated = listOf("a", "b", "c"))
        launch { h.viewModel.performRestoreStartupLibrary(h.context, h.folder) }
        h.awaitProvisional()
        assertEquals(QueueActionResult.SUCCESS, h.viewModel.enqueueNext(h.tracks("b").single()))

        h.finishValidation()
        advanceUntilIdle()

        assertEquals(listOf("a", "b", "b"), h.session.queueIds)
    }

    @Test
    fun `a queue that outlived the screen is not replaced by the cached or validated library`() = runTest {
        val h = StartupPlaybackHarness(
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
        val h = StartupPlaybackHarness(
            cached = emptyList(),
            validated = listOf("d", "e"),
            serviceQueue = listOf("a", "b")
        )
        h.gate.complete(Unit)

        h.viewModel.performDirectoryLoad(h.context, h.folder)
        advanceUntilIdle()

        assertEquals(listOf("d", "e"), h.session.queueIds)
    }
}

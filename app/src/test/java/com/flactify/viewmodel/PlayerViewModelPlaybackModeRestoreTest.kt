package com.flactify.viewmodel

import androidx.media3.common.Player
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The saved shuffle and repeat modes must survive until startup has restored them. */
@OptIn(ExperimentalCoroutinesApi::class)
class PlayerViewModelPlaybackModeRestoreTest {
    @Before
    fun setUp() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() = Dispatchers.resetMain()

    private fun savedModes() =
        mutableMapOf<String, Any?>("shuffle" to true, "repeat" to Player.REPEAT_MODE_ALL)

    private fun StartupPlaybackHarness.assertSaved(shuffle: Boolean, repeat: Int) {
        assertEquals(shuffle, saved["shuffle"])
        assertEquals(repeat, saved["repeat"])
    }

    @Test
    fun `connecting to an empty player keeps the saved modes and startup restores them`() = runTest {
        val h = StartupPlaybackHarness(listOf("a", "b"), listOf("a", "b"), saved = savedModes())

        h.connect()
        h.assertSaved(shuffle = true, repeat = Player.REPEAT_MODE_ALL)

        launch { h.viewModel.performRestoreStartupLibrary(h.context, h.folder) }
        h.awaitProvisional()
        assertTrue(h.session.shuffle)
        assertEquals(Player.REPEAT_MODE_ALL, h.session.repeat)
        h.finishValidation()
        advanceUntilIdle()

        assertTrue(h.viewModel.isShuffleMode.value)
        assertEquals(Player.REPEAT_MODE_ALL, h.viewModel.repeatMode.value)
        h.assertSaved(shuffle = true, repeat = Player.REPEAT_MODE_ALL)
    }

    @Test
    fun `changes are saved once the modes were restored`() = runTest {
        val h = StartupPlaybackHarness(listOf("a"), listOf("a"), saved = savedModes())
        h.connect()
        launch { h.viewModel.performRestoreStartupLibrary(h.context, h.folder) }
        h.awaitProvisional()

        // For example from the notification or another controller.
        h.session.controller.shuffleModeEnabled = false
        h.session.controller.repeatMode = Player.REPEAT_MODE_ONE

        h.assertSaved(shuffle = false, repeat = Player.REPEAT_MODE_ONE)
        h.finishValidation()
        advanceUntilIdle()
        assertFalse(h.session.shuffle)
        assertEquals(Player.REPEAT_MODE_ONE, h.session.repeat)
    }

    @Test
    fun `an existing service queue wins over the saved modes`() = runTest {
        val h = StartupPlaybackHarness(
            listOf("a", "b"), listOf("a", "b"), serviceQueue = listOf("b"), saved = savedModes()
        )
        h.session.repeat = Player.REPEAT_MODE_ONE

        h.connect()
        launch { h.viewModel.performRestoreStartupLibrary(h.context, h.folder) }
        h.awaitProvisional()
        h.finishValidation()
        advanceUntilIdle()

        assertFalse(h.session.shuffle)
        assertEquals(Player.REPEAT_MODE_ONE, h.session.repeat)
        assertFalse(h.viewModel.isShuffleMode.value)
        h.assertSaved(shuffle = false, repeat = Player.REPEAT_MODE_ONE)
    }

    @Test
    fun `a toggle made before the restore is what gets restored`() = runTest {
        val h = StartupPlaybackHarness(
            emptyList(), listOf("a"),
            saved = mutableMapOf("shuffle" to false, "repeat" to Player.REPEAT_MODE_OFF)
        )
        h.connect()
        launch { h.viewModel.performRestoreStartupLibrary(h.context, h.folder) }
        h.viewModel.toggleShuffle()
        h.viewModel.toggleRepeat()

        h.finishValidation()
        advanceUntilIdle()

        assertTrue(h.session.shuffle)
        assertEquals(Player.REPEAT_MODE_ALL, h.session.repeat)
        h.assertSaved(shuffle = true, repeat = Player.REPEAT_MODE_ALL)
    }

    @Test
    fun `reconnecting to a restarted service keeps the saved modes for the next queue`() = runTest {
        val h = StartupPlaybackHarness(listOf("a"), listOf("a"), saved = savedModes())
        h.connect()
        launch { h.viewModel.performRestoreStartupLibrary(h.context, h.folder) }
        h.awaitProvisional()
        h.finishValidation()
        advanceUntilIdle()

        h.viewModel.updateSessionConnection(SessionConnectionState.RECONNECTING, 1L)
        val restarted = FakeMediaSession()
        h.connect(restarted)
        h.assertSaved(shuffle = true, repeat = Player.REPEAT_MODE_ALL)

        h.viewModel.playAllTrack(h.context, h.tracks("a"), 0)
        assertTrue(restarted.shuffle)
        assertEquals(Player.REPEAT_MODE_ALL, restarted.repeat)
        h.assertSaved(shuffle = true, repeat = Player.REPEAT_MODE_ALL)
    }
}

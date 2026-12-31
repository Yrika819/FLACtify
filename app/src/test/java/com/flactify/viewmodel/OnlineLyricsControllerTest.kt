package com.flactify.viewmodel

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OnlineLyricsControllerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val state = MutableStateFlow(OnlineLyricsState())
    private val query = LyricsQuery("曲", "歌手")
    private val lrc = "[00:01.00] 一行目"
    private var searches = 0

    private fun TestScope.controller(
        directory: File = File(folder.root, "online-lyrics"),
        find: suspend (LyricsQuery) -> LrclibResult = { LrclibResult.Found(lrc) }
    ) = OnlineLyricsController(
        this, state, OnlineLyricsStore { directory }, StandardTestDispatcher(testScheduler)
    ) { searches++; find(it) }

    @Test
    fun `showing a track never searches`() = runTest {
        controller().show("content://a")
        runCurrent()

        assertEquals(OnlineLyricsState("content://a"), state.value)
        assertEquals(0, searches)
    }

    @Test
    fun `found lyrics are shown and come back without another search`() = runTest {
        val controller = controller()
        controller.show("content://a")
        controller.search("content://a", query)
        assertEquals(OnlineLyricsStatus.SEARCHING, state.value.status)
        runCurrent()
        val found = OnlineLyricsState("content://a", OnlineLyricsStatus.FOUND, listOf(1_000L to "一行目"))
        assertEquals(found, state.value)

        controller.show("content://b")
        runCurrent()
        assertTrue(state.value.lyrics.isEmpty())
        controller.show("content://a")
        runCurrent()
        assertEquals(found, state.value)
        assertEquals(1, searches)
        assertEquals(1, File(folder.root, "online-lyrics").list()!!.size)
    }

    @Test
    fun `a late answer never reaches the next song`() = runTest {
        val answer = CompletableDeferred<LrclibResult>()
        // Models a request that finishes although it was cancelled.
        val controller = controller { withContext(NonCancellable) { answer.await() } }
        controller.show("content://a")
        controller.search("content://a", query)
        runCurrent()
        controller.show("content://b")
        answer.complete(LrclibResult.Found(lrc))
        runCurrent()

        assertEquals(OnlineLyricsState("content://b"), state.value)
        assertTrue(state.value.forTrack("content://c").lyrics.isEmpty())
    }

    @Test
    fun `a repeated tap and a tap for another track do not search again`() = runTest {
        val controller = controller()
        controller.show("content://a")
        controller.search("content://b", query)
        controller.search("content://a", query)
        controller.search("content://a", query)
        runCurrent()

        assertEquals(1, searches)
    }

    @Test
    fun `failures are reported and can be tried again`() = runTest {
        val results = ArrayDeque(
            listOf(LrclibResult.Offline, LrclibResult.NotFound, LrclibResult.Busy, LrclibResult.Failed,
                LrclibResult.Instrumental, LrclibResult.Found("  "))
        )
        val controller = controller { results.removeFirst() }
        controller.show("content://a")
        val seen = List(6) {
            controller.search("content://a", query)
            runCurrent()
            state.value.status
        }

        assertEquals(
            listOf(OnlineLyricsStatus.OFFLINE, OnlineLyricsStatus.NOT_FOUND, OnlineLyricsStatus.BUSY,
                OnlineLyricsStatus.FAILED, OnlineLyricsStatus.INSTRUMENTAL, OnlineLyricsStatus.NOT_FOUND),
            seen
        )
    }

    @Test
    fun `removed lyrics stay away`() = runTest {
        val controller = controller()
        controller.show("content://a")
        controller.search("content://a", query)
        runCurrent()
        controller.remove("content://a")
        runCurrent()
        controller.show(null)
        controller.show("content://a")
        runCurrent()

        assertTrue(state.value.lyrics.isEmpty())
        assertTrue(File(folder.root, "online-lyrics").list()!!.isEmpty())
    }

    @Test
    fun `lyrics are shown even when they cannot be saved`() = runTest {
        val controller = controller(directory = folder.newFile("not-a-directory"))
        controller.show("content://a")
        controller.search("content://a", query)
        runCurrent()

        assertEquals(OnlineLyricsStatus.FOUND, state.value.status)
    }
}

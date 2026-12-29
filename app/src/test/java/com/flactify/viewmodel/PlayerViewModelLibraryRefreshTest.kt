package com.flactify.viewmodel

import android.content.ContentResolver
import android.content.Context
import android.content.SharedPreferences
import android.content.UriPermission
import android.net.TestUri
import android.net.Uri
import androidx.lifecycle.viewModelScope
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** Songs copied to the folder while the app stays in memory have to show up without a restart. */
@OptIn(ExperimentalCoroutinesApi::class)
class PlayerViewModelLibraryRefreshTest {
    private val folder = TestUri("content://provider/tree/A")
    private val other = TestUri("content://provider/tree/B")
    private val saved = mutableMapOf<String, Any?>("last_uri" to folder.toString())
    private val session = FakeMediaSession()
    private val context = mockk<Context>(relaxed = true)
    private val scanner = mockk<LibraryScanner>()
    private lateinit var viewModel: PlayerViewModel
    private var inFolder = tracks("a", "b")
    private var scans = 0
    private var nowMs = 1_000_000L
    private var duringScan: suspend ((LibraryScanProgress) -> Unit) -> Unit = {}

    @Before
    fun setUp() {
        Dispatchers.setMain(Dispatchers.Unconfined)
        viewModel = PlayerViewModel()
        mockkStatic(Uri::class)
        every { Uri.parse(any()) } answers { TestUri(firstArg()) }

        val resolver = mockk<ContentResolver>(relaxed = true)
        every { resolver.persistedUriPermissions } returns listOf(folder, other).map { uri ->
            mockk<UriPermission>(relaxed = true).also {
                every { it.uri } returns uri
                every { it.isReadPermission } returns true
            }
        }
        every { context.applicationContext } returns context
        every { context.contentResolver } returns resolver

        coEvery { scanner.scan(any(), any(), any(), any(), any(), any()) } coAnswers {
            scans++
            val known = thirdArg<List<TrackData>>()
            duringScan(arg(3))
            val found = inFolder
            LibraryScanResult(found, listOf(mockk()), changed = found.map { it.uri } != known.map { it.uri })
        }
        every { session.controller.playWhenReady } answers { session.playing }
        val controller = PlaybackController(
            CoroutineScope(Dispatchers.Unconfined), {}, { _, _ -> }, { _, _ -> }, {}, {}, { _, _ -> }
        )
        setField(controller, "player", session.controller)
        setField(viewModel, "sharedPreferences", preferences())
        setField(viewModel, "libraryScanner", scanner)
        setField(viewModel, "playbackController", controller)
        setField(viewModel, "currentCacheSnapshot", LibraryCacheSnapshot(folder, inFolder))
        viewModel.elapsedRealtimeMs = { nowMs }
    }

    @After
    fun tearDown() {
        viewModel.viewModelScope.cancel()
        unmockkStatic(Uri::class)
        Dispatchers.resetMain()
    }

    @Test
    fun `returning to the app shows songs added meanwhile`() = runBlocking {
        startUp()
        inFolder = tracks("a", "b", "c")
        nowMs += 60_000

        viewModel.refreshLibrary(context)
        awaitIdle()

        assertEquals(listOf("a", "b", "c"), viewModel.trackList.value)
        assertEquals("1曲を追加", viewModel.libraryRefreshResult.value?.message)
        assertEquals(listOf("a", "b", "c"), session.queueIds.map { it.substringAfterLast('/') })
    }

    @Test
    fun `quick app switches do not rescan but the button always does`() = runBlocking {
        startUp()
        nowMs += 5_000

        viewModel.refreshLibrary(context)
        awaitIdle()
        assertEquals(1, scans)

        viewModel.refreshLibrary(context, userInitiated = true)
        awaitIdle()
        assertEquals(2, scans)
        assertEquals("新しい曲はありません", viewModel.libraryRefreshResult.value?.message)
        viewModel.consumeLibraryRefreshResult()
        assertNull(viewModel.libraryRefreshResult.value)
    }

    @Test
    fun `an unchanged folder stays silent when checked automatically`() = runBlocking {
        startUp()
        nowMs += 60_000
        val generation = viewModel.libraryRefreshGeneration.value

        viewModel.refreshLibrary(context)
        awaitIdle()

        assertEquals(2, scans)
        assertNull(viewModel.libraryRefreshResult.value)
        assertEquals(generation, viewModel.libraryRefreshGeneration.value)
    }

    @Test
    fun `a running check is not started twice and startup is left alone`() = runBlocking {
        viewModel.refreshLibrary(context)
        assertEquals("startup has not finished connecting yet", 0, scans)

        startUp()
        val gate = CompletableDeferred<Unit>()
        duringScan = { gate.await() }
        viewModel.refreshLibrary(context, userInitiated = true)
        viewModel.refreshLibrary(context, userInitiated = true)
        gate.complete(Unit)
        awaitIdle()

        assertEquals(2, scans)
    }

    @Test
    fun `a playing library queue is updated later instead of being interrupted`() = runBlocking {
        startUp()
        session.playing = true
        inFolder = tracks("a", "b", "c")
        nowMs += 60_000
        viewModel.refreshLibrary(context)
        awaitIdle()

        assertEquals(3, viewModel.trackList.value.size)
        assertEquals(2, session.items.size)
        assertTrue(session.playing)

        session.playing = false
        nowMs += 60_000
        viewModel.refreshLibrary(context)
        awaitIdle()

        assertEquals(3, session.items.size)
    }

    @Test
    fun `songs appear before a long scan has finished`() = runBlocking {
        startUp()
        val gate = CompletableDeferred<Unit>()
        duringScan = { publish ->
            publish(LibraryScanProgress(9, 3, "c", emptyList(), checkpoint = tracks("a", "b", "c")))
            gate.await()
        }
        viewModel.refreshLibrary(context, userInitiated = true)
        awaitLibraryState(message = "the checkpoint") { viewModel.trackList.value.size == 3 }

        assertTrue(viewModel.isScanningArtists.value)
        inFolder = tracks("a", "b", "c", "d")
        gate.complete(Unit)
        awaitIdle()
        assertEquals(listOf("a", "b", "c", "d"), viewModel.trackList.value)
    }

    @Test
    fun `an interrupted import of a new folder is remembered`() = runBlocking {
        startUp()
        val reached = CompletableDeferred<Unit>()
        duringScan = { publish ->
            publish(LibraryScanProgress(9, 1, "x", emptyList(), checkpoint = tracks("x")))
            reached.complete(Unit)
            CompletableDeferred<Unit>().await()
        }
        viewModel.loadDirectory(context, other)
        reached.await()
        viewModel.cancelScan()
        awaitIdle()

        assertEquals(other.toString(), saved["last_uri"])
        assertEquals(listOf("x"), viewModel.trackList.value)
        assertEquals(listOf("x"), session.queueIds.map { it.substringAfterLast('/') })
    }

    @Test
    fun `a check stopped by a tag edit is started again`() = runBlocking {
        startUp()
        val started = CompletableDeferred<Unit>()
        duringScan = { started.complete(Unit); CompletableDeferred<Unit>().await() }
        viewModel.refreshLibrary(context, userInitiated = true)
        started.await()

        duringScan = {}
        inFolder = tracks("a", "b", "c")
        editTag("content://provider/a")

        awaitLibraryState(message = "the new song") { viewModel.trackList.value.size == 3 }
        awaitIdle()
        assertEquals(3, scans)
    }

    @Test
    fun `a folder switch stopped by a tag edit still happens`() = runBlocking {
        startUp()
        val started = CompletableDeferred<Unit>()
        duringScan = { started.complete(Unit); CompletableDeferred<Unit>().await() }
        viewModel.loadDirectory(context, other)
        started.await()

        duringScan = {}
        inFolder = tracks("x")
        editTag("content://provider/a")

        awaitLibraryState(message = "the other folder") {
            saved["last_uri"] == other.toString() && viewModel.trackList.value == listOf("x")
        }
        awaitIdle()
    }

    @Test
    fun `starting a stopped folder switch again does not need the screen that asked for it`() = runBlocking {
        startUp()
        val started = CompletableDeferred<Unit>()
        duringScan = { started.complete(Unit); CompletableDeferred<Unit>().await() }
        val screen = mockk<Context>()
        every { screen.applicationContext } returns context
        viewModel.loadDirectory(screen, other)
        started.await()
        // The Activity may be gone by now, and what is kept for the restart must not hold on to it.
        every { screen.applicationContext } throws AssertionError("the closed screen was used")

        duringScan = {}
        inFolder = tracks("x")
        editTag("content://provider/a")

        awaitLibraryState(message = "the other folder") {
            saved["last_uri"] == other.toString() && viewModel.trackList.value == listOf("x")
        }
        awaitIdle()
    }

    @Test
    fun `an import resumed after a tag edit leaves the music that is playing alone`() = runBlocking {
        startUp()
        val shown = CompletableDeferred<Unit>()
        duringScan = { publish ->
            publish(LibraryScanProgress(9, 2, "y", emptyList(), checkpoint = tracks("x", "y")))
            shown.complete(Unit)
            CompletableDeferred<Unit>().await()
        }
        viewModel.loadDirectory(context, other)
        shown.await()
        awaitLibraryState(message = "the new queue") { session.queueIds.size == 2 && session.queueIds[0].endsWith("x") }
        // The user goes on to play a queue of their own from the new folder.
        viewModel.playAllTrack(context, tracks("y"), 0)
        session.playing = true
        val playing = session.queueIds

        duringScan = {}
        inFolder = tracks("x", "y", "z")
        editTag("content://provider/x")

        awaitLibraryState(message = "the rest of the folder") { viewModel.trackList.value.size == 3 }
        awaitIdle()
        assertEquals(playing, session.queueIds)
        assertTrue(session.playing)
    }

    @Test
    fun `a tag edit alone starts no scan`() = runBlocking {
        startUp()
        editTag("content://provider/a")
        awaitIdle()
        assertEquals(1, scans)
    }

    private suspend fun editTag(uri: String) {
        val editor = mockk<TagEditor>()
        coEvery { editor.updateTrackTags(any(), any(), any(), any()) } returns Result.success(TagEditResult(null))
        setField(viewModel, "tagEditor", editor)
        every { scanner.saveCache(any(), any(), any()) } returns Unit
        var saved = false
        viewModel.performUpdateTrackTags(
            context, TestUri(uri), "Edited", "Artist", "Album", "1", null, null, null, null, null, null, null, { saved = it }
        )
        assertTrue(saved)
    }

    private suspend fun startUp() {
        viewModel.performRestoreStartupLibrary(context, folder)
        awaitIdle()
        assertEquals(1, scans)
        assertFalse(session.items.isEmpty())
    }

    private suspend fun awaitIdle() =
        awaitLibraryState(message = "the scan to end") { !viewModel.isScanningArtists.value }

    private fun tracks(vararg ids: String) = ids.mapIndexed { index, id ->
        TrackData(id, "Artist", originalIndex = index, uri = TestUri("content://provider/$id"))
    }

    private fun preferences(): SharedPreferences {
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { editor.putString(any(), any()) } answers { saved[firstArg()] = secondArg(); editor }
        val preferences = mockk<SharedPreferences>(relaxed = true)
        every { preferences.edit() } returns editor
        every { preferences.getString(any(), any()) } answers { saved[firstArg()] as String? ?: secondArg() }
        every { preferences.getBoolean(any(), any()) } answers { secondArg() }
        every { preferences.getInt(any(), any()) } answers { secondArg() }
        return preferences
    }

    private fun setField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true; set(target, value) }
    }
}

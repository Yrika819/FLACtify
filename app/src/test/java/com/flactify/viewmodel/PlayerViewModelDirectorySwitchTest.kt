package com.flactify.viewmodel

import android.content.ContentResolver
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import io.mockk.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.TestCoroutineScheduler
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

@OptIn(ExperimentalCoroutinesApi::class)
class PlayerViewModelDirectorySwitchTest {
    // Dispatchers.Main is an UnconfinedTestDispatcher, separate from runTest's own scheduler. The
    // work launched on viewModelScope (Dispatchers.Main) then runs eagerly and deterministically,
    // instead of being left as an active job that runTest waits on and reports as a spurious
    // "test coroutine is not completing" failure.
    // Use an explicit scheduler: the no-argument factory probes Dispatchers.Main before
    // setUp(), which is unavailable in this plain JVM test environment and can leak an
    // uncaught exception into a later runTest class.
    private val dispatcher = UnconfinedTestDispatcher(TestCoroutineScheduler())

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `successful B scan activates B and persists B`() = runTest {
        val harness = Harness()
        harness.scanner.coEveryScan(harness.b, success("B"))
        harness.viewModel.loadDirectory(harness.context, harness.b)
        awaitLibraryState(message = "folder B to be published and persisted") {
            harness.scanFinished()
        }
        advanceUntilIdle()

        assertEquals(listOf("B"), harness.viewModel.trackList.value)
        assertEquals(harness.b.toString(), harness.lastUri)
        assertTrue(harness.viewModel.scanFailures.value.isEmpty())
    }

    @Test
    fun `failed B permission scan keeps A library queue URI and edit permission`() = runTest {
        val harness = Harness()
        harness.activateA(this)
        harness.permissionState(true)
        clearMocks(harness.playbackController, answers = false, recordedCalls = true, childMocks = false)
        harness.scanner.coEveryScan(harness.b, failed(SecurityException("permission denied")))

        harness.viewModel.loadDirectory(harness.context, harness.b)
        advanceUntilIdle()

        assertEquals(listOf("A"), harness.viewModel.trackList.value)
        assertEquals(harness.a.toString(), harness.lastUri)
        assertTrue(harness.viewModel.canEditMetadata.value)
        assertTrue(harness.viewModel.scanFailures.value.isNotEmpty())
        verify(exactly = 0) {
            harness.playbackController.setPlaylist(
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        }
    }

    @Test
    fun `failed B provider scan keeps A library queue URI and edit permission`() = runTest {
        val harness = Harness()
        harness.activateA(this)
        harness.permissionState(true)
        clearMocks(harness.playbackController, answers = false, recordedCalls = true, childMocks = false)
        harness.scanner.coEveryScan(harness.b, failed(IllegalStateException("provider failure")))

        harness.viewModel.loadDirectory(harness.context, harness.b)
        advanceUntilIdle()

        assertEquals(listOf("A"), harness.viewModel.trackList.value)
        assertEquals(harness.a.toString(), harness.lastUri)
        assertTrue(harness.viewModel.canEditMetadata.value)
        assertTrue(harness.viewModel.scanFailures.value.isNotEmpty())
        verify(exactly = 0) {
            harness.playbackController.setPlaylist(
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any()
            )
        }
    }

    @Test
    fun `folder switch adopts readable tracks and lists the failed documents`() = runTest {
        val harness = Harness()
        harness.activateA(this)
        harness.scanner.coEveryScan(harness.b, partial("B"))

        harness.viewModel.loadDirectory(harness.context, harness.b)
        awaitLibraryState(message = "the partially read folder B to be published") {
            harness.scanFinished()
        }
        advanceUntilIdle()

        assertEquals(listOf("B"), harness.viewModel.trackList.value)
        assertEquals(harness.b.toString(), harness.lastUri)
        assertEquals(listOf("broken.flac"), harness.viewModel.scanFailures.value)
        assertEquals(StartupState.Ready, harness.viewModel.startupState.value)
    }

    @Test
    fun `full rescan adopts readable tracks and hands the previous library to the scanner`() = runTest {
        val harness = Harness()
        harness.activateA(this)
        val previous = slot<List<TrackData>>()
        mockkStatic(Uri::class)
        try {
            every { Uri.parse(harness.a.toString()) } returns harness.a
            coEvery {
                harness.scanner.fullRescan(any(), harness.a, any(), any(), any(), capture(previous))
            } returns partial("A2")

            harness.viewModel.fullRescanCurrentLibrary(harness.context)
            awaitLibraryState(message = "the partially read rescan to be published") {
                harness.scanFinished()
            }
            advanceUntilIdle()
        } finally {
            unmockkStatic(Uri::class)
        }

        assertEquals(listOf("A2"), harness.viewModel.trackList.value)
        assertEquals(listOf("A"), previous.captured.map { it.title })
        assertEquals(listOf("broken.flac"), harness.viewModel.scanFailures.value)
    }

    @Test
    fun `inaccessible persisted folder at startup reports failure without committing empty library`() = runBlocking {
        val harness = Harness()
        harness.lastUri = harness.a.toString()
        harness.scanner.coEveryScan(harness.a, failed(SecurityException("unavailable")))

        harness.viewModel.loadDirectory(harness.context, harness.a)
        awaitLibraryState(message = "the failed startup folder scan to settle") {
            harness.viewModel.scanFailures.value.isNotEmpty() &&
                harness.viewModel.isReady.value &&
                !harness.viewModel.isScanningArtists.value
        }
        val scanJob = getField(harness.viewModel, "scanJob") as Job
        scanJob.join()

        assertTrue(harness.viewModel.trackList.value.isEmpty())
        assertEquals(harness.a.toString(), harness.lastUri)
        assertTrue(harness.viewModel.scanFailures.value.isNotEmpty())
        assertTrue(harness.viewModel.isReady.value)
        assertFalse(harness.viewModel.isScanningArtists.value)
        assertTrue("failed folder scan job should be complete", scanJob.isCompleted)
        harness.viewModel.cleanup()
    }

    private inner class Harness {
        val a: Uri = mockUri("content://provider/tree/A")
        val b: Uri = mockUri("content://provider/tree/B")
        val viewModel = PlayerViewModel()
        val scanner = mockk<LibraryScanner>()
        val playbackController = mockk<PlaybackController>(relaxed = true)
        val context = mockk<Context>(relaxed = true)
        private val resolver = mockk<ContentResolver>(relaxed = true)
        private val preferences = mockk<SharedPreferences>(relaxed = true)
        private val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        var lastUri: String? = null

        init {
            every { context.applicationContext } returns context
            every { context.contentResolver } returns resolver
            every { context.getSharedPreferences(any(), any()) } returns preferences
            every { preferences.edit() } returns editor
            every { preferences.getString("last_uri", null) } answers { lastUri }
            every { editor.putString("last_uri", any()) } answers {
                lastUri = secondArg()
                editor
            }
            every { editor.apply() } returns Unit
            setField(viewModel, "sharedPreferences", preferences)
            setField(viewModel, "libraryScanner", scanner)
            setField(viewModel, "playbackController", playbackController)
            @Suppress("UNCHECKED_CAST")
            val preloaded = getField(viewModel, "_preloadedCache") as CompletableDeferred<LibraryCacheSnapshot?>
            preloaded.complete(null)
        }

        fun permissionState(value: Boolean) {
            val state = getField(viewModel, "_canEditMetadata") as kotlinx.coroutines.flow.MutableStateFlow<Boolean>
            state.value = value
        }

        /**
         * A commit publishes one value after another on another thread. Seeing the first of them
         * does not mean that the rest is there, so tests wait for the whole scan.
         */
        fun scanFinished(): Boolean = (getField(viewModel, "scanJob") as Job).isCompleted

        suspend fun activateA(scope: TestScope) {
            scanner.coEveryScan(a, success("A"))
            viewModel.loadDirectory(context, a)
            awaitLibraryState(message = "folder A to be published and persisted") {
                scanFinished()
            }
            scope.advanceUntilIdle()
            assertEquals(listOf("A"), viewModel.trackList.value)
            assertEquals(a.toString(), lastUri)
        }
    }

    private fun LibraryScanner.coEveryScan(uri: Uri, result: LibraryScanResult) {
        coEvery { scan(any(), uri, any(), any(), any(), any()) } returns result
    }

    private fun mockUri(@Suppress("UNUSED_PARAMETER") value: String): Uri = mockk()

    private fun success(title: String) = LibraryScanResult(
        tracks = listOf(TrackData(title, "Artist", originalIndex = 0, uri = mockUri("content://track/$title"))),
        files = listOf(mockk<DocumentFile>()),
        changed = true
    )

    private fun partial(title: String) = success(title).copy(
        files = listOf(mockk<DocumentFile>(), mockk<DocumentFile>()),
        failedFiles = listOf("broken.flac"),
        scanSucceeded = false,
        failure = IllegalStateException("One or more files could not be read")
    )

    private fun failed(error: Exception) = LibraryScanResult(
        tracks = emptyList(), files = emptyList(), changed = false,
        scanSucceeded = false, failure = error
    )

    private fun setField(target: Any, name: String, value: Any) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true; set(target, value) }
    }

    private fun getField(target: Any, name: String): Any =
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target)
            ?: error("Field $name was null")
}

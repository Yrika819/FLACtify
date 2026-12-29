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

/**
 * [PlayerViewModel] wired to a real [PlaybackController] and a [FakeMediaSession], with a scan that
 * waits for [finishValidation]. Preferences are backed by [saved].
 */
internal class StartupPlaybackHarness(
    cached: List<String>,
    validated: List<String>,
    serviceQueue: List<String> = emptyList(),
    val saved: MutableMap<String, Any?> = mutableMapOf(),
    private val formatOf: (String) -> String? = { null }
) {
    private val extractor = TrackMetadataExtractor(mockk(relaxed = true))
    val folder: Uri = uri("content://provider/tree/A")
    val gate = CompletableDeferred<Unit>()
    val viewModel = PlayerViewModel()
    val playbackController: PlaybackController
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
        val preferences = preferences()

        val scanner = mockk<LibraryScanner>()
        coEvery { scanner.scan(any(), folder, any(), any(), any(), any()) } coAnswers {
            gate.await()
            // A real scan detects the format of every file it lists.
            validated.forEach { id -> formatOf(id)?.let { extractor.fileExtensionCache[trackUri(id)] = it } }
            LibraryScanResult(
                tracks = tracks(*validated.toTypedArray()),
                files = listOf(mockk<DocumentFile>()),
                changed = true
            )
        }
        playbackController = PlaybackController(
            scope = CoroutineScope(Dispatchers.Unconfined),
            onPlayingChanged = {},
            onMetadataChanged = { _, _ -> },
            onTracksChanged = { _, _ -> },
            onShuffleChanged = viewModel::handleShuffleModeChanged,
            onRepeatChanged = viewModel::handleRepeatModeChanged,
            onProgress = { _, _ -> },
            onAuthoritativeSnapshot = { controller, generation ->
                viewModel.resynchronizeNowPlayingState(controller, generation)
            }
        )
        setField(playbackController, "player", session.controller)
        setField(viewModel, "sharedPreferences", preferences)
        setField(viewModel, "libraryScanner", scanner)
        setField(viewModel, "metadataExtractor", extractor)
        setField(viewModel, "playbackController", playbackController)

        val snapshot = cached.takeIf { it.isNotEmpty() }
            ?.let { LibraryCacheSnapshot(folder, tracks(*it.toTypedArray())) }
        setField(viewModel, "currentCacheSnapshot", snapshot)
        val preloaded = viewModel.javaClass.getDeclaredField("_preloadedCache")
            .apply { isAccessible = true }.get(viewModel)
        @Suppress("UNCHECKED_CAST")
        (preloaded as CompletableDeferred<LibraryCacheSnapshot?>).complete(snapshot)
    }

    /** What PlaybackController does once a session connects: listen, then publish a snapshot. */
    fun connect(to: FakeMediaSession = session) {
        setField(playbackController, "player", to.controller)
        to.listener = playbackController.createControllerListener(to.controller)
        playbackController.syncState()
    }

    fun tracks(vararg ids: String) = ids.mapIndexed { index, id ->
        TrackData(id, "Artist", album = "Album", originalIndex = index, uri = trackUri(id), formatExtension = formatOf(id))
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

    private fun preferences(): SharedPreferences {
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { editor.putString(any(), any()) } answers { saved[firstArg()] = secondArg(); editor }
        every { editor.putBoolean(any(), any()) } answers { saved[firstArg()] = secondArg(); editor }
        every { editor.putInt(any(), any()) } answers { saved[firstArg()] = secondArg(); editor }
        val preferences = mockk<SharedPreferences>(relaxed = true)
        every { preferences.edit() } returns editor
        every { preferences.getString(any(), any()) } answers { saved[firstArg()] as String? ?: secondArg() }
        every { preferences.getBoolean(any(), any()) } answers { saved[firstArg()] as Boolean? ?: secondArg() }
        every { preferences.getInt(any(), any()) } answers { saved[firstArg()] as Int? ?: secondArg() }
        return preferences
    }

    private fun setField(target: Any, name: String, value: Any?) {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true; set(target, value) }
    }
}

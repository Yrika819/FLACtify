package com.flactify.viewmodel

import android.util.Log
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.documentfile.provider.DocumentFile
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaController
import androidx.media3.session.SessionResult
import com.flactify.PlaybackSettings
import com.flactify.PlaybackStatsBus
import com.flactify.SleepTimer
import com.flactify.audio.spatial.SpatialAudioMode
import com.flactify.audio.spatial.SpatialHrtfMixPercent
import com.flactify.audio.AudioRouteMonitor
import com.flactify.audio.AudioSourceReader
import com.flactify.audio.DirectPlaybackProbe
import com.flactify.audio.PlaybackDiagnostics
import com.flactify.audio.PlaybackDiagnosticsBus
import com.flactify.audio.SourceAudioInfo
import com.flactify.audio.ReplayGainCalculator
import com.flactify.audio.ReplayGainCorrection
import com.flactify.audio.ReplayGainPreferences
import com.flactify.audio.ReplayGainSelection
import com.flactify.audio.ReplayGainTags
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.google.common.util.concurrent.MoreExecutors
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Startup lifecycle for the cache-first library restore.
 *
 * The library is only authoritative once [Ready] is reached, after a validation scan completes.
 * [CacheRestored] means the previous library is being shown immediately from cache so the splash
 * can end, but it is still provisional until validation confirms the folder and the files.
 * [Validating] is the first-launch / no-cache path where there is nothing to show yet.
 * [Error] keeps whatever provisional library is on screen and surfaces the failure.
 */
sealed interface StartupState {
    data object Initializing : StartupState
    data class Validating(val provisionalTrackCount: Int) : StartupState
    data class CacheRestored(val provisionalTrackCount: Int) : StartupState
    data object Ready : StartupState
    data class Error(val message: String, val keptProvisionalLibrary: Boolean) : StartupState
}

/**
 * Metadata value for one library entry. URI identity is used explicitly by library deduplication;
 * value equality must still observe edits to metadata and artwork.
 */
data class TrackData(
    val title: String,
    val artist: String,
    val album: String = "不明なアルバム",
    val trackNumber: String? = null,
    val genre: String? = null,
    val year: String? = null,
    val composer: String? = null,
    val albumArtist: String? = null,
    val discNumber: String? = null,
    val comment: String? = null,
    val originalIndex: Int,
    val uri: Uri,
    val albumArtBytes: ByteArray? = null,
    val lastModified: Long = 0L,
    /**
     * Content-detected container used to restore Media3's MIME hint without reopening an
     * unchanged SAF document. This is a cache hint rather than user-facing track metadata, so it
     * intentionally does not participate in value equality.
     */
    val formatExtension: String? = null,
    /** Provider-reported byte length, or -1 when the provider did not expose one. */
    val fileSize: Long = -1L,
    /** Parsed loudness tags retained with the library snapshot; never applied to source audio. */
    val replayGainTags: ReplayGainTags = ReplayGainTags.UNKNOWN
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is TrackData) return false

        return title == other.title &&
            artist == other.artist &&
            album == other.album &&
            trackNumber == other.trackNumber &&
            genre == other.genre &&
            year == other.year &&
            composer == other.composer &&
            albumArtist == other.albumArtist &&
            discNumber == other.discNumber &&
            comment == other.comment &&
            originalIndex == other.originalIndex &&
            uri == other.uri &&
            java.util.Arrays.equals(albumArtBytes, other.albumArtBytes) &&
            lastModified == other.lastModified &&
            replayGainTags == other.replayGainTags
    }

    override fun hashCode(): Int {
        var result = title.hashCode()
        result = 31 * result + artist.hashCode()
        result = 31 * result + album.hashCode()
        result = 31 * result + (trackNumber?.hashCode() ?: 0)
        result = 31 * result + (genre?.hashCode() ?: 0)
        result = 31 * result + (year?.hashCode() ?: 0)
        result = 31 * result + (composer?.hashCode() ?: 0)
        result = 31 * result + (albumArtist?.hashCode() ?: 0)
        result = 31 * result + (discNumber?.hashCode() ?: 0)
        result = 31 * result + (comment?.hashCode() ?: 0)
        result = 31 * result + originalIndex
        result = 31 * result + uri.hashCode()
        result = 31 * result + java.util.Arrays.hashCode(albumArtBytes)
        result = 31 * result + lastModified.hashCode()
        result = 31 * result + replayGainTags.hashCode()
        return result
    }
}

/** Guards ViewModel-owned services from being installed again after Activity recreation. */
internal class ViewModelInitializationGate {
    private val started = AtomicBoolean(false)
    fun begin(): Boolean = started.compareAndSet(false, true)
}

@OptIn(UnstableApi::class)
class PlayerViewModel : ViewModel() {
    // Kept as a compatibility mirror for existing tests and tag-edit integration.
    private var controller: MediaController? = null
    private var playbackController: PlaybackController? = null
    private var sharedPreferences: SharedPreferences? = null
    private var userLibraryController: UserLibraryController? = null
    private val statisticsScope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))
    private var recommendationController: RecommendationController? = null
    private var onlineLyricsController: OnlineLyricsController? = null
    private var metadataExtractor: TrackMetadataExtractor? = null
    private var tagEditor: TagEditor? = null
    private var libraryScanner: LibraryScanner? = null

    private val _preloadedCache = CompletableDeferred<LibraryCacheSnapshot?>()
    @Volatile
    private var currentCacheSnapshot: LibraryCacheSnapshot? = null

    private val _isReady = MutableStateFlow(false)
    val isReady: StateFlow<Boolean> = _isReady

    private val _startupState = MutableStateFlow<StartupState>(StartupState.Initializing)
    val startupState: StateFlow<StartupState> = _startupState

    // Every library intention (startup restore, folder switch) takes a generation. A result that
    // arrives under an older generation must never overwrite the library, the saved cache or the
    // player queue of a newer intention.
    private val libraryGeneration = AtomicLong(0L)
    /** Serializes generation changes with the synchronous part of a library commit. */
    private val libraryCommitLock = Any()
    /**
     * Serializes library cache writes, and only those.
     *
     * A cache write is a whole-library serialisation plus an AtomicFile commit, which is by far the
     * slowest thing a library commit can do. It must never run while [libraryCommitLock] is held:
     * that monitor is also what the main thread takes to allocate the generation of the next folder
     * intention, so a slow write would park the UI thread for the whole disk operation.
     */
    private val libraryCacheWriteLock = Any()

    private fun nextLibraryGeneration(): Long = synchronized(libraryCommitLock) {
        libraryGeneration.incrementAndGet()
    }

    /** True when [generation] is still the newest library intention. */
    private fun isCurrentLibraryGeneration(generation: Long): Boolean =
        synchronized(libraryCommitLock) { libraryGeneration.get() == generation }

    /**
     * Persists the library cache of [generation]'s folder, unless that generation was superseded.
     *
     * The generation check is the last thing that happens before the serialisation starts, so a
     * cache file can only be written by the generation that owns the library right now. The write
     * itself runs on [libraryCacheWriteLock] instead of [libraryCommitLock], so a slower disk can
     * never make the main thread wait for it.
     */
    private fun saveCacheIfCurrent(
        appContext: Context,
        folderUri: Uri,
        generation: Long,
        tracks: List<TrackData>
    ) {
        synchronized(libraryCacheWriteLock) {
            if (!isCurrentLibraryGeneration(generation)) return
            saveCache(appContext, folderUri, tracks)
        }
    }
    // Reference count so a cancelled scan's finally block cannot clear the indicator of a newer
    // scan that is still running.
    private val activeScanCount = AtomicInteger(0)
    private var validateJob: Job? = null

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying

    private val _nowPlayingUiState = MutableStateFlow(NowPlayingUiState())
    /** Canonical immutable playback snapshot. Position ticks are intentionally available separately. */
    val nowPlayingUiState: StateFlow<NowPlayingUiState> = _nowPlayingUiState
    /** Snapshot projection for player surfaces that do not render progress; it does not tick at 4 Hz. */
    val nowPlayingContentState: Flow<NowPlayingUiState> = nowPlayingUiState
        .map { it.copy(position = PositionState()) }
        .distinctUntilChanged()
    /** Collect only in the local progress/seek surface, never at the app navigation root. */
    val nowPlayingPosition: Flow<PositionState> = nowPlayingUiState
        .map { it.position }
        .distinctUntilChanged()

    private val _pauseOnBluetoothDisconnect = MutableStateFlow(
        PlaybackSettings.PAUSE_ON_BLUETOOTH_DISCONNECT_DEFAULT
    )
    val pauseOnBluetoothDisconnect: StateFlow<Boolean> = _pauseOnBluetoothDisconnect

    private val _replayGainPreferences = MutableStateFlow(ReplayGainPreferences())
    val replayGainPreferences: StateFlow<ReplayGainPreferences> = _replayGainPreferences

    private val _replayGainCorrection = MutableStateFlow(ReplayGainCorrection.UNKNOWN)
    val replayGainCorrection: StateFlow<ReplayGainCorrection> = _replayGainCorrection

    private val _currentTrackName = MutableStateFlow("未再生")
    val currentTrackName: StateFlow<String> = _currentTrackName

    private val _currentArtist = MutableStateFlow("")
    val currentArtist: StateFlow<String> = _currentArtist

    private val _albumArt = MutableStateFlow<Bitmap?>(null)
    val albumArt: StateFlow<Bitmap?> = _albumArt

    private val _themeColor = MutableStateFlow(android.graphics.Color.parseColor("#121212"))
    val themeColor: StateFlow<Int> = _themeColor

    private val _lyrics = MutableStateFlow<List<Pair<Long, String>>>(emptyList())
    val lyrics: StateFlow<List<Pair<Long, String>>> = _lyrics

    private val _onlineLyrics = MutableStateFlow(OnlineLyricsState())
    /** Lyrics from LRCLIB. Searched only by [searchOnlineLyrics], shown again from app storage. */
    val onlineLyrics: StateFlow<OnlineLyricsState> = _onlineLyrics

    fun showOnlineLyrics(trackUri: String?) {
        onlineLyricsController?.show(trackUri)
    }

    fun searchOnlineLyrics(trackUri: String, query: LyricsQuery) {
        onlineLyricsController?.search(trackUri, query)
    }

    fun removeOnlineLyrics(trackUri: String) {
        onlineLyricsController?.remove(trackUri)
    }

    private val _trackList = MutableStateFlow<List<String>>(emptyList())
    val trackList: StateFlow<List<String>> = _trackList

    /** Changes after a successful full scan so player-side document caches refresh without rescanning. */
    private val _libraryRefreshGeneration = MutableStateFlow(0L)
    val libraryRefreshGeneration: StateFlow<Long> = _libraryRefreshGeneration

    /** Outcome of the last [refreshLibrary] worth telling the user, until the screen consumes it. */
    private val _libraryRefreshResult = MutableStateFlow<LibraryRefreshResult?>(null)
    val libraryRefreshResult: StateFlow<LibraryRefreshResult?> = _libraryRefreshResult
    private var lastLibraryCheckMs: Long? = null
    /** The default queue misses the latest library changes because it was playing at the time. */
    private var defaultQueueOutdated = false
    internal var elapsedRealtimeMs: () -> Long = SystemClock::elapsedRealtime

    /** Projection of the service-owned Media3 queue for queue surfaces; never used as playback state. */
    private val _playbackQueue = MutableStateFlow(PlaybackQueueSnapshot())
    val playbackQueue: StateFlow<PlaybackQueueSnapshot> = _playbackQueue

    private val _artistMap = MutableStateFlow<Map<String, List<TrackData>>>(emptyMap())
    val artistMap: StateFlow<Map<String, List<TrackData>>> = _artistMap

    private val _albumMap = MutableStateFlow<Map<String, List<TrackData>>>(emptyMap())
    val albumMap: StateFlow<Map<String, List<TrackData>>> = _albumMap

    private val _isScanningArtists = MutableStateFlow(false)
    val isScanningArtists: StateFlow<Boolean> = _isScanningArtists
    private val _scanTotal = MutableStateFlow(0)
    val scanTotal: StateFlow<Int> = _scanTotal
    private val _scanCompleted = MutableStateFlow(0)
    val scanCompleted: StateFlow<Int> = _scanCompleted
    private val _scanCurrentFile = MutableStateFlow("")
    val scanCurrentFile: StateFlow<String> = _scanCurrentFile
    private val _scanFailures = MutableStateFlow<List<String>>(emptyList())
    val scanFailures: StateFlow<List<String>> = _scanFailures

    // Tag editing writes back to files through the selected tree URI.
    // Keep this explicit so the UI can explain why editing is unavailable
    // when an older/read-only grant is restored after process death.
    private val _canEditMetadata = MutableStateFlow(false)
    val canEditMetadata: StateFlow<Boolean> = _canEditMetadata
    private val _tagEditFailureCategory = MutableStateFlow<TagEditFailureCategory?>(null)
    val tagEditFailureCategory: StateFlow<TagEditFailureCategory?> = _tagEditFailureCategory

    fun clearTagEditFailure() {
        _tagEditFailureCategory.value = null
    }

    private val _currentPosition = MutableStateFlow(0L)
    val currentPosition: StateFlow<Long> = _currentPosition

    // Null means the player has not resolved the duration yet (Media3 C.TIME_UNSET). The UI
    // renders that as "--:--" instead of a fake 00:00 or a stale value from the previous item.
    private val _duration = MutableStateFlow<Long?>(null)
    val duration: StateFlow<Long?> = _duration

    private val _isShuffleMode = MutableStateFlow(false)
    val isShuffleMode: StateFlow<Boolean> = _isShuffleMode

    private val _repeatMode = MutableStateFlow(Player.REPEAT_MODE_OFF)
    val repeatMode: StateFlow<Int> = _repeatMode

    private val _audioInfo = MutableStateFlow("")
    val audioInfo: StateFlow<String> = _audioInfo

    private val _bluetoothCodecInfo = MutableStateFlow("")
    val bluetoothCodecInfo: StateFlow<String> = _bluetoothCodecInfo

    // ── Audio diagnostics (V1) ──
    // Source / route / capability / measured output are kept in separate fields of
    // PlaybackDiagnostics so a capability can never be presented as a measurement.
    private val _diagnostics = MutableStateFlow(PlaybackDiagnostics())
    val diagnostics: StateFlow<PlaybackDiagnostics> = _diagnostics

    private val _spatialAudioMode = MutableStateFlow(SpatialAudioMode.OFF)
    val spatialAudioMode: StateFlow<SpatialAudioMode> = _spatialAudioMode
    private val _spatialHrtfMixPercent =
        MutableStateFlow(SpatialHrtfMixPercent.DEFAULT_PERCENT)
    val spatialHrtfMixPercent: StateFlow<Int> = _spatialHrtfMixPercent
    private val _isChangingSpatialAudioMode = MutableStateFlow(false)
    val isChangingSpatialAudioMode: StateFlow<Boolean> = _isChangingSpatialAudioMode
    private val _spatialAudioModeError = MutableStateFlow<String?>(null)
    val spatialAudioModeError: StateFlow<String?> = _spatialAudioModeError

    private var audioSourceReader: AudioSourceReader? = null
    private var directPlaybackProbe: DirectPlaybackProbe? = null
    private var audioRouteMonitor: AudioRouteMonitor? = null
    private var diagnosticsJob: Job? = null
    private var positionPersister = PlaybackPositionPersister()

    /** URI whose details are currently displayed, used to skip duplicate extractions. */
    private var detailsUri: Uri? = null
    private var detailsGeneration = 0L

    /** True once [detailsUri] finished loading, so a re-announce can be skipped outright. */
    private var detailsSettled = false

    private var metadataJob: Job? = null
    private var scanJob: Job? = null
    /** Starts what [scanJob] is doing from the beginning. */
    private var restartScanJob: () -> Unit = {}
    /** The scan that a tag edit had to stop, to be started again once the edit is finished. */
    private var scanStoppedByEdit: (() -> Unit)? = null
    private var preloadJob: Job? = null

    private val _isSavingMetadata = MutableStateFlow(false)
    val isSavingMetadata: StateFlow<Boolean> = _isSavingMetadata
    private val isSavingMetadataGuard = AtomicBoolean(false)
    /**
     * True until the saved position, shuffle and repeat were applied to the player, or the service
     * turned out to have a queue whose state wins. Until then the player reports its defaults,
     * which must not be saved over the values still waiting to be restored.
     */
    private var shouldRestorePlaybackState = true

    // ── Favorites ──
    private val _favorites = MutableStateFlow<Set<String>>(emptySet())
    val favorites: StateFlow<Set<String>> = _favorites

    // ── Playlists ──
    private val _playlists = MutableStateFlow<List<Playlist>>(emptyList())
    val playlists: StateFlow<List<Playlist>> = _playlists

    // ── Sleep Timer ──
    val sleepTimerMinutes: StateFlow<Int> = SleepTimer.minutes
    private val initializationGate = ViewModelInitializationGate()

    // ── Recommendations ──
    private val _recommendations = MutableStateFlow<List<RecommendedTrack>>(emptyList())
    val recommendations: StateFlow<List<RecommendedTrack>> = _recommendations

    private val _isLoadingRecommendations = MutableStateFlow(false)
    val isLoadingRecommendations: StateFlow<Boolean> = _isLoadingRecommendations

    private val _recommendationError = MutableStateFlow<String?>(null)
    val recommendationError: StateFlow<String?> = _recommendationError

    private val _lastRecommendationUpdate = MutableStateFlow(0L)
    val lastRecommendationUpdate: StateFlow<Long> = _lastRecommendationUpdate

    // ── Cache ──
    private val _cacheSize = MutableStateFlow(0L)
    val cacheSize: StateFlow<Long> = _cacheSize

    val currentLyrics: StateFlow<String> = combine(currentPosition, lyrics) { position, lyricList ->
        if (lyricList.isEmpty()) return@combine ""
        val timedLyrics = lyricList.filter { it.first >= 0L }
        if (timedLyrics.isEmpty()) {
            lyricList.joinToString("\n") { it.second }
        } else {
            timedLyrics.lastOrNull { it.first <= position }?.second ?: ""
        }
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = ""
    )

    fun initController(context: Context) {
        if (!initializationGate.begin()) return
        // The ViewModel can outlive an Activity after configuration changes. Resources it owns
        // must keep the application context rather than retaining the Activity.
        val appContext = context.applicationContext
        sharedPreferences = appContext.getSharedPreferences(
            PlaybackSettings.PREFERENCES_NAME,
            Context.MODE_PRIVATE
        )
        _pauseOnBluetoothDisconnect.value = sharedPreferences?.getBoolean(
            PlaybackSettings.PAUSE_ON_BLUETOOTH_DISCONNECT_KEY,
            PlaybackSettings.PAUSE_ON_BLUETOOTH_DISCONNECT_DEFAULT
        ) ?: PlaybackSettings.PAUSE_ON_BLUETOOTH_DISCONNECT_DEFAULT
        sharedPreferences?.let { _replayGainPreferences.value = PlaybackSettings.readReplayGainPreferences(it) }
        _spatialAudioMode.value = SpatialAudioMode.fromWireValue(
            sharedPreferences?.getString(SpatialAudioMode.PREFERENCE_KEY, null)
        )
        _spatialHrtfMixPercent.value = sharedPreferences
            ?.getInt(
                SpatialAudioMode.PREFERENCE_KEY_HRTF_MIX_PERCENT,
                SpatialHrtfMixPercent.DEFAULT_PERCENT
            )
            ?.takeIf(SpatialHrtfMixPercent::isValidPercent)
            ?: SpatialHrtfMixPercent.DEFAULT_PERCENT
        userLibraryController = UserLibraryController(appContext)
        recommendationController = RecommendationController(appContext)
        // Built on the first search, so that starting the app does not pay for it.
        val lrclib by lazy { LrclibClient() }
        onlineLyricsController = OnlineLyricsController(
            scope = viewModelScope,
            state = _onlineLyrics,
            store = OnlineLyricsStore { File(appContext.noBackupFilesDir, "online-lyrics") },
            find = { lrclib.search(it) }
        )
        metadataExtractor = TrackMetadataExtractor(appContext)
        tagEditor = TagEditor()
        audioSourceReader = AudioSourceReader(appContext)
        directPlaybackProbe = DirectPlaybackProbe(appContext)
        audioRouteMonitor = AudioRouteMonitor(appContext)
        // Follow connect/disconnect events so plugging in a DAC or a headset mid-track updates
        // the route immediately instead of leaving the previous track's route on screen.
        audioRouteMonitor?.startObserving { onRouteChanged() }
        positionPersister = PlaybackPositionPersister()
        observeMeasuredOutput()
        observeServiceRecordedPlays()
        libraryScanner = LibraryScanner(metadataExtractor)
        _favorites.value = userLibraryController?.getFavorites() ?: emptySet()
        _playlists.value = userLibraryController?.getPlaylists() ?: emptyList()

        sharedPreferences?.getString("last_uri", null)?.let { folderUriString ->
            _canEditMetadata.value = hasPersistedWritePermission(appContext, Uri.parse(folderUriString))
        }

        preloadJob = viewModelScope.launch(Dispatchers.IO) {
            val lastUriStr = sharedPreferences?.getString("last_uri", null)
            val lastUri = lastUriStr?.let { Uri.parse(it) }
            val cached = try {
                scanner().loadCacheSnapshot(appContext)
            } catch (e: Exception) {
                null
            }
            currentCacheSnapshot = cached
            _preloadedCache.complete(cached)
        }

        viewModelScope.launch(Dispatchers.IO) {
            val size = userLibraryController?.getCacheDirSize() ?: 0L
            withContext(Dispatchers.Main) { _cacheSize.value = size }
        }

        playbackController = PlaybackController(
            scope = viewModelScope,
            onPlayingChanged = { isPlaying ->
                applyPlaybackPlayingState(isPlaying)
                if (!isPlaying) persistPlaybackPosition()
            },
            onMetadataChanged = { metadata, uri ->
                // Flush before the item changes so a transition cannot lose the last position.
                persistPlaybackPosition()
                _currentTrackName.value = metadata.title?.toString() ?: "不明"
                _currentArtist.value = metadata.artist?.toString() ?: "不明なアーティスト"
                updateTrackDetails(appContext, uri)
            },
            onTracksChanged = { _, uri ->
                persistPlaybackPosition()
                updateTrackDetails(appContext, uri)
            },
            onShuffleChanged = ::handleShuffleModeChanged,
            onRepeatChanged = ::handleRepeatModeChanged,
            onProgress = { position, duration ->
                // The position is meaningful even while the duration is still unknown (READY or
                // paused); publish both so the time display never waits for playback to start.
                applyPlaybackProgress(position, duration)
                if (position > 0L) {
                    // UI updates stay at the 250 ms poll rate; only the persister decides
                    // whether this tick is worth a disk write.
                    positionPersister.onProgress(playbackController?.currentUri()?.toString(), position)
                        ?.let { checkpoint ->
                            sharedPreferences?.edit()
                                ?.putString("playback_uri", checkpoint.uri)
                                ?.putLong("playback_position", checkpoint.positionMs)
                                ?.apply()
                        }
                }
            },
            onPlaybackIdle = { onPlaybackIdle() },
            onCurrentMediaItemChanged = { item, transitioned, metadata ->
                handleCurrentMediaItemChanged(appContext, item, transitioned, metadata)
            },
            onPlaybackStateChanged = { playbackState, hasPlayerError ->
                applyPlaybackState(if (hasPlayerError) PlaybackState.ERROR else playbackStateOf(playbackState))
            },
            onPlaybackError = {
                applyPlaybackState(PlaybackState.ERROR)
            },
            onSeekabilityChanged = { seekable ->
                applyPlaybackSeekability(seekable)
            },
            onSessionConnectionChanged = { connection, generation ->
                updateSessionConnection(connection, generation)
                if (connection != SessionConnectionState.CONNECTED) {
                    _playbackQueue.value = PlaybackQueueSnapshot()
                }
            },
            onAuthoritativeSnapshot = { mediaController, generation ->
                resynchronizeNowPlayingState(mediaController, generation, appContext)
            },
            onQueueChanged = { snapshot ->
                _playbackQueue.value = snapshot
            }
        )
        playbackController?.initialize(
            context = appContext,
            onReady = { readyController ->
                controller = readyController
                playbackController?.syncState {
                    _currentTrackName.value = "未再生"
                    _currentArtist.value = ""
                    _currentPosition.value = 0L
                    invalidatePlaybackDuration()
                    updateTrackDetails(appContext, null)
                    clearNowPlayingTrack(advanceGeneration = false)
                }
                val lastUriStr = sharedPreferences?.getString("last_uri", null)
                if (lastUriStr != null) {
                    // Startup restore: show the cached library immediately, then validate.
                    restoreStartupLibrary(appContext, Uri.parse(lastUriStr))
                } else {
                    // No folder has ever been selected; nothing to scan or restore.
                    _startupState.value = StartupState.Ready
                    _isReady.value = true
                }
            },
            onFailure = {
                // The player is unavailable, so the user only sees local library state.
                _startupState.value = StartupState.Error("プレイヤーに接続できませんでした", false)
                _isReady.value = true
            }
        )
    }

    fun setPauseOnBluetoothDisconnect(enabled: Boolean) {
        _pauseOnBluetoothDisconnect.value = enabled
        sharedPreferences?.edit()
            ?.putBoolean(PlaybackSettings.PAUSE_ON_BLUETOOTH_DISCONNECT_KEY, enabled)
            ?.apply()
    }

    internal fun updateSessionConnection(state: SessionConnectionState, generation: Long) {
        val current = _nowPlayingUiState.value
        if (generation < current.controllerGeneration) return
        if (current.session == state && current.controllerGeneration == generation) return
        if (state == SessionConnectionState.RECONNECTING && current.session != SessionConnectionState.RECONNECTING) {
            // A transition may have happened while the old controller was unavailable. Advance
            // the stamp now, so work started for a pre-disconnect A can never match reconnected A.
            detailsGeneration++
            metadataJob?.cancel()
            metadataJob = null
            diagnosticsJob?.cancel()
            diagnosticsJob = null
            detailsUri = null
            detailsSettled = false
            // The service may come back empty with default modes; the next snapshot decides.
            shouldRestorePlaybackState = true
        }
        val transitionGeneration = current.transitionGeneration +
            if (state == SessionConnectionState.RECONNECTING && current.session != SessionConnectionState.RECONNECTING) 1L else 0L
        _nowPlayingUiState.value = current.copy(
            session = state,
            controllerGeneration = generation,
            transitionGeneration = transitionGeneration
        )
    }

    internal fun applyPlaybackPlayingState(isPlaying: Boolean) {
        _isPlaying.value = isPlaying
        _nowPlayingUiState.value = _nowPlayingUiState.value.copy(isPlaying = isPlaying)
    }

    internal fun applyPlaybackState(playbackState: PlaybackState) {
        _nowPlayingUiState.value = _nowPlayingUiState.value.copy(playbackState = playbackState)
    }

    internal fun applyShuffleRepeatState(
        shuffleEnabled: Boolean? = null,
        repeatMode: Int? = null
    ) {
        val current = _nowPlayingUiState.value
        _nowPlayingUiState.value = current.copy(
            shuffleEnabled = shuffleEnabled ?: current.shuffleEnabled,
            repeatMode = repeatMode ?: current.repeatMode
        )
    }

    internal fun handleShuffleModeChanged(enabled: Boolean) {
        _isShuffleMode.value = enabled
        applyShuffleRepeatState(shuffleEnabled = enabled)
        if (!shouldRestorePlaybackState) saveShuffleMode(enabled)
    }

    internal fun handleRepeatModeChanged(mode: Int) {
        _repeatMode.value = mode
        applyShuffleRepeatState(repeatMode = mode)
        if (!shouldRestorePlaybackState) saveRepeatMode(mode)
    }

    private fun saveShuffleMode(enabled: Boolean) {
        sharedPreferences?.edit()?.putBoolean("shuffle", enabled)?.apply()
    }

    private fun saveRepeatMode(mode: Int) {
        sharedPreferences?.edit()?.putInt("repeat", mode)?.apply()
    }

    internal fun resynchronizeNowPlayingState(
        mediaController: MediaController,
        controllerGeneration: Long,
        context: Context? = null
    ) {
        val previous = _nowPlayingUiState.value
        if (controllerGeneration < previous.controllerGeneration) return
        if (mediaController.mediaItemCount > 0) shouldRestorePlaybackState = false
        val item = mediaController.currentMediaItem
        val uri = item?.localConfiguration?.uri
        val identity = if (item != null && uri != null) TrackIdentity(item.mediaId, uri) else null
        val sameTrack = identity != null && identity == previous.current?.identity
        val reconnecting = previous.session == SessionConnectionState.RECONNECTING
        val transitionGeneration = previous.transitionGeneration +
            if (identity != previous.current?.identity) 1L else 0L
        if (identity != previous.current?.identity) clearTrackBoundDetails()
        val duration = if (identity != null) {
            mediaController.duration.takeIf { it >= 0L }
                ?: previous.position.durationMs.takeIf { sameTrack }
        } else null
        val metadata = mediaController.mediaMetadata
        val track = if (identity != null) {
            val oldTrack = previous.current?.takeIf { sameTrack }
            CurrentTrack(
                identity = identity,
                title = metadata.title?.toString(),
                artist = metadata.artist?.toString(),
                album = metadata.albumTitle?.toString(),
                artwork = metadata.artworkUri?.let {
                    ArtworkState.Available(it, transitionGeneration)
                } ?: oldTrack?.artwork ?: ArtworkState.Loading
            )
        } else null

        _nowPlayingUiState.value = previous.copy(
            current = track,
            transitionGeneration = transitionGeneration,
            playbackState = if (mediaController.playerError != null) PlaybackState.ERROR
                else playbackStateOf(mediaController.playbackState),
            isPlaying = mediaController.isPlaying,
            position = PositionState(
                positionMs = if (identity == null) 0L else mediaController.currentPosition.coerceAtLeast(0L),
                durationMs = duration,
                isSeekable = identity != null && mediaController.isCurrentMediaItemSeekable
            ),
            shuffleEnabled = mediaController.shuffleModeEnabled,
            repeatMode = mediaController.repeatMode,
            session = SessionConnectionState.CONNECTED,
            controllerGeneration = controllerGeneration
        )
        _isPlaying.value = mediaController.isPlaying
        _currentPosition.value = mediaController.currentPosition.coerceAtLeast(0L)
        _duration.value = duration
        _isShuffleMode.value = mediaController.shuffleModeEnabled
        _repeatMode.value = mediaController.repeatMode
        if (reconnecting && identity != null && identity == previous.current?.identity) {
            context?.let { updateTrackDetails(it, uri) }
        }
        _currentTrackName.value = track?.title?.takeIf { it.isNotBlank() }
            ?: if (track == null) "未再生" else "不明"
        _currentArtist.value = track?.artist?.takeIf { it.isNotBlank() } ?: ""
    }

    internal fun handleCurrentMediaItemChanged(
        context: Context,
        item: MediaItem?,
        transitioned: Boolean,
        notifiedMetadata: androidx.media3.common.MediaMetadata?
    ) {
        val uri = item?.localConfiguration?.uri
        if (item == null || uri == null) {
            val current = _nowPlayingUiState.value
            if (transitioned || current.current != null) {
                clearTrackBoundDetails()
                clearNowPlayingTrack(advanceGeneration = true)
                _currentTrackName.value = "未再生"
                _currentArtist.value = ""
                _currentPosition.value = 0L
                invalidatePlaybackDuration()
                updateTrackDetails(context, null)
            }
            return
        }

        // Media3's callback metadata is authoritative for this notification and may be newer
        // than the MediaItem's originally attached metadata.
        val metadata = notifiedMetadata ?: item.mediaMetadata
        val identity = TrackIdentity(item.mediaId, uri)
        val current = _nowPlayingUiState.value
        if (transitioned || current.current?.identity != identity) {
            handlePlaybackMediaItemTransition(
                context = context,
                metadata = metadata,
                uri = uri,
                mediaId = item.mediaId,
                artworkUri = metadata.artworkUri,
                album = metadata.albumTitle?.toString()
            )
        } else {
            val track = current.current ?: return
            _currentTrackName.value = metadata.title?.toString()?.takeIf { it.isNotBlank() } ?: "不明"
            _currentArtist.value = metadata.artist?.toString()?.takeIf { it.isNotBlank() } ?: "不明なアーティスト"
            val cachedArtwork = track.artwork as? ArtworkState.Available
            val shouldReloadArtwork = metadata.artworkUri == null &&
                cachedArtwork?.source != ArtworkState.Available.Source.TRACK_CACHE &&
                track.artwork != ArtworkState.Unavailable
            val artwork = metadata.artworkUri?.let {
                ArtworkState.Available(it, current.transitionGeneration)
            } ?: cachedArtwork?.takeIf { it.source == ArtworkState.Available.Source.TRACK_CACHE }
                ?: if (track.artwork == ArtworkState.Unavailable) ArtworkState.Unavailable
                else ArtworkState.Loading
            _nowPlayingUiState.value = current.copy(
                current = track.copy(
                    title = metadata.title?.toString(),
                    artist = metadata.artist?.toString(),
                    album = metadata.albumTitle?.toString(),
                    artwork = artwork
                )
            )
            if (metadata.artworkUri == null) updateTrackDetails(context, uri, forceReload = shouldReloadArtwork)
        }
    }

    private fun clearNowPlayingTrack(advanceGeneration: Boolean) {
        val current = _nowPlayingUiState.value
        _nowPlayingUiState.value = current.copy(
            current = null,
            transitionGeneration = current.transitionGeneration + if (advanceGeneration) 1L else 0L,
            position = PositionState()
        )
    }

    /**
     * What the playback service measured, without anything about a particular file. The output path
     * outlives a track change, and the bus only reports changes, so these values must be kept.
     */
    private fun measuredDiagnostics() = PlaybackDiagnostics(
        renderer = PlaybackDiagnosticsBus.renderer.value,
        actualOutput = PlaybackDiagnosticsBus.actualOutput.value,
        spatial = PlaybackDiagnosticsBus.spatial.value,
        media3AudioSink = PlaybackDiagnosticsBus.media3AudioSink.value
    )

    /** Clears all previous-item payloads before publishing a different identity. */
    private fun clearTrackBoundDetails() {
        detailsGeneration++
        metadataJob?.cancel()
        metadataJob = null
        diagnosticsJob?.cancel()
        diagnosticsJob = null
        _albumArt.value = null
        _themeColor.value = android.graphics.Color.parseColor("#121212")
        _lyrics.value = emptyList()
        _audioInfo.value = ""
        _bluetoothCodecInfo.value = ""
        _diagnostics.value = measuredDiagnostics()
        _replayGainCorrection.value = ReplayGainCorrection.UNKNOWN
        detailsUri = null
        detailsSettled = false
    }

    private fun updateTrackDetails(context: Context, uri: Uri?, forceReload: Boolean = false) {
        if (uri == null) {
            detailsGeneration++
            metadataJob?.cancel()
            metadataJob = null
            diagnosticsJob?.cancel()
            diagnosticsJob = null
            _albumArt.value = null
            _themeColor.value = android.graphics.Color.parseColor("#121212")
            _lyrics.value = emptyList()
            _audioInfo.value = ""
            _bluetoothCodecInfo.value = ""
            _diagnostics.value = measuredDiagnostics()
            _replayGainCorrection.value = ReplayGainCorrection.UNKNOWN
            detailsUri = null
            detailsSettled = false
            return
        }

        // onMediaMetadataChanged and onTracksChanged both fire for a single track change, and
        // onTracksChanged can fire more than once. Re-reading the file each time cancelled
        // and restarted the extraction, so skip while this track is already current or in
        // flight. A failed load leaves the state unsettled so a later re-announce retries.
        if (!forceReload && uri == detailsUri && (detailsSettled || metadataJob?.isActive == true)) return
        detailsUri = uri
        val requestGeneration = ++detailsGeneration
        detailsSettled = false
        metadataJob?.cancel()
        metadataJob = null
        diagnosticsJob?.cancel()
        diagnosticsJob = null
        _albumArt.value = null
        _themeColor.value = android.graphics.Color.parseColor("#121212")
        _lyrics.value = emptyList()
        _audioInfo.value = ""
        _bluetoothCodecInfo.value = ""
        _diagnostics.value = measuredDiagnostics()
        _replayGainCorrection.value = ReplayGainCorrection.UNKNOWN

        val artworkIdentity = _nowPlayingUiState.value.current?.identity
        val artworkTransitionGeneration = _nowPlayingUiState.value.transitionGeneration
        if (forceReload || _nowPlayingUiState.value.current?.artwork == ArtworkState.Loading) {
            setArtworkState(artworkIdentity, artworkTransitionGeneration, ArtworkState.Loading)
        }

        val extractor = metadataExtractor ?: run {
            setArtworkState(
                artworkIdentity,
                artworkTransitionGeneration,
                _nowPlayingUiState.value.current?.artwork as? ArtworkState.Available
                    ?: ArtworkState.Unavailable
            )
            return
        }
        val cachedMetadata = extractor.getCachedMetadata(uri)
        if (cachedMetadata != null) {
            _albumArt.value = cachedMetadata.albumArt
            _themeColor.value = cachedMetadata.themeColor
            _lyrics.value = cachedMetadata.lyrics
            _audioInfo.value = cachedMetadata.audioInfo
            _bluetoothCodecInfo.value = cachedMetadata.bluetoothCodecInfo
            detailsSettled = true
            setArtworkState(
                artworkIdentity,
                artworkTransitionGeneration,
                cachedMetadata.albumArt?.let {
                    ArtworkState.Available(uri, detailsGeneration, ArtworkState.Available.Source.TRACK_CACHE)
                }
                    ?: (_nowPlayingUiState.value.current?.artwork as? ArtworkState.Available)
                    ?: ArtworkState.Unavailable
            )
        } else {
            metadataJob = viewModelScope.launch(Dispatchers.IO) {
                val metadata = try {
                    extractor.extractMetadata(uri)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                withContext(Dispatchers.Main) {
                    // A track can return to the same URI while an older read is still unwinding.
                    // Match both the URI and request generation before publishing its result.
                    if (detailsUri == uri && detailsGeneration == requestGeneration &&
                        _nowPlayingUiState.value.current?.identity == artworkIdentity &&
                        _nowPlayingUiState.value.transitionGeneration == artworkTransitionGeneration
                    ) {
                        if (metadata == null) {
                            setArtworkState(
                                artworkIdentity,
                                artworkTransitionGeneration,
                                _nowPlayingUiState.value.current?.artwork as? ArtworkState.Available
                                    ?: ArtworkState.Unavailable
                            )
                            return@withContext
                        }
                        _albumArt.value = metadata.albumArt
                        _themeColor.value = metadata.themeColor
                        _lyrics.value = metadata.lyrics
                        _audioInfo.value = metadata.audioInfo
                        _bluetoothCodecInfo.value = metadata.bluetoothCodecInfo
                        detailsSettled = true
                        setArtworkState(
                            artworkIdentity,
                            artworkTransitionGeneration,
                            metadata.albumArt?.let {
                                ArtworkState.Available(uri, requestGeneration, ArtworkState.Available.Source.TRACK_CACHE)
                            }
                                ?: (_nowPlayingUiState.value.current?.artwork as? ArtworkState.Available)
                                ?: ArtworkState.Unavailable
                        )
                    }
                }
            }
        }

        refreshDiagnostics(
            uri,
            requestGeneration,
            artworkIdentity,
            artworkTransitionGeneration
        )
    }

    internal fun setArtworkState(
        identity: TrackIdentity?,
        transitionGeneration: Long,
        artwork: ArtworkState
    ) {
        val state = _nowPlayingUiState.value
        val current = state.current ?: return
        if (identity == null || current.identity != identity ||
            state.transitionGeneration != transitionGeneration
        ) return
        _nowPlayingUiState.value = state.copy(current = current.copy(artwork = artwork))
    }

    /**
     * Refreshes route and direct-playback capability for the current item.
     *
     * The measured decoder/output figures are not written here: those are owned by
     * `PlaybackDiagnosticsBus` and arrive from the playback service, so a capability refresh
     * can never overwrite a measurement.
     */
    private fun refreshDiagnostics(
        uri: Uri,
        requestGeneration: Long,
        trackIdentity: TrackIdentity?,
        transitionGeneration: Long
    ) {
        val probe = directPlaybackProbe
        val monitor = audioRouteMonitor
        val reader = audioSourceReader
        val extension = metadataExtractor?.fileExtensionCache?.get(uri)
        val container = extension?.let { ext ->
            when (ext) {
                "flac" -> "FLAC"
                "wav" -> "WAV"
                "m4a" -> "ALAC/AAC"
                "mp3" -> "MP3"
                else -> ext.uppercase()
            }
        }

        diagnosticsJob = viewModelScope.launch(Dispatchers.IO) {
            val source = if (reader != null) {
                reader.read(uri, container)
            } else {
                SourceAudioInfo(container, null, null, null)
            }
            val route = monitor?.currentRoute()
            // No defaults: an unknown rate or channel count means the probe cannot be asked
            // a meaningful question, so the capability stays unknown rather than assuming
            // 48 kHz stereo and reporting "Direct supported" for a format nobody played.
            val capability = probe?.probe(source.sampleRateHz, source.channelCount)
                ?: com.flactify.audio.DirectPlaybackCapability.unknown("probe を初期化できていません")
            val replayGainTags = currentCacheSnapshot?.tracks
                ?.firstOrNull { it.uri == uri }
                ?.replayGainTags
                ?: ReplayGainTags.UNKNOWN
            val replayGain = ReplayGainCalculator.calculate(
                replayGainTags,
                _replayGainPreferences.value,
                ReplayGainTagReader.supportsExtension(extension)
            )
            withContext(Dispatchers.Main) {
                if (detailsUri != uri || detailsGeneration != requestGeneration ||
                    _nowPlayingUiState.value.current?.identity != trackIdentity ||
                    _nowPlayingUiState.value.transitionGeneration != transitionGeneration
                ) return@withContext
                _diagnostics.value = _diagnostics.value.copy(
                    source = source,
                    route = route,
                    capabilities = capability,
                    replayGain = replayGain
                )
                _replayGainCorrection.value = replayGain
            }
        }
    }

    fun setReplayGainEnabled(enabled: Boolean) = updateReplayGainPreferences {
        copy(enabled = enabled)
    }

    fun setReplayGainSelection(selection: ReplayGainSelection) = updateReplayGainPreferences {
        copy(selection = selection)
    }

    fun setReplayGainPreampDb(preampDb: Double) = updateReplayGainPreferences {
        copy(preampDb = preampDb.coerceIn(-12.0, 12.0))
    }

    fun setReplayGainPreventClipping(prevent: Boolean) = updateReplayGainPreferences {
        copy(preventClipping = prevent)
    }

    private fun updateReplayGainPreferences(update: ReplayGainPreferences.() -> ReplayGainPreferences) {
        val next = _replayGainPreferences.value.update()
        _replayGainPreferences.value = next
        sharedPreferences?.edit()
            ?.putBoolean(PlaybackSettings.REPLAY_GAIN_ENABLED_KEY, next.enabled)
            ?.putString(PlaybackSettings.REPLAY_GAIN_SELECTION_KEY, next.selection.name)
            ?.putFloat(PlaybackSettings.REPLAY_GAIN_PREAMP_DB_KEY, next.preampDb.toFloat())
            ?.putBoolean(PlaybackSettings.REPLAY_GAIN_PREVENT_CLIPPING_KEY, next.preventClipping)
            ?.apply()
        val uri = detailsUri
        if (uri != null) {
            val tags = currentCacheSnapshot?.tracks?.firstOrNull { it.uri == uri }?.replayGainTags
                ?: ReplayGainTags.UNKNOWN
            _replayGainCorrection.value = ReplayGainCalculator.calculate(
                tags,
                next,
                ReplayGainTagReader.supportsExtension(metadataExtractor?.fileExtensionCache?.get(uri))
            )
            _diagnostics.value = _diagnostics.value.copy(replayGain = _replayGainCorrection.value)
        }
    }

    /**
     * Re-reads only the route and direct capability.
     *
     * Split from [refreshDiagnostics] because a device change says nothing new about the file:
     * re-running the metadata and STREAMINFO reads on every plug event would be wasted I/O.
     */
    private fun onRouteChanged() {
        val uri = detailsUri ?: return
        val requestGeneration = detailsGeneration
        val trackIdentity = _nowPlayingUiState.value.current?.identity
        val transitionGeneration = _nowPlayingUiState.value.transitionGeneration
        val monitor = audioRouteMonitor ?: return
        val probe = directPlaybackProbe
        val source = _diagnostics.value.source
        diagnosticsJob?.cancel()
        diagnosticsJob = viewModelScope.launch(Dispatchers.IO) {
            val route = monitor.currentRoute()
            val capability = probe?.probe(source.sampleRateHz, source.channelCount)
                ?: com.flactify.audio.DirectPlaybackCapability.unknown("probe を初期化できていません")
            withContext(Dispatchers.Main) {
                // Do not resurrect a route for a track or request the user has already left.
                if (detailsUri != uri || detailsGeneration != requestGeneration ||
                    _nowPlayingUiState.value.current?.identity != trackIdentity ||
                    _nowPlayingUiState.value.transitionGeneration != transitionGeneration
                ) return@withContext
                _diagnostics.value = _diagnostics.value.copy(route = route, capabilities = capability)
            }
        }
    }

    /** Forces a position write if one is outstanding. Safe to call from any state. */
    private fun persistPlaybackPosition() {
        val checkpoint = positionPersister.flush() ?: return
        sharedPreferences?.edit()
            ?.putString("playback_uri", checkpoint.uri)
            ?.putLong("playback_position", checkpoint.positionMs)
            ?.apply()
    }

    /**
     * Merges the playback service's measurements into [diagnostics].
     *
     * Kept in one place so the measured renderer/output fields are written only from measured
     * data. Capability refreshes in [refreshDiagnostics] never touch them, and so cannot
     * overwrite a real observation with a prediction.
     */
    private fun observeMeasuredOutput() {
        viewModelScope.launch {
            combine(
                PlaybackDiagnosticsBus.renderer,
                PlaybackDiagnosticsBus.actualOutput,
                PlaybackDiagnosticsBus.spatial,
                PlaybackDiagnosticsBus.media3AudioSink
            ) { renderer, output, spatial, media3AudioSink ->
                _diagnostics.value.copy(
                    renderer = renderer,
                    actualOutput = output,
                    spatial = spatial,
                    media3AudioSink = media3AudioSink
                )
            }.collect { diagnostics ->
                _diagnostics.value = diagnostics
            }
        }
    }


    // 🏎💨 フォルダ切り替え（ユーザー操作）。正式なライブラリはこのスキャンが成功して初めて切り替わる。
    fun loadDirectory(context: Context, uri: Uri) {
        // A new folder intention supersedes any in-flight folder switch or startup validation.
        validateJob?.cancel()
        validateJob = null
        scanJob?.cancel()
        val generation = nextLibraryGeneration()
        // Kept until the next scan, so it must not hold the Activity that asked for this one.
        val appContext = context.applicationContext
        restartScanJob = {
            // Once songs of the new folder are shown the switch has happened. Switching again would
            // replace a queue that the user may have started since.
            if (sharedPreferences?.getString("last_uri", null) == uri.toString()) {
                startLibraryRefresh(appContext, userInitiated = false)
            } else {
                loadDirectory(appContext, uri)
            }
        }
        scanJob = viewModelScope.launch {
            performDirectoryLoad(appContext, uri, generation)
        }
    }

    /** Forces metadata and format validation for every document in the currently selected tree. */
    fun fullRescanCurrentLibrary(context: Context) {
        val uri = sharedPreferences?.getString("last_uri", null)?.let(Uri::parse) ?: return
        validateJob?.cancel()
        validateJob = null
        scanJob?.cancel()
        val generation = nextLibraryGeneration()
        val appContext = context.applicationContext
        restartScanJob = { fullRescanCurrentLibrary(appContext) }
        scanJob = viewModelScope.launch {
            if (!beginScanForGeneration(generation)) return@launch
            try {
                val previousTracks = (currentCacheSnapshot ?: _preloadedCache.await())
                    ?.takeIf { LibraryScanner.ownsFolder(it, uri) }
                    ?.tracks
                    .orEmpty()
                if (libraryGeneration.get() != generation) return@launch
                val result = scanner().fullRescan(
                    appContext,
                    uri,
                    onProgress = { progress -> applyScanProgress(progress, uri, generation) },
                    shouldPersist = { isCurrentLibraryGeneration(generation) },
                    persistIfCurrent = { tracksToSave ->
                        saveCacheIfCurrent(appContext, uri, generation, tracksToSave)
                    },
                    previousTracks = previousTracks
                )
                if (libraryGeneration.get() != generation) return@launch
                if (!result.hasUsableLibrary) {
                    synchronized(libraryCommitLock) {
                        if (libraryGeneration.get() == generation) {
                            _scanFailures.value = result.failedFiles.ifEmpty {
                                listOfNotNull(result.failure?.message ?: "フォルダを読み取れませんでした")
                            }
                        }
                    }
                    return@launch
                }
                val tracks = result.tracks
                val groups = withContext(Dispatchers.Default) { LibraryGrouping.group(tracks) }
                withContext(Dispatchers.Main) {
                    synchronized(libraryCommitLock) {
                        if (libraryGeneration.get() == generation) {
                            publishLibraryGroups(groups)
                            currentCacheSnapshot = LibraryCacheSnapshot(uri, tracks)
                            _preloadedCache.complete(currentCacheSnapshot)
                            _scanFailures.value = result.failedFiles
                            _isReady.value = true
                            _libraryRefreshGeneration.value += 1L
                        }
                    }
                }
            } finally {
                endScanIndicator()
            }
        }
    }

    /**
     * The folder-switch body, extracted so it can be driven deterministically from tests without a
     * leaked [viewModelScope] coroutine (which leaves an active SupervisorJob that [runTest] waits
     * on). [loadDirectory] is a thin launcher around this.
     */
    internal suspend fun performDirectoryLoad(appContext: Context, uri: Uri) {
        performDirectoryLoad(appContext, uri, nextLibraryGeneration())
    }

    private suspend fun performDirectoryLoad(appContext: Context, uri: Uri, generation: Long) {
        if (!beginScanForGeneration(generation)) return
        var adopted = false
        try {
            // Requesting a persistable grant is not a folder switch. Keep the previous
            // library, queue, URI and edit capability until the requested tree scans. The grant
            // itself is a synchronous ContentResolver call, so it is taken outside the generation
            // lock: the generation guard stays, but a slow provider can no longer make the UI
            // thread wait for it.
            if (libraryGeneration.get() != generation) return
            persistFolderPermission(appContext, uri)
            val cachedSnapshot = currentCacheSnapshot ?: _preloadedCache.await()
            if (libraryGeneration.get() != generation) return
            val cachedTracks = cachedSnapshot
                ?.takeIf { LibraryScanner.ownsFolder(it, uri) }
                ?.tracks
                .orEmpty()
            val result = scanner().scan(
                appContext, uri, cachedTracks,
                onProgress = { progress ->
                    applyScanProgress(progress, uri, generation) { checkpoint ->
                        // Songs of the new folder are on screen and in the cache now, so the switch
                        // is real: remember it, or an interrupted import would start from scratch.
                        if (!adopted) {
                            adopted = true
                            adoptFolder(uri, generation, checkpoint, cachedTracks.isEmpty())
                        }
                    }
                },
                shouldPersist = { isCurrentLibraryGeneration(generation) },
                persistIfCurrent = { tracksToSave ->
                    saveCacheIfCurrent(appContext, uri, generation, tracksToSave)
                }
            )
            if (libraryGeneration.get() != generation) return
            if (!result.hasUsableLibrary) {
                synchronized(libraryCommitLock) {
                    if (libraryGeneration.get() == generation) {
                        _scanFailures.value = result.failedFiles.ifEmpty {
                            listOfNotNull(result.failure?.message ?: "フォルダを読み取れませんでした")
                        }
                        _isReady.value = true
                    }
                }
                return
            }

            val tracks = result.tracks
            val groups = withContext(Dispatchers.Default) { LibraryGrouping.group(tracks) }
            // The write-permission read is another ContentResolver call: resolve it before the
            // commit so it is a plain value, never part of the critical section.
            val canEdit = hasPersistedWritePermission(appContext, uri)
            withContext(Dispatchers.Main) {
                synchronized(libraryCommitLock) {
                    if (libraryGeneration.get() == generation) {
                        publishLibraryGroups(groups)
                        if (adopted) {
                            updateDefaultQueue(tracks)
                        } else {
                            setupPlayerPlaylist(tracks, forceRandom = cachedTracks.isEmpty())
                        }
                        sharedPreferences?.edit()?.putString("last_uri", uri.toString())?.apply()
                        _canEditMetadata.value = canEdit
                        currentCacheSnapshot = LibraryCacheSnapshot(uri, tracks)
                        _preloadedCache.complete(currentCacheSnapshot)
                        _scanFailures.value = result.failedFiles
                        _isReady.value = true
                        _startupState.value = StartupState.Ready
                        _libraryRefreshGeneration.value += 1L
                    }
                }
            }
        } finally {
            endScanIndicator()
        }
    }

    /**
     * Cache-first startup restore for the persisted folder. Unlike [loadDirectory] this never
     * treats the result as a folder switch: it first shows the cached library so the splash can
     * end, then validates the folder in the background and commits only the validated result.
     *
     * The cached library is only shown when the cache owns the exact folder URI and a read grant
     * for it is still persisted; it is provisional until [StartupState.Ready]. A validation
     * failure keeps whatever provisional library is on screen and surfaces the failure instead of
     * clearing the library the user is looking at.
     */
    private fun restoreStartupLibrary(appContext: Context, uri: Uri) {
        scanJob?.cancel()
        scanJob = null
        validateJob?.cancel()
        val generation = nextLibraryGeneration()
        validateJob = viewModelScope.launch {
            performRestoreStartupLibrary(appContext, uri, generation)
        }
    }

    /**
     * The cache-first startup body, extracted for the same reason as [performDirectoryLoad]: tests
     * drive it directly to avoid a leaked [viewModelScope] coroutine.
     */
    internal suspend fun performRestoreStartupLibrary(appContext: Context, uri: Uri) {
        performRestoreStartupLibrary(appContext, uri, nextLibraryGeneration())
    }

    private suspend fun performRestoreStartupLibrary(appContext: Context, uri: Uri, generation: Long) {
        var restoredProvisional = false
        if (!beginScanForGeneration(generation)) return
        try {
            val cachedSnapshot = currentCacheSnapshot ?: _preloadedCache.await()
            if (libraryGeneration.get() != generation) return
            val cachedTracks = cachedSnapshot
                ?.takeIf { LibraryScanner.ownsFolder(it, uri) }
                ?.tracks
                .orEmpty()
            val canRead = hasPersistedReadPermission(appContext, uri)
            if (libraryGeneration.get() != generation) return

            // The queue below needs each file's format, which the scan has not detected yet. Without
            // it every file would be queued as FLAC, and the validated queue would look different
            // and replace the provisional one, interrupting playback.
            metadataExtractor?.fileExtensionCache?.let { extensions ->
                cachedTracks.forEach { track ->
                    track.formatExtension?.let { extensions.putIfAbsent(track.uri, it) }
                }
            }

            if (cachedTracks.isNotEmpty() && canRead && libraryGeneration.get() == generation) {
                // Provisional restore from cache: show the last library now and keep validating.
                restoredProvisional = true
                val groups = withContext(Dispatchers.Default) { LibraryGrouping.group(cachedTracks) }
                withContext(Dispatchers.Main) {
                    synchronized(libraryCommitLock) {
                        if (libraryGeneration.get() == generation) {
                            publishLibraryGroups(groups)
                            _isReady.value = true
                            _startupState.value = StartupState.CacheRestored(cachedTracks.size)
                            setupStartupPlaylist(cachedTracks, forceRandom = false)
                        }
                    }
                }
            } else if (libraryGeneration.get() == generation) {
                // No usable cache: surface a validating state instead of blocking the splash.
                withContext(Dispatchers.Main) {
                    synchronized(libraryCommitLock) {
                        if (libraryGeneration.get() == generation) {
                            _startupState.value = StartupState.Validating(0)
                        }
                    }
                }
            }

            if (libraryGeneration.get() != generation) return
            persistFolderPermission(appContext, uri)

            val result = scanner().scan(
                appContext, uri, cachedTracks,
                onProgress = { progress -> applyScanProgress(progress, uri, generation) },
                shouldPersist = { isCurrentLibraryGeneration(generation) },
                persistIfCurrent = { tracksToSave ->
                    saveCacheIfCurrent(appContext, uri, generation, tracksToSave)
                }
            )
            if (libraryGeneration.get() != generation) return

            if (!result.hasUsableLibrary) {
                synchronized(libraryCommitLock) {
                    if (libraryGeneration.get() == generation) {
                        val message = result.failure?.message ?: "フォルダを読み取れませんでした"
                        _scanFailures.value = result.failedFiles.ifEmpty { listOfNotNull(message) }
                        _isReady.value = true
                        _startupState.value = StartupState.Error(message, restoredProvisional)
                    }
                }
                return
            }

            val tracks = result.tracks
            val groups = withContext(Dispatchers.Default) { LibraryGrouping.group(tracks) }
            val canEdit = hasPersistedWritePermission(appContext, uri)
            withContext(Dispatchers.Main) {
                synchronized(libraryCommitLock) {
                    if (libraryGeneration.get() == generation) {
                        publishLibraryGroups(groups)
                        setupStartupPlaylist(tracks, forceRandom = cachedTracks.isEmpty())
                        _canEditMetadata.value = canEdit
                        currentCacheSnapshot = LibraryCacheSnapshot(uri, tracks)
                        _preloadedCache.complete(currentCacheSnapshot)
                        _scanFailures.value = result.failedFiles
                        _isReady.value = true
                        _startupState.value = StartupState.Ready
                        _libraryRefreshGeneration.value += 1L
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            synchronized(libraryCommitLock) {
                if (libraryGeneration.get() == generation) {
                    val message = e.message ?: "ライブラリの読み込みに失敗しました"
                    _scanFailures.value = listOfNotNull(message)
                    _isReady.value = true
                    _startupState.value = StartupState.Error(message, restoredProvisional)
                }
            }
        } finally {
            endScanIndicator()
        }
    }

    /**
     * Checks the current folder for added, changed and removed songs, reading only the difference.
     *
     * The process usually survives leaving the app, so startup alone would not notice new files:
     * the screen calls this every time it becomes visible, and the library offers it as a button.
     * It never interrupts playback, a running scan, or a tag edit.
     */
    fun refreshLibrary(context: Context, userInitiated: Boolean = false) {
        // Startup validates the folder itself once the player is connected.
        if (_startupState.value is StartupState.Initializing) return
        if (scanJob?.isActive == true || validateJob?.isActive == true || _isSavingMetadata.value) return
        val lastCheck = lastLibraryCheckMs
        if (!userInitiated && lastCheck != null &&
            elapsedRealtimeMs() - lastCheck < AUTO_REFRESH_INTERVAL_MS
        ) return
        startLibraryRefresh(context, userInitiated)
    }

    private fun startLibraryRefresh(context: Context, userInitiated: Boolean) {
        val uri = sharedPreferences?.getString("last_uri", null)?.let(Uri::parse) ?: return
        val appContext = context.applicationContext
        val generation = nextLibraryGeneration()
        validateJob = viewModelScope.launch {
            performLibraryRefresh(appContext, uri, generation, userInitiated)
        }
    }

    fun consumeLibraryRefreshResult() {
        _libraryRefreshResult.value = null
    }

    private suspend fun performLibraryRefresh(
        appContext: Context,
        uri: Uri,
        generation: Long,
        userInitiated: Boolean
    ) {
        if (!beginScanForGeneration(generation)) return
        try {
            val cachedTracks = (currentCacheSnapshot ?: _preloadedCache.await())
                ?.takeIf { LibraryScanner.ownsFolder(it, uri) }
                ?.tracks
                .orEmpty()
            if (libraryGeneration.get() != generation) return
            val result = scanner().scan(
                appContext, uri, cachedTracks,
                onProgress = { progress -> applyScanProgress(progress, uri, generation) },
                shouldPersist = { isCurrentLibraryGeneration(generation) },
                persistIfCurrent = { tracksToSave ->
                    saveCacheIfCurrent(appContext, uri, generation, tracksToSave)
                }
            )
            if (libraryGeneration.get() != generation) return
            if (!result.hasUsableLibrary) {
                val message = result.failure?.message ?: "フォルダを読み取れませんでした"
                synchronized(libraryCommitLock) {
                    if (libraryGeneration.get() == generation) {
                        _scanFailures.value = result.failedFiles.ifEmpty { listOf(message) }
                        if (userInitiated) _libraryRefreshResult.value = LibraryRefreshResult.Failed
                    }
                }
                return
            }

            val tracks = result.tracks
            val before = cachedTracks.mapTo(HashSet()) { it.uri.toString() }
            val after = tracks.mapTo(HashSet()) { it.uri.toString() }
            val outcome = LibraryRefreshResult.Checked(
                added = after.count { it !in before },
                removed = before.count { it !in after }
            )
            val groups = if (result.changed) {
                withContext(Dispatchers.Default) { LibraryGrouping.group(tracks) }
            } else null
            val canEdit = hasPersistedWritePermission(appContext, uri)
            withContext(Dispatchers.Main) {
                synchronized(libraryCommitLock) {
                    if (libraryGeneration.get() == generation) {
                        if (groups != null) {
                            publishLibraryGroups(groups)
                            currentCacheSnapshot = LibraryCacheSnapshot(uri, tracks)
                            _libraryRefreshGeneration.value += 1L
                        }
                        if (groups != null || defaultQueueOutdated) updateDefaultQueue(tracks)
                        _canEditMetadata.value = canEdit
                        _scanFailures.value = result.failedFiles
                        _isReady.value = true
                        _startupState.value = StartupState.Ready
                        if (userInitiated || outcome.added > 0 || outcome.removed > 0) {
                            _libraryRefreshResult.value = outcome
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            synchronized(libraryCommitLock) {
                if (libraryGeneration.get() == generation) {
                    _scanFailures.value = listOf(e.message ?: "ライブラリの読み込みに失敗しました")
                    if (userInitiated) _libraryRefreshResult.value = LibraryRefreshResult.Failed
                }
            }
        } finally {
            endScanIndicator()
        }
    }

    /**
     * Publishes scan progress of [generation]. A checkpoint also shows the songs read so far, and
     * [onCheckpoint] runs for it while the generation is still current.
     */
    private fun applyScanProgress(
        progress: LibraryScanProgress,
        uri: Uri,
        generation: Long,
        onCheckpoint: (List<TrackData>) -> Unit = {}
    ) {
        val checkpoint = progress.checkpoint
        // Grouping is proportional work: do it on the scanning thread, before taking the lock.
        val groups = checkpoint?.takeIf { isCurrentLibraryGeneration(generation) }?.let(LibraryGrouping::group)
        synchronized(libraryCommitLock) {
            if (libraryGeneration.get() != generation) return
            applyScanProgress(progress)
            if (checkpoint != null && groups != null) {
                publishLibraryGroups(groups)
                currentCacheSnapshot = LibraryCacheSnapshot(uri, checkpoint)
                _isReady.value = true
                onCheckpoint(checkpoint)
            }
        }
    }

    /** Commits a folder switch at its first checkpoint. Called with the generation still current. */
    private fun adoptFolder(
        uri: Uri,
        generation: Long,
        tracks: List<TrackData>,
        forceRandom: Boolean
    ) {
        sharedPreferences?.edit()?.putString("last_uri", uri.toString())?.apply()
        viewModelScope.launch(Dispatchers.Main) {
            if (isCurrentLibraryGeneration(generation)) setupPlayerPlaylist(tracks, forceRandom)
        }
    }

    private fun applyScanProgress(progress: LibraryScanProgress) {
        _scanTotal.value = progress.total
        _scanCompleted.value = progress.completed
        _scanCurrentFile.value = progress.currentFile
        _scanFailures.value = progress.failedFiles
    }

    private fun beginScanIndicator() {
        activeScanCount.incrementAndGet()
        _isScanningArtists.value = true
    }

    private fun beginScanForGeneration(generation: Long): Boolean = synchronized(libraryCommitLock) {
        if (libraryGeneration.get() != generation) {
            false
        } else {
            beginScanIndicator()
            _scanTotal.value = 0
            _scanCompleted.value = 0
            _scanCurrentFile.value = ""
            _scanFailures.value = emptyList()
            true
        }
    }

    private fun endScanIndicator() {
        lastLibraryCheckMs = elapsedRealtimeMs()
        if (activeScanCount.decrementAndGet() <= 0) {
            activeScanCount.set(0)
            _isScanningArtists.value = false
        }
    }

    fun cancelScan() {
        scanJob?.cancel()
        scanJob = null
        validateJob?.cancel()
        validateJob = null
    }

    private fun persistFolderPermission(context: Context, uri: Uri): Boolean {
        val resolver = context.contentResolver
        // Read is the minimum required grant for a usable library. Request it independently so a
        // provider that offers read-only access cannot accidentally lose the grant when a combined
        // read+write persistence request is rejected. Editing is enabled separately only when the
        // provider actually retained a write grant.
        if (!hasPersistedReadPermission(context, uri)) {
            runCatching {
                resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        }
        if (!hasPersistedWritePermission(context, uri)) {
            runCatching {
                resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
        }
        return hasPersistedReadPermission(context, uri)
    }

    private fun hasPersistedWritePermission(context: Context, uri: Uri): Boolean {
        return context.contentResolver.persistedUriPermissions.any { permission ->
            permission.uri == uri && permission.isWritePermission
        }
    }

    private fun hasPersistedReadPermission(context: Context, uri: Uri): Boolean {
        return context.contentResolver.persistedUriPermissions.any { permission ->
            permission.uri == uri && permission.isReadPermission
        }
    }

    /**
     * Publishes the library grouped by artist and album from [tracks].
     *
     * The grouping is proportional work, so it runs on [Dispatchers.Default] and only its result is
     * published on the main dispatcher, keeping the UI thread free for a library of any size.
     *
     * [generation] is the library intention this result belongs to. It is re-checked immediately
     * before the commit: an intention that was superseded while its grouping was in flight (a folder
     * switch, a committed tag edit, or a newer validation scan) must never overwrite the newer
     * library, its player queue or its cache.
     */
    private fun publishLibraryGroups(groups: LibraryGrouping.Groups) {
        _trackList.value = groups.tracks.map { it.title }
        _artistMap.value = groups.artistMap
        _albumMap.value = groups.albumMap
    }

    /**
     * Startup loads the library as a default queue. It may only do so while the player is empty or
     * still holds that default; choosing another folder goes to [setupPlayerPlaylist] directly.
     */
    private fun setupStartupPlaylist(tracks: List<TrackData>, forceRandom: Boolean) {
        if (playbackController?.hasQueueToPreserve() == true) {
            // The saved queue position belongs to a queue that is no longer going to be restored.
            shouldRestorePlaybackState = false
            return
        }
        setupPlayerPlaylist(tracks, forceRandom)
    }

    /**
     * Brings the default library queue up to date after songs were added or removed. Rebuilding a
     * queue interrupts the sound, so a playing one is left alone until a later check finds it idle.
     */
    private fun updateDefaultQueue(tracks: List<TrackData>) {
        defaultQueueOutdated = playbackController?.player?.playWhenReady == true
        if (!defaultQueueOutdated) setupStartupPlaylist(tracks, forceRandom = false)
    }

    private fun setupPlayerPlaylist(tracks: List<TrackData>, forceRandom: Boolean = false) {
        val restoreUri = if (shouldRestorePlaybackState) {
            sharedPreferences?.getString("playback_uri", null)?.let(Uri::parse)
        } else null
        val restorePosition = if (shouldRestorePlaybackState) {
            sharedPreferences?.getLong("playback_position", 0L) ?: 0L
        } else 0L
        val restoreShuffle = if (shouldRestorePlaybackState) {
            sharedPreferences?.getBoolean("shuffle", false)
        } else null
        val restoreRepeat = if (shouldRestorePlaybackState) {
            sharedPreferences?.getInt("repeat", Player.REPEAT_MODE_OFF)
        } else null
        val target = playbackController ?: return
        // Without a connection nothing can be restored yet, so keep the restore pending.
        if (target.player == null) return
        target.setPlaylist(
            tracks = tracks,
            fileExtension = { metadataExtractor?.fileExtensionCache[it] ?: "flac" },
            mimeType = ::getMimeTypeForExtension,
            forceRandom = forceRandom && restoreUri == null,
            resolveTargetIndex = ::resolveTargetIndex,
            restoreUri = restoreUri,
            restorePosition = restorePosition,
            restoreShuffle = restoreShuffle,
            restoreRepeat = restoreRepeat
        )
        shouldRestorePlaybackState = false
    }

    internal fun resolveTargetIndex(tracks: List<TrackData>, currentUri: Uri?, forceRandom: Boolean): Int {
        if (tracks.isEmpty()) return -1
        if (forceRandom || currentUri == null) {
            return (0 until tracks.size).random()
        }
        val newIndex = tracks.indexOfFirst { it.uri == currentUri }
        return if (newIndex != -1) newIndex else (0 until tracks.size).random()
    }

    private fun scanner(): LibraryScanner {
        return libraryScanner ?: LibraryScanner(metadataExtractor).also { libraryScanner = it }
    }

    // Compatibility delegates kept while UI and regression tests migrate to LibraryScanner.
    private fun saveCache(context: Context, uri: Uri, tracks: List<TrackData>) {
        scanner().saveCache(context, uri, tracks)
    }

    private fun loadCache(context: Context, uri: Uri): List<TrackData> {
        return scanner().loadCache(context, uri)
    }

    fun playArtistTrack(context: Context, artistTracks: List<TrackData>, initialIndex: Int) {
        recordStatistics { recordPlay(artistTracks[initialIndex].uri.toString()) }
        playTrackListCommon(artistTracks, initialIndex)
    }

    fun playAlbumTrack(context: Context, albumTracks: List<TrackData>, initialIndex: Int) {
        recordStatistics { recordPlay(albumTracks[initialIndex].uri.toString()) }
        playTrackListCommon(albumTracks, initialIndex)
    }

    fun playAllTrack(context: Context, allTracks: List<TrackData>, initialIndex: Int) {
        recordStatistics { recordPlay(allTracks[initialIndex].uri.toString()) }
        playTrackListCommon(allTracks, initialIndex)
    }

    private fun playTrackListCommon(tracks: List<TrackData>, initialIndex: Int) {
        restorePlaybackModesIfPending()
        playbackController?.playTracks(
            tracks = tracks,
            initialIndex = initialIndex,
            fileExtension = { metadataExtractor?.fileExtensionCache[it] ?: "flac" },
            mimeType = ::getMimeTypeForExtension
        )
    }

    /** The user started a queue before startup restored one: only the saved modes still apply. */
    private fun restorePlaybackModesIfPending() {
        val target = playbackController ?: return
        if (!shouldRestorePlaybackState || target.player == null) return
        sharedPreferences?.let { preferences ->
            target.setShuffle(preferences.getBoolean("shuffle", false))
            target.setRepeat(preferences.getInt("repeat", Player.REPEAT_MODE_OFF))
        }
        shouldRestorePlaybackState = false
    }

    fun playPause() {
        playbackController?.playPause()
    }

    /**
     * Applies one position/duration report. An unresolved duration only means "not known right
     * now"; inside the same item it must not erase the last authoritative value. Track changes,
     * queue loss, and IDLE invalidate the value explicitly instead.
     */
    internal fun applyPlaybackProgress(positionMs: Long, durationMs: Long?) {
        val safePosition = positionMs.coerceAtLeast(0L)
        _currentPosition.value = safePosition
        if (durationMs != null) {
            _duration.value = durationMs
        }
        val state = _nowPlayingUiState.value
        _nowPlayingUiState.value = state.copy(
            position = state.position.copy(
                positionMs = safePosition,
                durationMs = durationMs ?: state.position.durationMs
            )
        )
    }

    /** Drops the resolved duration after the item that owned it is no longer current. */
    internal fun invalidatePlaybackDuration() {
        _duration.value = null
        val state = _nowPlayingUiState.value
        _nowPlayingUiState.value = state.copy(position = state.position.copy(durationMs = null))
    }

    internal fun applyPlaybackSeekability(seekable: Boolean) {
        val state = _nowPlayingUiState.value
        _nowPlayingUiState.value = state.copy(
            position = state.position.copy(isSeekable = seekable)
        )
    }

    /** IDLE or a removed queue means no item owns the current position or duration anymore. */
    internal fun onPlaybackIdle() {
        _currentPosition.value = 0L
        val state = _nowPlayingUiState.value
        _nowPlayingUiState.value = state.copy(position = state.position.copy(positionMs = 0L))
        invalidatePlaybackDuration()
    }

    /**
     * Applies a media-item transition synchronously. The new item starts at zero and publishes its
     * own duration once Media3 resolves it; the previous item's time must never survive this call.
     */
    internal fun handlePlaybackMediaItemTransition(
        context: Context,
        metadata: androidx.media3.common.MediaMetadata,
        uri: Uri?,
        mediaId: String = uri?.toString().orEmpty(),
        artworkUri: Uri? = metadata.artworkUri,
        album: String? = metadata.albumTitle?.toString()
    ) {
        if (uri == null) {
            _currentTrackName.value = "未再生"
            _currentArtist.value = ""
        } else {
            _currentTrackName.value = metadata.title?.toString() ?: "不明"
            _currentArtist.value = metadata.artist?.toString() ?: "不明なアーティスト"
        }
        _currentPosition.value = 0L
        invalidatePlaybackDuration()
        clearTrackBoundDetails()
        val state = _nowPlayingUiState.value
        _nowPlayingUiState.value = state.copy(
            current = uri?.let {
                CurrentTrack(
                    identity = TrackIdentity(mediaId, it),
                    title = metadata.title?.toString(),
                    artist = metadata.artist?.toString(),
                    album = album,
                    artwork = artworkUri?.let {
                        ArtworkState.Available(it, state.transitionGeneration + 1L)
                    } ?: ArtworkState.Loading
                )
            },
            transitionGeneration = state.transitionGeneration + 1L,
            position = PositionState(),
            playbackState = if (uri == null) PlaybackState.IDLE else state.playbackState
        )
        updateTrackDetails(context, uri, forceReload = true)
    }

    fun seekTo(pos: Long) {
        // An unresolved duration must not be seeked against: the request would clamp against an
        // arbitrary bound and the slider has nothing meaningful to map to yet.
        val position = _nowPlayingUiState.value.position
        if (!position.isSeekable) return
        val duration = position.durationMs?.takeIf { it > 0L } ?: return
        playbackController?.seekTo(pos.coerceIn(0L, duration))
    }

    fun next() {
        val controller = playbackController
        if (controller?.hasNextMediaItem() == true) {
            controller.currentUri()?.toString()?.let { recordStatistics { recordSkip(it) } }
        }
        controller?.seekToNext()
    }

    fun enqueueNext(track: TrackData): QueueActionResult =
        playbackController?.enqueueNext(
            track,
            fileExtension = { metadataExtractor?.fileExtensionCache[it] ?: "flac" },
            mimeType = ::getMimeTypeForExtension
        ) ?: QueueActionResult.NO_CONTROLLER

    fun enqueueAtEnd(track: TrackData): QueueActionResult =
        playbackController?.enqueueAtEnd(
            track,
            fileExtension = { metadataExtractor?.fileExtensionCache[it] ?: "flac" },
            mimeType = ::getMimeTypeForExtension
        ) ?: QueueActionResult.NO_CONTROLLER

    fun removeQueueItem(index: Int): QueueActionResult =
        playbackController?.removeQueueItem(index) ?: QueueActionResult.NO_CONTROLLER

    fun moveQueueItem(fromIndex: Int, toIndex: Int): QueueActionResult =
        playbackController?.moveQueueItem(fromIndex, toIndex) ?: QueueActionResult.NO_CONTROLLER

    /** Saves the current MediaController queue, not a separately cached UI list, as a playlist. */
    fun savePlaybackQueueAsPlaylist(name: String): Boolean {
        val normalizedName = name.trim()
        val uris = playbackController?.queueMediaIds().orEmpty()
        if (normalizedName.isEmpty() || uris.isEmpty()) return false
        userLibraryController?.savePlaylist(
            Playlist(name = normalizedName, trackUris = uris)
        ) ?: return false
        refreshPlaylists()
        return true
    }

    fun previous() {
        val controller = playbackController
        // A few seconds into a track, "previous" restarts it. That is not a skip.
        if (controller?.seekToPreviousChangesTrack() == true) {
            controller.currentUri()?.toString()?.let { recordStatistics { recordSkip(it) } }
        }
        controller?.seekToPrevious()
    }

    fun toggleShuffle() {
        val target = playbackController ?: return
        val enabled = !_isShuffleMode.value
        // The user's own choice replaces the saved value a pending restore would apply.
        if (shouldRestorePlaybackState && target.player != null) saveShuffleMode(enabled)
        target.setShuffle(enabled)
    }

    fun toggleRepeat() {
        val target = playbackController ?: return
        val mode = when (_repeatMode.value) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
        if (shouldRestorePlaybackState && target.player != null) saveRepeatMode(mode)
        target.setRepeat(mode)
    }

    fun updateTrackTags(
        context: Context,
        trackUri: Uri,
        title: String,
        artist: String,
        album: String,
        trackNumber: String,
        genre: String?,
        year: String?,
        composer: String?,
        albumArtist: String?,
        discNumber: String?,
        comment: String?,
        artworkBitmap: Bitmap?,
        onComplete: (Boolean) -> Unit
    ) {
        val appContext = context.applicationContext
        if (!isSavingMetadataGuard.compareAndSet(false, true)) {
            onComplete(false); return
        }
        val libraryGenerationAtEditStart = libraryGeneration.get()
        viewModelScope.launch {
            performUpdateTrackTags(
                appContext, trackUri, title, artist, album, trackNumber,
                genre, year, composer, albumArtist, discNumber, comment, artworkBitmap, onComplete,
                libraryGenerationAtEditStart
            )
        }
    }

    suspend fun tagEditAvailability(context: Context, trackUri: Uri): TagEditFailureCategory? {
        if (!_canEditMetadata.value) return TagEditFailureCategory.WRITE_ACCESS
        return withContext(Dispatchers.IO) {
            try {
                val input = context.contentResolver.openInputStream(trackUri)
                    ?: return@withContext TagEditFailureCategory.READ_ACCESS
                val format = input.use(AudioContainerDetector::sniff)
                    ?: return@withContext TagEditFailureCategory.UNSUPPORTED_FORMAT
                if (tagEditor?.supportsFormat(format) == true) null
                else TagEditFailureCategory.UNSUPPORTED_FORMAT
            } catch (_: SecurityException) {
                TagEditFailureCategory.READ_ACCESS
            } catch (_: Exception) {
                TagEditFailureCategory.READ_ACCESS
            }
        }
    }

    /** Extracted tag-edit body so it can be driven directly by tests without a viewModelScope leak. */
    internal suspend fun performUpdateTrackTags(
        appContext: Context,
        trackUri: Uri,
        title: String,
        artist: String,
        album: String,
        trackNumber: String,
        genre: String?,
        year: String?,
        composer: String?,
        albumArtist: String?,
        discNumber: String?,
        comment: String?,
        artworkBitmap: Bitmap?,
        onComplete: (Boolean) -> Unit,
        libraryGenerationAtEditStart: Long = libraryGeneration.get()
    ) {
        _isSavingMetadata.value = true
        _tagEditFailureCategory.value = null
        try {
            val fileExt = metadataExtractor?.fileExtensionCache[trackUri]
                ?: trackUri.lastPathSegment?.substringAfterLast(".", "tmp")
                ?: "tmp"
            val result = tagEditor?.updateTrackTags(
                context = appContext,
                trackUri = trackUri,
                request = TagEditRequest(
                    title = title,
                    artist = artist,
                    album = album,
                    trackNumber = trackNumber,
                    genre = genre,
                    year = year,
                    composer = composer,
                    albumArtist = albumArtist,
                    discNumber = discNumber,
                    comment = comment,
                    artworkBitmap = artworkBitmap
                ),
                fileExtension = fileExt
            )
            val success = result?.isSuccess == true
            if (success) {
                val artBytes = result.getOrNull()?.albumArtBytes
                refreshTrackAfterEdit(
                    appContext, trackUri, title, artist, album, trackNumber,
                    genre, year, composer, albumArtist, discNumber, comment,
                    artBytes, libraryGenerationAtEditStart
                )
            } else {
                _tagEditFailureCategory.value = (result?.exceptionOrNull() as? TagEditFailure)?.category
                    ?: TagEditFailureCategory.SAVE_FAILED
            }
            onComplete(success)
        } finally {
            _isSavingMetadata.value = false
            isSavingMetadataGuard.set(false)
        }
        val restart = scanStoppedByEdit ?: return
        scanStoppedByEdit = null
        // A folder that was chosen during the edit is already being read.
        if (scanJob?.isActive != true && validateJob?.isActive != true) restart()
    }

    private suspend fun refreshTrackAfterEdit(
        context: Context,
        trackUri: Uri,
        title: String,
        artist: String,
        album: String,
        trackNumber: String,
        genre: String?,
        year: String?,
        composer: String?,
        albumArtist: String?,
        discNumber: String?,
        comment: String?,
        artBytes: ByteArray?,
        libraryGenerationAtEditStart: Long
    ) {
        withContext(Dispatchers.IO) {
            // A committed tag edit is the newest truth about this library. Invalidate any in-flight
            // scan so a stale result cannot overwrite the freshly edited metadata or persist a
            // cache file built from pre-edit data.
            val generation = synchronized(libraryCommitLock) {
                if (libraryGeneration.get() == libraryGenerationAtEditStart) {
                    libraryGeneration.incrementAndGet()
                } else {
                    null
                }
            }
            if (generation != null) {
                scanStoppedByEdit = when {
                    scanJob?.isActive == true -> restartScanJob
                    validateJob?.isActive == true -> ({ startLibraryRefresh(context, userInitiated = false) })
                    else -> null
                }
                scanJob?.cancel()
                validateJob?.cancel()
            }

            val oldTrack = _artistMap.value.values.flatten().find { it.uri == trackUri }
            val originalIndex = oldTrack?.originalIndex ?: 0
            val updatedTrack = TrackData(
                title = title, artist = artist, album = album,
                trackNumber = trackNumber.takeIf { it.isNotBlank() },
                genre = genre, year = year, composer = composer,
                albumArtist = albumArtist, discNumber = discNumber, comment = comment,
                originalIndex = originalIndex, uri = trackUri,
                albumArtBytes = compactArtworkBytes(artBytes), lastModified = System.currentTimeMillis(),
                // The edit leaves the container and the loudness tags alone. The size is not known
                // here; without it the next scan simply reads the file again.
                formatExtension = oldTrack?.formatExtension,
                replayGainTags = oldTrack?.replayGainTags ?: ReplayGainTags.UNKNOWN
            )

            // Rebuild library state with the updated track. The shared grouping keeps this rebuild
            // byte-for-byte identical to the grouping a scan performs, so editing a tag can never
            // reorder groups, drop duplicates or change a display key.
            if (generation != null) {
                val allTracks = _artistMap.value.values.flatten().toMutableList()
                val idx = allTracks.indexOfFirst { it.uri == trackUri }
                if (idx != -1) allTracks[idx] = updatedTrack else allTracks.add(updatedTrack)
                // The artist map lists tracks artist by artist; put them back in library order.
                allTracks.sortBy { it.originalIndex }

                val groups = withContext(Dispatchers.Default) { LibraryGrouping.group(allTracks) }
                // A newer folder intention that arrived during the file write remains authoritative.
                withContext(Dispatchers.Main) {
                    synchronized(libraryCommitLock) {
                        if (libraryGeneration.get() == generation) {
                            publishLibraryGroups(groups)
                            currentCacheSnapshot = currentCacheSnapshot?.copy(tracks = groups.tracks)
                        }
                    }
                }

                if (isCurrentLibraryGeneration(generation)) {
                    val folderUriStr = sharedPreferences?.getString("last_uri", null)
                    if (!folderUriStr.isNullOrEmpty()) {
                        saveCacheIfCurrent(context, Uri.parse(folderUriStr), generation, groups.tracks)
                    }
                }
            }

            // Update player metadata for the currently playing track
            withContext(Dispatchers.Main) {
                // The extractor caches still describe the file as it was before this edit,
                // so a later cache hit would resurrect the old artwork and theme colour.
                metadataExtractor?.invalidate(trackUri)
                if (detailsUri == trackUri) {
                    detailsUri = null
                    detailsSettled = false
                }
                playbackController?.replaceMediaItem(trackUri, title, artist, album)
            }
        }
    }

    // ── Favorites ──
    fun toggleFavorite(uri: String) {
        userLibraryController?.toggleFavorite(uri)
        _favorites.value = userLibraryController?.getFavorites() ?: emptySet()
    }

    fun isFavorite(uri: String): Boolean = _favorites.value.contains(uri)

    // ── Playlists ──
    fun refreshPlaylists() {
        _playlists.value = userLibraryController?.getPlaylists() ?: emptyList()
    }

    fun createPlaylist(name: String) {
        userLibraryController?.savePlaylist(Playlist(name = name))
        refreshPlaylists()
    }

    fun createSmartPlaylist(name: String, query: SmartPlaylistQuery, existingId: String? = null) {
        userLibraryController?.savePlaylist(
            Playlist(id = existingId ?: java.util.UUID.randomUUID().toString(), name = name, smartQuery = query)
        )
        refreshPlaylists()
    }

    fun savePlaylist(playlist: Playlist) {
        userLibraryController?.savePlaylist(playlist)
        refreshPlaylists()
    }

    fun deletePlaylist(id: String) {
        userLibraryController?.deletePlaylist(id)
        refreshPlaylists()
    }

    fun addTrackToPlaylist(playlistId: String, uri: String) {
        userLibraryController?.addTrackToPlaylist(playlistId, uri)
        refreshPlaylists()
    }

    fun removeTrackFromPlaylist(playlistId: String, uri: String, occurrence: Int) {
        userLibraryController?.removeTrackFromPlaylist(playlistId, uri, occurrence)
        refreshPlaylists()
    }

    fun getPlaylistTracks(playlistId: String, allTracks: List<TrackData>): List<TrackData> {
        return userLibraryController?.getPlaylistTracks(playlistId, allTracks) ?: emptyList()
    }

    fun createLibraryBackup(): String = userLibraryController?.createBackup().orEmpty()

    fun pendingLibraryBackupPreview(): LibraryBackupPreview? =
        userLibraryController?.pendingRestorePreview()

    fun retryPendingLibraryBackupRestore(): Boolean {
        val restored = userLibraryController?.retryPendingRestore() ?: false
        if (restored) refreshRestoredLibraryState()
        return restored
    }

    fun discardPendingLibraryBackupRestore() {
        userLibraryController?.discardPendingRestore()
    }

    fun restoreLibraryBackup(json: String, merge: Boolean = false): Boolean {
        val restored = if (merge) userLibraryController?.mergeBackup(json) else userLibraryController?.restoreBackup(json)
        if (restored == true) {
            refreshRestoredLibraryState()
        }
        return restored == true
    }

    private fun refreshRestoredLibraryState() {
        _favorites.value = userLibraryController?.getFavorites() ?: emptySet()
        refreshPlaylists()
        notifyStatsChanged()
    }

    fun setSpatialAudioMode(mode: SpatialAudioMode) {
        requestSpatialAudioConfig(mode, _spatialHrtfMixPercent.value)
    }

    fun setSpatialHrtfMixPercent(percent: Int) {
        if (!SpatialHrtfMixPercent.isValidPercent(percent)) {
            _spatialAudioModeError.value = "HRTF混合量は0〜100%で指定してください"
            return
        }
        requestSpatialAudioConfig(_spatialAudioMode.value, percent)
    }

    private fun requestSpatialAudioConfig(mode: SpatialAudioMode, hrtfMixPercent: Int) {
        if (_isChangingSpatialAudioMode.value) return
        if (mode == _spatialAudioMode.value && hrtfMixPercent == _spatialHrtfMixPercent.value) {
            _spatialAudioModeError.value = null
            return
        }

        val future = playbackController?.setSpatialAudioMode(mode, hrtfMixPercent)
        if (future == null) {
            _spatialAudioModeError.value = "再生サービスに接続できません"
            return
        }

        _isChangingSpatialAudioMode.value = true
        _spatialAudioModeError.value = null
        future.addListener({
            val succeeded = runCatching { future.get().resultCode == SessionResult.RESULT_SUCCESS }
                .getOrDefault(false)
            if (succeeded) {
                _spatialAudioMode.value = mode
                _spatialHrtfMixPercent.value = hrtfMixPercent
            } else {
                _spatialAudioModeError.value = "空間オーディオ設定を切り替えられませんでした"
            }
            _isChangingSpatialAudioMode.value = false
        }, MoreExecutors.directExecutor())
    }

    // ── Sleep Timer ──
    // Owned by the playback service so it outlives this ViewModel; see SleepTimer.
    fun setSleepTimer(minutes: Int) = SleepTimer.set(minutes)

    fun cancelSleepTimer() = SleepTimer.cancel()

    // ── Recommendations ──
    private var recommendationsJob: Job? = null

    fun loadRecommendations(forceRefresh: Boolean = false) {
        if (_isLoadingRecommendations.value) return
        if (!forceRefresh && _recommendations.value.isNotEmpty()) return

        recommendationsJob?.cancel()
        recommendationsJob = viewModelScope.launch {
            try {
                _isLoadingRecommendations.value = true
                _recommendationError.value = null

                val result = recommendationController?.getRecommendations(
                    artistMap = _artistMap.value,
                    allStats = userLibraryController?.getAllStats() ?: emptyMap(),
                    forceRefresh = forceRefresh
                )

                if (result != null) {
                    result.fold(
                        onSuccess = { tracks ->
                            _recommendations.value = tracks
                            _lastRecommendationUpdate.value = recommendationController?.lastFetchedAt() ?: 0L
                            _recommendationError.value = null
                        },
                        onFailure = { error ->
                            when (error.message) {
                                "API_KEY_NOT_SET" -> _recommendationError.value = "Last.fm APIキーが設定されていません"
                                "NEEDS_MORE_DATA" -> _recommendationError.value = "NEEDS_MORE_DATA"
                                "NO_ARTISTS_FOUND" -> _recommendationError.value =
                                    "再生履歴とライブラリのアーティスト情報が一致しません"

                                "NETWORK_ERROR" -> _recommendationError.value = "NETWORK_ERROR"
                                else -> {
                                    Log.e("FLACtify", "Recommendation error: ${error.message}", error)
                                    _recommendationError.value = "おすすめの取得に失敗しました"
                                }
                            }
                        }
                    )
                }
            } catch (e: Exception) {
                Log.e("FLACtify", "Recommendation crash: ${e.message}", e)
                _recommendationError.value = "おすすめの取得に失敗しました"
            } finally {
                _isLoadingRecommendations.value = false
            }
        }
    }

    fun refreshRecommendations() {
        loadRecommendations(forceRefresh = true)
    }

    // ── Cache ──
    fun refreshCacheSize(context: Context) {
        userLibraryController = userLibraryController ?: UserLibraryController(context)
        _cacheSize.value = userLibraryController?.getCacheDirSize() ?: 0L
    }

    fun clearCache(context: Context) {
        userLibraryController = userLibraryController ?: UserLibraryController(context)
        userLibraryController?.clearCache()
        _cacheSize.value = 0L
    }

    // ── Stats ──
    private val _statsVersion = MutableStateFlow(0L)
    val statsVersion: StateFlow<Long> = _statsVersion

    fun notifyStatsChanged() {
        _statsVersion.update { it + 1 }
    }

    /**
     * Statistics are one JSON document that grows with the number of played songs, so rewriting it
     * must not hold up the tap that caused it. Writes keep their order, and one that has started
     * is finished even if the screen closes.
     */
    private fun recordStatistics(write: UserLibraryController.() -> Unit) {
        val controller = userLibraryController ?: return
        statisticsScope.launch {
            controller.write()
            notifyStatsChanged()
        }
    }

    /** The service counts automatic advances and repeats; refresh the statistics on screen. */
    internal fun observeServiceRecordedPlays() {
        viewModelScope.launch {
            PlaybackStatsBus.recordedPlays.drop(1).collect { notifyStatsChanged() }
        }
    }

    fun getStatsFor(uri: String): LibraryManager.PlayStats =
        userLibraryController?.getStatsFor(uri) ?: LibraryManager.PlayStats()

    fun getStatsForDisplay(uri: String): String {
        val s = getStatsFor(uri)
        val parts = mutableListOf<String>()
        if (s.playCount > 0) parts.add("${s.playCount}回再生")
        if (s.skipCount > 0) parts.add("${s.skipCount}回スキップ")
        if (s.lastPlayed > 0) {
            val date =
                java.text.SimpleDateFormat("yyyy/MM/dd", java.util.Locale.US).format(java.util.Date(s.lastPlayed))
            parts.add("最終再生: $date")
        }
        return parts.joinToString(" · ")
    }

    data class StatsSummary(
        val totalTracks: Int,
        val totalPlayCount: Int,
        val totalSkipCount: Int,
        val lastPlayed: Long
    )

    data class TopTrack(
        val title: String,
        val artist: String,
        val playCount: Int,
        val skipCount: Int,
        val lastPlayed: Long
    )

    fun getStatsSummary(): StatsSummary {
        val allStats = userLibraryController?.getAllStats() ?: emptyMap()
        if (allStats.isEmpty()) return StatsSummary(0, 0, 0, 0L)
        return StatsSummary(
            totalTracks = allStats.size,
            totalPlayCount = allStats.values.sumOf { it.playCount },
            totalSkipCount = allStats.values.sumOf { it.skipCount },
            lastPlayed = allStats.values.maxOf { it.lastPlayed }
        )
    }

    fun getTopPlayedTracks(topN: Int = 10): List<TopTrack> {
        val allStats = userLibraryController?.getAllStats() ?: emptyMap()
        if (allStats.isEmpty()) return emptyList()

        val uriMap = _artistMap.value.values.flatten().associateBy { it.uri.toString() }

        return allStats.entries
            .sortedByDescending { it.value.playCount }
            .take(topN)
            .map { (uri, s) ->
                val track = uriMap[uri]
                TopTrack(
                    title = track?.title ?: "不明",
                    artist = track?.artist ?: "不明",
                    playCount = s.playCount,
                    skipCount = s.skipCount,
                    lastPlayed = s.lastPlayed
                )
            }
    }

    private fun collectAudioFiles(dir: DocumentFile): List<DocumentFile> {
        return scanner().collectAudioFiles(dir)
    }

    private fun getMimeTypeForExtension(ext: String): String = when (ext) {
        "flac" -> "audio/flac"
        "wav" -> "audio/wav"
        "m4a" -> "audio/mp4"
        // Media3's Ogg extractor is selected with the Ogg container MIME. Opus is
        // identified from the stream headers, including files with misleading suffixes.
        "ogg", "opus" -> "application/ogg"
        "mp3" -> "audio/mpeg"
        else -> "audio/mpeg"
    }

    /** Whether any screen of the app can be seen. See [PlaybackController.setUiVisible]. */
    fun setUiVisible(visible: Boolean) {
        playbackController?.setUiVisible(visible)
    }

    override fun onCleared() {
        super.onCleared()
        cleanup()
    }

    internal fun cleanup() {
        persistPlaybackPosition()
        audioRouteMonitor?.stopObserving()
        metadataJob?.cancel()
        diagnosticsJob?.cancel()
        scanJob?.cancel()
        validateJob?.cancel()
        recommendationsJob?.cancel()
        preloadJob?.cancel()
        playbackController?.cleanup()
        playbackController = null
        controller = null
        isSavingMetadataGuard.set(false)
    }

    private companion object {
        /** Quick app switches should not list the whole folder each time. */
        const val AUTO_REFRESH_INTERVAL_MS = 10_000L
    }
}

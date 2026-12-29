package com.flactify.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.flactify.viewmodel.PlayerViewModel
import com.flactify.viewmodel.NowPlayingUiState
import com.flactify.viewmodel.ArtworkState
import com.flactify.viewmodel.RecommendedTrack
import com.flactify.viewmodel.TrackData
import com.flactify.viewmodel.Playlist
import com.flactify.viewmodel.LibrarySearch
import com.flactify.viewmodel.LibrarySearchIndex
import com.flactify.viewmodel.M3uPlaylistCodec
import com.flactify.viewmodel.toM3uPlaylist
import com.flactify.viewmodel.TagEditFailureCategory
import com.flactify.viewmodel.decodeArtworkBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.charset.StandardCharsets

private enum class TrackSortMode(val label: String) {
    TITLE("曲名"),
    ARTIST("アーティスト"),
    ALBUM("アルバム"),
    TRACK_NUMBER("トラック番号")
}

@Composable
fun ArtistGridIcon(tracks: List<TrackData>, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val covers = remember(tracks) { tracks.asSequence().distinctBy { it.uri }.take(4).toList() }
    Surface(
        modifier = modifier.size(48.dp), shape = RoundedCornerShape(24.dp), color = Color(0x22FFFFFF)
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            if (covers.isEmpty()) {
                Icon(Icons.Default.Person, contentDescription = null, tint = Color.White, modifier = Modifier.size(24.dp))
            } else if (covers.size == 1) {
                val artData = rememberAlbumArtThumbnail(context, covers[0])
                if (artData != null) {
                    AsyncImage(model = ImageRequest.Builder(context).data(artData).crossfade(true).build(), contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                } else {
                    Icon(Icons.Default.Person, contentDescription = null, tint = Color.White, modifier = Modifier.size(24.dp))
                }
            } else {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                            rememberAlbumArtThumbnail(context, covers[0])?.let { AsyncImage(model = it, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                        }
                        Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                            val track = if (covers.size > 1) covers[1] else covers[0]
                            rememberAlbumArtThumbnail(context, track)?.let { AsyncImage(model = it, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                        }
                    }
                    Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                            val track = if (covers.size > 2) covers[2] else covers[0]
                            rememberAlbumArtThumbnail(context, track)?.let { AsyncImage(model = it, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                        }
                        Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                            val track = if (covers.size > 3) covers[3] else covers[covers.size - 1]
                            rememberAlbumArtThumbnail(context, track)?.let { AsyncImage(model = it, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LibraryScreen(
    viewModel: PlayerViewModel,
    onBackClick: () -> Unit
) {
    val context = LocalContext.current
    val artistMap by viewModel.artistMap.collectAsState()
    val albumMap by viewModel.albumMap.collectAsState()
    val isScanning by viewModel.isScanningArtists.collectAsState()
    val scanTotal by viewModel.scanTotal.collectAsState()
    val scanCompleted by viewModel.scanCompleted.collectAsState()
    val scanCurrentFile by viewModel.scanCurrentFile.collectAsState()
    val scanFailures by viewModel.scanFailures.collectAsState()
    val favorites by viewModel.favorites.collectAsState()
    val playlists by viewModel.playlists.collectAsState()
    val recommendations by viewModel.recommendations.collectAsState()
    val isLoadingRecommendations by viewModel.isLoadingRecommendations.collectAsState()
    val recommendationError by viewModel.recommendationError.collectAsState()
    val lastRecommendationUpdate by viewModel.lastRecommendationUpdate.collectAsState()

    val nowPlaying by viewModel.nowPlayingContentState.collectAsState(initial = NowPlayingUiState())
    val nowPlayingArtwork = nowPlaying.current?.artwork as? ArtworkState.Available
    val cachedNowPlayingArt by viewModel.albumArt.collectAsState()
    val currentAlbumArt = cachedNowPlayingArt.takeIf {
        nowPlayingArtwork?.source == ArtworkState.Available.Source.TRACK_CACHE
    }
    val nowPlayingArtworkUri = nowPlayingArtwork?.artworkUri?.takeIf {
        nowPlayingArtwork?.source == ArtworkState.Available.Source.MEDIA3
    }
    val isShuffleMode = nowPlaying.shuffleEnabled
    val repeatMode = nowPlaying.repeatMode

    var selectedTab by rememberSaveable { mutableStateOf("artists") }
    var selectedArtist by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedAlbum by rememberSaveable { mutableStateOf<String?>(null) }

    var editingTrack by remember { mutableStateOf<TrackData?>(null) }
    var showPlaylistPicker by remember { mutableStateOf<TrackData?>(null) }
    var showCreatePlaylist by remember { mutableStateOf(false) }
    var showSmartPlaylistEditor by remember { mutableStateOf<Playlist?>(null) }
    var creatingSmartPlaylist by remember { mutableStateOf(false) }
    var showPlaylistContent by rememberSaveable { mutableStateOf<String?>(null) }
    var pendingM3uExport by remember { mutableStateOf<Playlist?>(null) }
    var m3uImportBytes by remember { mutableStateOf<ByteArray?>(null) }
    var m3uImportName by remember { mutableStateOf("playlist.m3u8") }
    var playlistTransferMessage by remember { mutableStateOf<String?>(null) }
    val transferScope = rememberCoroutineScope()

    val m3uExportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("audio/x-mpegurl")
    ) { destination ->
        val playlist = pendingM3uExport
        pendingM3uExport = null
        if (destination != null && playlist != null) {
            transferScope.launch {
                val result = runCatching {
                    withContext(Dispatchers.IO) {
                        val tracks = viewModel.getPlaylistTracks(playlist.id, artistMap.values.flatten())
                        val text = M3uPlaylistCodec.serialize(
                            Playlist(
                                playlist.id,
                                playlist.name,
                                tracks.map { it.uri.toString() }.filter { it.startsWith("content://", ignoreCase = true) }
                            ).toM3uPlaylist()
                        )
                        context.contentResolver.openOutputStream(destination, "w")?.use {
                            it.write(text.toByteArray(StandardCharsets.UTF_8))
                        } ?: error("Unable to open selected destination")
                    }
                }
                playlistTransferMessage = if (result.isSuccess) "M3Uを書き出しました" else "M3Uの書き出しに失敗しました"
            }
        }
    }
    val m3uImportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { source ->
        if (source != null) {
            transferScope.launch {
                val result = runCatching {
                    withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(source)?.use { readSafBytesBounded(it, 8 * 1024 * 1024) }
                            ?: error("Unable to open selected playlist")
                    }
                }
                if (result.isSuccess) {
                    m3uImportBytes = result.getOrThrow()
                    m3uImportName = source.lastPathSegment?.substringAfterLast('/')?.ifBlank { "playlist.m3u8" } ?: "playlist.m3u8"
                } else {
                    playlistTransferMessage = "M3Uの読み込みに失敗しました"
                }
            }
        }
    }

    val refreshResult by viewModel.libraryRefreshResult.collectAsState()
    LaunchedEffect(refreshResult) {
        if (refreshResult != null) {
            delay(4_000)
            viewModel.consumeLibraryRefreshResult()
        }
    }
    // Checking an unchanged folder is quick, so only a check that takes a while is announced.
    var showScanProgress by remember { mutableStateOf(false) }
    LaunchedEffect(isScanning) {
        if (isScanning) delay(600)
        showScanProgress = isScanning
    }

    var searchQuery by rememberSaveable { mutableStateOf("") }
    var showFavoritesOnly by rememberSaveable { mutableStateOf(false) }
    var sortMode by rememberSaveable { mutableStateOf(TrackSortMode.TITLE) }
    var showSortMenu by remember { mutableStateOf(false) }
    var showScanFailures by rememberSaveable { mutableStateOf(false) }

    val tabContentStateHolder = rememberSaveableStateHolder()
    val tabContentKey = when {
        selectedTab == "artists" && selectedArtist != null -> "artist:$selectedArtist"
        selectedTab == "albums" && selectedAlbum != null -> "album:$selectedAlbum"
        selectedTab == "playlists" && showPlaylistContent != null -> "playlist:$showPlaylistContent"
        else -> selectedTab
    }
    val backAction = libraryBackAction(selectedTab, selectedArtist, selectedAlbum, showPlaylistContent)

    fun handleBackClick() {
        when (backAction) {
            LibraryBackAction.CLOSE_PLAYLIST -> showPlaylistContent = null
            LibraryBackAction.CLOSE_ARTIST -> selectedArtist = null
            LibraryBackAction.CLOSE_ALBUM -> selectedAlbum = null
            LibraryBackAction.EXIT_LIBRARY -> onBackClick()
        }
    }

    BackHandler(enabled = backAction != LibraryBackAction.EXIT_LIBRARY) {
        handleBackClick()
    }

    fun sortTracks(tracks: List<TrackData>): List<TrackData> = when (sortMode) {
        TrackSortMode.TITLE -> tracks.sortedBy { it.title.lowercase() }
        TrackSortMode.ARTIST -> tracks.sortedWith(compareBy<TrackData> { it.artist.lowercase() }.thenBy { it.title.lowercase() })
        TrackSortMode.ALBUM -> tracks.sortedWith(
            compareBy<TrackData> { it.album.lowercase() }
                .thenBy { it.discNumber?.substringBefore("/")?.toIntOrNull() ?: 1 }
                .thenBy { it.trackNumber?.substringBefore("/")?.toIntOrNull() ?: Int.MAX_VALUE }
                .thenBy { it.title.lowercase() }
        )
        TrackSortMode.TRACK_NUMBER -> tracks.sortedWith(compareBy<TrackData> { it.trackNumber?.substringBefore("/")?.toIntOrNull() ?: Int.MAX_VALUE }.thenBy { it.title.lowercase() })
    }

    val allTracks = remember(artistMap) { artistMap.values.flatten() }
    val searchIndex = remember(allTracks) { LibrarySearchIndex() }
    val normalizedQuery = remember(searchQuery) {
        if (searchQuery.isBlank()) "" else LibrarySearch.normalize(searchQuery)
    }

    fun isShown(track: TrackData): Boolean =
        (!showFavoritesOnly || favorites.contains(track.uri.toString())) && searchIndex.matches(track, normalizedQuery)

    val sortedSongs by remember(allTracks, sortMode) { derivedStateOf { sortTracks(allTracks) } }
    val allSongsList by remember(allTracks, favorites, showFavoritesOnly, normalizedQuery, sortMode) {
        derivedStateOf { sortedSongs.filter(::isShown) }
    }
    val statsVersion by viewModel.statsVersion.collectAsState()

    Box(modifier = Modifier.fillMaxSize()) {
        if (currentAlbumArt != null || nowPlayingArtworkUri != null) {
            if (currentAlbumArt != null) {
            Image(
                bitmap = currentAlbumArt!!.asImageBitmap(), contentDescription = null,
                modifier = Modifier.fillMaxSize().blur(50.dp), contentScale = ContentScale.Crop, alpha = 0.6f
            )
            } else {
                AsyncImage(
                    model = nowPlayingArtworkUri,
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize().blur(50.dp),
                    contentScale = ContentScale.Crop,
                    alpha = 0.6f,
                    onError = {
                        viewModel.setArtworkState(
                            nowPlaying.current?.identity,
                            nowPlaying.transitionGeneration,
                            ArtworkState.Unavailable
                        )
                    }
                )
            }
            Box(modifier = Modifier.fillMaxSize().background(Brush.verticalGradient(colors = listOf(Color(0x77121212), Color(0x99121212), Color(0xDD121212)))))
        } else {
            Box(modifier = Modifier.fillMaxSize().background(Color(0xFF121212)))
        }

        Scaffold(
            containerColor = Color.Transparent,
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            when { showPlaylistContent != null -> playlists.find { it.id == showPlaylistContent }?.name ?: ""
                                selectedTab == "artists" && selectedArtist != null -> selectedArtist!!
                                selectedTab == "albums" && selectedAlbum != null -> selectedAlbum!!
                                selectedTab == "playlists" -> "プレイリスト"
                                selectedTab == "recommendations" -> "おすすめ"
                                else -> "マイライブラリ"
                            }, color = Color.White, fontWeight = FontWeight.Bold
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = { handleBackClick() }) {
                            Icon(Icons.Default.ArrowBack, contentDescription = "戻る", tint = Color.White)
                        }
                    },
                    actions = {
                        if (selectedArtist == null && selectedAlbum == null && showPlaylistContent == null) {
                            IconButton(
                                onClick = { viewModel.refreshLibrary(context, userInitiated = true) },
                                enabled = !isScanning
                            ) {
                                Icon(
                                    Icons.Default.Refresh,
                                    contentDescription = "新しい曲を確認",
                                    tint = if (isScanning) Color.Gray else Color.White
                                )
                            }
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent)
                )
            }
        ) { paddingValues ->
            Column(modifier = Modifier.fillMaxSize().padding(paddingValues)) {
                if (showScanProgress && artistMap.isNotEmpty()) {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                        Text(
                            if (scanTotal > 0) "曲を確認中: $scanCompleted / $scanTotal" else "曲を確認中…",
                            color = Color.LightGray,
                            fontSize = 12.sp
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        if (scanTotal > 0) {
                            LinearProgressIndicator(
                                progress = { scanCompleted.toFloat() / scanTotal },
                                modifier = Modifier.fillMaxWidth(),
                                color = Color(0xFF1DB954)
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = Color(0xFF1DB954))
                        }
                    }
                } else {
                    refreshResult?.let { result ->
                        Text(
                            result.message,
                            color = Color(0xFF1DB954),
                            fontSize = 12.sp,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
                        )
                    }
                }
                if (selectedArtist == null && selectedAlbum == null && showPlaylistContent == null) {
                    // ── Search bar ──
                    TextField(
                        value = searchQuery,
                        onValueChange = { searchQuery = it },
                        placeholder = { Text("曲名・アーティスト・アルバム", color = Color.Gray, fontSize = 14.sp) },
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, tint = Color.Gray) },
                        trailingIcon = {
                            if (searchQuery.isNotEmpty()) {
                                IconButton(onClick = { searchQuery = "" }) {
                                    Icon(Icons.Default.Close, contentDescription = null, tint = Color.Gray)
                                }
                            }
                        },
                        colors = TextFieldDefaults.colors(
                            focusedTextColor = Color.White, unfocusedTextColor = Color.White,
                            focusedContainerColor = Color(0x22FFFFFF), unfocusedContainerColor = Color(0x1AFFFFFF),
                            cursorColor = Color(0xFF1DB954),
                            focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent
                        ),
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).clip(RoundedCornerShape(12.dp)),
                        singleLine = true
                    )

                    // ── Filters row (scrollable) ──
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        // Heart icon (outside scroll area)
                        IconButton(onClick = { showFavoritesOnly = !showFavoritesOnly }, modifier = Modifier.size(36.dp)) {
                            Icon(
                                Icons.Default.Favorite,
                                contentDescription = "お気に入りのみ",
                                tint = if (showFavoritesOnly) Color(0xFF1DB954) else Color(0x66FFFFFF),
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        // Scrollable filter chips
                        Row(
                            modifier = Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FilterChip(label = "アーティスト", selected = selectedTab == "artists") { selectedTab = "artists" }
                            FilterChip(label = "曲", selected = selectedTab == "songs") { selectedTab = "songs" }
                            FilterChip(label = "アルバム", selected = selectedTab == "albums") { selectedTab = "albums" }
                            FilterChip(label = "プレイリスト", selected = selectedTab == "playlists") { selectedTab = "playlists" }
                            FilterChip(label = "おすすめ", selected = selectedTab == "recommendations") { selectedTab = "recommendations" }
                        }
                        Box {
                            IconButton(onClick = { showSortMenu = true }, modifier = Modifier.size(36.dp)) {
                                Icon(Icons.Default.Sort, contentDescription = "並び替え", tint = Color.White, modifier = Modifier.size(20.dp))
                            }
                            DropdownMenu(
                                expanded = showSortMenu,
                                onDismissRequest = { showSortMenu = false }
                            ) {
                                TrackSortMode.values().forEach { mode ->
                                    DropdownMenuItem(
                                        text = { Text("${mode.label}${if (sortMode == mode) " ✓" else ""}") },
                                        onClick = { sortMode = mode; showSortMenu = false }
                                    )
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                }

                if (isScanning && artistMap.isEmpty()) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        CircularProgressIndicator(color = Color(0xFF1DB954))
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(
                            if (scanTotal > 0) "スキャン中: $scanCompleted / $scanTotal" else "音楽ファイルを検索中…",
                            color = Color.White
                        )
                        if (scanCurrentFile.isNotBlank()) {
                            Text(scanCurrentFile, color = Color(0xAAFFFFFF), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Spacer(modifier = Modifier.height(12.dp))
                        OutlinedButton(onClick = { viewModel.cancelScan() }) {
                            Text("キャンセル")
                        }
                    }
                } else {
                    if (scanFailures.isNotEmpty() && selectedArtist == null && selectedAlbum == null && showPlaylistContent == null) {
                        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                            Text(
                                "読み込めなかったファイル: ${scanFailures.size}件",
                                color = Color(0xFFFFC107),
                                fontSize = 12.sp,
                                modifier = Modifier.clickable { showScanFailures = !showScanFailures }
                            )
                            if (showScanFailures) {
                                LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 160.dp)) {
                                    items(scanFailures) { failedFile ->
                                        Text("• $failedFile", color = Color(0x99FFFFFF), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                    tabContentStateHolder.SaveableStateProvider(tabContentKey) {
                        when (selectedTab) {
                        "playlists" -> when (val content = playlistTabContent(showPlaylistContent)) {
                            PlaylistTabContent.List -> PlaylistsTab(
                                viewModel = viewModel,
                                playlists = playlists,
                                allTracks = allTracks,
                                favorites = favorites,
                                statsVersion = statsVersion,
                                onShowPlaylist = { showPlaylistContent = it },
                                onCreatePlaylist = { showCreatePlaylist = true },
                                onCreateSmartPlaylist = { creatingSmartPlaylist = true },
                                onEditSmartPlaylist = { showSmartPlaylistEditor = it },
                                onImportM3u = { m3uImportLauncher.launch(arrayOf("audio/x-mpegurl", "audio/mpegurl", "text/plain", "*/*")) },
                                onExportM3u = { pendingM3uExport = it; m3uExportLauncher.launch("${it.name}.m3u8") },
                                transferMessage = playlistTransferMessage
                            )
                            is PlaylistTabContent.Tracks -> {
                                val tracks = remember(content.playlistId, playlists, allTracks, favorites, statsVersion) {
                                    viewModel.getPlaylistTracks(content.playlistId, allTracks)
                                }
                                SongLazyColumn(
                                    songs = tracks,
                                    viewModel = viewModel,
                                    onTrackLongClick = { editingTrack = it },
                                    onFavoriteClick = { viewModel.toggleFavorite(it.uri.toString()) },
                                    onPlayAction = { ctx, list, idx -> viewModel.playAllTrack(ctx, list, idx) },
                                    onAddToPlaylist = { showPlaylistPicker = it },
                                    onEnqueueEnd = { viewModel.enqueueAtEnd(it) },
                                    onEnqueueNext = { viewModel.enqueueNext(it) },
                                    onRemoveFromPlaylist = { index: Int ->
                                        val uri = tracks[index].uri
                                        viewModel.removeTrackFromPlaylist(
                                            content.playlistId,
                                            uri.toString(),
                                            occurrence = tracks.take(index).count { it.uri == uri }
                                        )
                                    }.takeIf { playlists.any { it.id == content.playlistId && it.smartQuery == null } }
                                )
                            }
                        }
                        "recommendations" -> {
                            LaunchedEffect(Unit) { viewModel.loadRecommendations() }
                            RecommendationsTab(
                                recommendations = recommendations,
                                isLoading = isLoadingRecommendations,
                                error = recommendationError,
                                lastUpdated = lastRecommendationUpdate,
                                onRefresh = { viewModel.refreshRecommendations() }
                            )
                        }
                        "artists" -> {
                            if (selectedArtist == null) {
                                val filteredArtists = remember(artistMap, favorites, showFavoritesOnly, normalizedQuery, searchIndex) {
                                    if (showFavoritesOnly || normalizedQuery.isNotEmpty()) artistMap.filter { (_, tracks) -> tracks.any(::isShown) } else artistMap
                                }
                                LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    items(filteredArtists.keys.toList()) { artistName ->
                                        val associatedTracks = filteredArtists[artistName] ?: emptyList()
                                        Row(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0x12FFFFFF)).clickable { selectedArtist = artistName }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                            ArtistGridIcon(tracks = associatedTracks, modifier = Modifier.size(48.dp))
                                            Spacer(modifier = Modifier.width(16.dp))
                                            Column {
                                                Text(text = artistName, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                                                Spacer(modifier = Modifier.height(2.dp))
                                                Text(text = "アーティスト • ${associatedTracks.size}曲", color = Color.LightGray, fontSize = 13.sp)
                                            }
                                        }
                                    }
                                }
                            } else {
                                val filteredSongs = remember(artistMap, selectedArtist, favorites, showFavoritesOnly, normalizedQuery, searchIndex, sortMode) {
                                    sortTracks((artistMap[selectedArtist] ?: emptyList()).filter(::isShown))
                                }
                                SongListHeader(isShuffleMode, repeatMode, viewModel)
                                SongLazyColumn(songs = filteredSongs, viewModel = viewModel, onTrackLongClick = { editingTrack = it }, onFavoriteClick = { viewModel.toggleFavorite(it.uri.toString()) }, onPlayAction = { ctx, list, idx -> viewModel.playArtistTrack(ctx, list, idx) }, onAddToPlaylist = { showPlaylistPicker = it }, onEnqueueEnd = { viewModel.enqueueAtEnd(it) }, onEnqueueNext = { viewModel.enqueueNext(it) })
                            }
                        }
                        "albums" -> {
                            if (selectedAlbum == null) {
                                val filteredAlbums = remember(albumMap, favorites, showFavoritesOnly, normalizedQuery, searchIndex) {
                                    if (showFavoritesOnly || normalizedQuery.isNotEmpty()) albumMap.filter { (_, tracks) -> tracks.any(::isShown) } else albumMap
                                }
                                LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    items(filteredAlbums.keys.toList()) { albumName ->
                                        val associatedTracks = filteredAlbums[albumName] ?: emptyList()
                                        val firstTrack = associatedTracks.firstOrNull()
                                        Row(modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0x12FFFFFF)).clickable { selectedAlbum = albumName }.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                                            Surface(modifier = Modifier.size(48.dp), shape = RoundedCornerShape(6.dp), color = Color(0x22FFFFFF)) {
                                                Box(contentAlignment = Alignment.Center) {
                                                    val art = firstTrack?.let { rememberAlbumArtThumbnail(context, it) }
                                                    if (art != null) AsyncImage(model = art, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                                                    else Icon(Icons.Default.MusicNote, contentDescription = null, tint = Color.White)
                                                }
                                            }
                                            Spacer(modifier = Modifier.width(16.dp))
                                            Column {
                                                Text(text = albumName, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                Spacer(modifier = Modifier.height(2.dp))
                                                Text(text = "${firstTrack?.artist ?: "不明"} • ${associatedTracks.size}曲", color = Color.LightGray, fontSize = 13.sp)
                                            }
                                        }
                                    }
                                }
                            } else {
                                val filteredSongs = remember(albumMap, selectedAlbum, favorites, showFavoritesOnly, normalizedQuery, searchIndex, sortMode) {
                                    sortTracks((albumMap[selectedAlbum] ?: emptyList()).filter(::isShown))
                                }
                                SongListHeader(isShuffleMode, repeatMode, viewModel)
                                SongLazyColumn(songs = filteredSongs, viewModel = viewModel, onTrackLongClick = { editingTrack = it }, onFavoriteClick = { viewModel.toggleFavorite(it.uri.toString()) }, onPlayAction = { ctx, list, idx -> viewModel.playAlbumTrack(ctx, list, idx) }, onAddToPlaylist = { showPlaylistPicker = it }, onEnqueueEnd = { viewModel.enqueueAtEnd(it) }, onEnqueueNext = { viewModel.enqueueNext(it) })
                            }
                        }
                        else -> {
                            SongLazyColumn(songs = allSongsList, viewModel = viewModel, onTrackLongClick = { editingTrack = it }, onFavoriteClick = { viewModel.toggleFavorite(it.uri.toString()) }, onPlayAction = { ctx, list, idx -> viewModel.playAllTrack(ctx, list, idx) }, onAddToPlaylist = { showPlaylistPicker = it }, onEnqueueEnd = { viewModel.enqueueAtEnd(it) }, onEnqueueNext = { viewModel.enqueueNext(it) })
                        }
                        }
                    }
                }
            }
        }

        if (editingTrack != null) {
            TrackEditDialog(track = editingTrack!!, viewModel = viewModel, onDismiss = { editingTrack = null })
        }
        if (showPlaylistPicker != null) {
            PlaylistPickerDialog(viewModel = viewModel, track = showPlaylistPicker!!, onDismiss = { showPlaylistPicker = null })
        }
        if (showCreatePlaylist) {
            CreatePlaylistDialog(viewModel = viewModel, onDismiss = { showCreatePlaylist = false })
        }
        if (creatingSmartPlaylist) {
            SmartPlaylistEditorDialog(
                existing = null,
                onDismiss = { creatingSmartPlaylist = false },
                onSave = { name, query, _ -> viewModel.createSmartPlaylist(name, query) }
            )
        }
        showSmartPlaylistEditor?.let { playlist ->
            SmartPlaylistEditorDialog(
                existing = playlist,
                onDismiss = { showSmartPlaylistEditor = null },
                onSave = { name, query, id -> viewModel.createSmartPlaylist(name, query, id) }
            )
        }
        m3uImportBytes?.let { bytes ->
            M3uImportDialog(
                bytes = bytes,
                fileName = m3uImportName,
                tracks = allTracks,
                playlists = playlists,
                onDismiss = { m3uImportBytes = null },
                onImport = { name, uris, replaceId ->
                    viewModel.savePlaylist(Playlist(id = replaceId ?: java.util.UUID.randomUUID().toString(), name = name, trackUris = uris))
                    playlistTransferMessage = "M3Uを取り込みました（${uris.size}件）"
                }
            )
        }
    }
}

@Composable
private fun RecommendationAlbumArt(url: String?, modifier: Modifier) {
    var bitmap by remember(url) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(url) {
        if (url == null) return@LaunchedEffect
        Log.d("FLACtify", "Downloading album art: $url")
        withContext(Dispatchers.IO) {
            var connection: java.net.HttpURLConnection? = null
            try {
                connection = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                connection.connectTimeout = 5000
                connection.readTimeout = 5000
                connection.connect()
                val code = connection.responseCode
                Log.d("FLACtify", "Album art HTTP $code for $url")
                if (code == 200) {
                    val inputStream = connection.inputStream
                    val decoded = BitmapFactory.decodeStream(inputStream)
                    inputStream.close()
                    Log.d("FLACtify", "Album art decoded: ${decoded != null}, ${decoded?.width}x${decoded?.height}")
                    bitmap = decoded
                }
            } catch (e: Exception) {
                Log.e("FLACtify", "Album art download failed: ${e::class.simpleName}: ${e.message}")
            } finally {
                connection?.disconnect()
            }
        }
    }

    Box(contentAlignment = Alignment.Center, modifier = modifier) {
        if (bitmap != null) {
            Image(bitmap = bitmap!!.asImageBitmap(), contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Icon(Icons.Default.MusicNote, contentDescription = null, tint = Color.White, modifier = Modifier.size(24.dp))
        }
    }
}

@Composable
private fun RecommendationsTab(
    recommendations: List<RecommendedTrack>,
    isLoading: Boolean,
    error: String?,
    lastUpdated: Long,
    onRefresh: () -> Unit
) {
    val context = LocalContext.current

    if (isLoading) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                CircularProgressIndicator(color = Color(0xFF1DB954))
                Text("おすすめを取得中…", color = Color.LightGray, fontSize = 13.sp)
            }
        }
        return
    }

    if (error == "NEEDS_MORE_DATA") {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Default.MusicNote, contentDescription = null, tint = Color(0x44FFFFFF), modifier = Modifier.size(48.dp))
                Text("5曲以上再生すると\nおすすめが表示されます", color = Color.Gray, fontSize = 14.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            }
        }
        return
    }

    if (error == "NETWORK_ERROR") {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Default.Warning, contentDescription = null, tint = Color(0x66FFFFFF), modifier = Modifier.size(36.dp))
                Text("ネットワークに接続できません\nWiFi/モバイルデータを確認してください", color = Color.LightGray, fontSize = 14.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                Button(onClick = onRefresh, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1DB954)), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp)) {
                    Text("再試行", color = Color.White)
                }
            }
        }
        return
    }

    if (error != null && recommendations.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Icon(Icons.Default.Info, contentDescription = null, tint = Color(0x66FFFFFF), modifier = Modifier.size(36.dp))
                Text(error, color = Color.LightGray, fontSize = 14.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                Button(onClick = onRefresh, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1DB954)), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp)) {
                    Text("再試行", color = Color.White)
                }
            }
        }
        return
    }

    if (recommendations.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("おすすめが見つかりませんでした", color = Color.Gray, fontSize = 14.sp)
                Button(onClick = onRefresh, colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1DB954)), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp)) {
                    Text("更新", color = Color.White)
                }
            }
        }
        return
    }

    val grouped = recommendations.groupBy { it.sourceArtist }
    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (lastUpdated > 0) {
                    val dateStr = java.text.SimpleDateFormat("MM/dd HH:mm", java.util.Locale.US).format(java.util.Date(lastUpdated))
                    Text("最終更新: $dateStr", color = Color.Gray, fontSize = 11.sp)
                }
                TextButton(onClick = onRefresh, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)) {
                    Icon(Icons.Default.Refresh, contentDescription = "更新", tint = Color(0xFF1DB954), modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.width(4.dp))
                    Text("更新", color = Color(0xFF1DB954), fontSize = 12.sp)
                }
            }
        }

        grouped.forEach { (sourceArtist, tracks) ->
            item {
                val header = if (sourceArtist.startsWith("genre:")) {
                    val genre = sourceArtist.removePrefix("genre:")
                    "\"$genre\" ジャンルのおすすめ"
                } else {
                    "\"$sourceArtist\" が好きなあなたに"
                }
                Text(
                    text = header,
                    color = Color.White,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(vertical = 8.dp)
                )
            }
            items(tracks) { track ->
                Row(
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0x12FFFFFF)).padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Surface(modifier = Modifier.size(48.dp), shape = RoundedCornerShape(6.dp), color = Color(0x22FFFFFF)) {
                        RecommendationAlbumArt(url = track.albumArtUrl, modifier = Modifier.fillMaxSize())
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = track.title, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(text = track.artist, color = Color.LightGray, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}

@Composable
private fun PlaylistsTab(
    viewModel: PlayerViewModel,
    playlists: List<Playlist>,
    allTracks: List<TrackData>,
    favorites: Set<String>,
    statsVersion: Long,
    onShowPlaylist: (String) -> Unit,
    onCreatePlaylist: () -> Unit,
    onCreateSmartPlaylist: () -> Unit,
    onEditSmartPlaylist: (Playlist) -> Unit,
    onImportM3u: () -> Unit,
    onExportM3u: (Playlist) -> Unit,
    transferMessage: String?
) {
    var deleting by remember { mutableStateOf<Playlist?>(null) }
    deleting?.let { playlist ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("プレイリストを削除", color = Color.White, fontWeight = FontWeight.Bold) },
            text = { Text("「${playlist.name}」を削除しますか？曲のファイルは削除されません。", color = Color.White) },
            confirmButton = {
                TextButton(onClick = { viewModel.deletePlaylist(playlist.id); deleting = null }) {
                    Text("削除", color = Color(0xFFFF5252))
                }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("キャンセル", color = Color.White) } },
            containerColor = Color(0xFF1E1E1E), shape = RoundedCornerShape(16.dp)
        )
    }
    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0x12FFFFFF)).clickable { onCreatePlaylist() }.padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.Add, contentDescription = null, tint = Color(0xFF1DB954), modifier = Modifier.size(24.dp))
                    Spacer(modifier = Modifier.width(12.dp))
                    Text("新しいプレイリスト", color = Color(0xFF1DB954), fontSize = 16.sp, fontWeight = FontWeight.Medium)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onCreateSmartPlaylist) { Text("スマートプレイリスト") }
                    OutlinedButton(onClick = onImportM3u) { Text("M3Uを読み込む") }
                }
                transferMessage?.let { Text(it, color = Color(0xCCFFFFFF), fontSize = 12.sp) }
            }
        }
        if (playlists.isEmpty()) {
            item {
                Box(modifier = Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                    Text("プレイリストがありません", color = Color.Gray, fontSize = 14.sp)
                }
            }
        } else {
            items(playlists) { playlist ->
                Row(
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0x12FFFFFF)).clickable { onShowPlaylist(playlist.id) }.padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Default.PlaylistPlay, contentDescription = null, tint = Color.White, modifier = Modifier.size(32.dp))
                    Spacer(modifier = Modifier.width(12.dp))
                    val trackCount = remember(playlist, allTracks, favorites, statsVersion) {
                        viewModel.getPlaylistTracks(playlist.id, allTracks).size
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(text = playlist.name, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        Text(text = "${trackCount}曲", color = Color.LightGray, fontSize = 13.sp)
                    }
                    if (playlist.smartQuery != null) {
                        IconButton(onClick = { onEditSmartPlaylist(playlist) }) {
                            Icon(Icons.Default.Edit, contentDescription = "編集", tint = Color(0xAAFFFFFF), modifier = Modifier.size(20.dp))
                        }
                    }
                    IconButton(onClick = { onExportM3u(playlist) }) {
                        Icon(Icons.Default.FileUpload, contentDescription = "M3Uを書き出す", tint = Color(0xAAFFFFFF), modifier = Modifier.size(20.dp))
                    }
                    IconButton(onClick = { deleting = playlist }) {
                        Icon(Icons.Default.Delete, contentDescription = "削除", tint = Color(0x66FFFFFF), modifier = Modifier.size(20.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun PlaylistPickerDialog(viewModel: PlayerViewModel, track: TrackData, onDismiss: () -> Unit) {
    val allPlaylists by viewModel.playlists.collectAsState()
    // A smart playlist picks its tracks by its conditions, so adding one would do nothing.
    val playlists = allPlaylists.filter { it.smartQuery == null }
    var showNewPlaylist by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("プレイリストに追加", color = Color.White, fontWeight = FontWeight.Bold) },
        text = {
            Column {
                if (playlists.isEmpty() && !showNewPlaylist) {
                    Text("プレイリストがありません", color = Color.Gray)
                }
                playlists.forEach { p ->
                    Row(
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { viewModel.addTrackToPlaylist(p.id, track.uri.toString()); onDismiss() }.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Default.PlaylistPlay, contentDescription = null, tint = Color.White, modifier = Modifier.size(20.dp))
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(p.name, color = Color.White)
                    }
                }
                if (showNewPlaylist) {
                    var name by remember { mutableStateOf("") }
                    OutlinedTextField(
                        value = name, onValueChange = { name = it },
                        label = { Text("プレイリスト名") },
                        colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White),
                        singleLine = true, modifier = Modifier.fillMaxWidth()
                    )
                    Button(onClick = { if (name.isNotBlank()) { viewModel.createPlaylist(name); viewModel.addTrackToPlaylist(viewModel.playlists.value.lastOrNull()?.id ?: "", track.uri.toString()); onDismiss() } }) {
                        Text("作成して追加", color = Color.White)
                    }
                } else {
                    TextButton(onClick = { showNewPlaylist = true }) { Text("新しいプレイリストを作成", color = Color(0xFF1DB954)) }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("閉じる", color = Color.White) } },
        containerColor = Color(0xFF1E1E1E), shape = RoundedCornerShape(16.dp)
    )
}

@Composable
private fun CreatePlaylistDialog(viewModel: PlayerViewModel, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新しいプレイリスト", color = Color.White, fontWeight = FontWeight.Bold) },
        text = {
            OutlinedTextField(
                value = name, onValueChange = { name = it },
                label = { Text("プレイリスト名") },
                colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White, focusedLabelColor = Color(0xFF1DB954), unfocusedLabelColor = Color.Gray),
                singleLine = true, modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(onClick = { if (name.isNotBlank()) { viewModel.createPlaylist(name); onDismiss() } }, enabled = name.isNotBlank()) {
                Text("作成", color = Color.White)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("キャンセル", color = Color.White) } },
        containerColor = Color(0xFF1E1E1E), shape = RoundedCornerShape(16.dp)
    )
}

@Composable
private fun SongListHeader(isShuffleMode: Boolean, repeatMode: Int, viewModel: PlayerViewModel) {
    Row(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { viewModel.toggleShuffle() }) {
            Icon(Icons.Default.Shuffle, contentDescription = "シャッフル", tint = if (isShuffleMode) Color(0xFF1DB954) else Color.White)
        }
        IconButton(onClick = { viewModel.toggleRepeat() }) {
            Icon(Icons.Default.Repeat, contentDescription = "リピート", tint = if (repeatMode != 0) Color(0xFF1DB954) else Color.White)
        }
        Text(
            text = when { isShuffleMode -> "ランダム"; repeatMode == 1 -> "全曲ループ"; repeatMode == 2 -> "1曲キープ"; else -> "通常再生" },
            color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(end = 12.dp, start = 4.dp)
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SongLazyColumn(
    songs: List<TrackData>, viewModel: PlayerViewModel,
    onTrackLongClick: (TrackData) -> Unit, onFavoriteClick: (TrackData) -> Unit,
    onPlayAction: (Context, List<TrackData>, Int) -> Unit, onAddToPlaylist: (TrackData) -> Unit,
    onEnqueueEnd: (TrackData) -> Unit, onEnqueueNext: (TrackData) -> Unit,
    /** Takes the row's index; null where the list is not a playlist that the user filled. */
    onRemoveFromPlaylist: ((Int) -> Unit)? = null
) {
    val context = LocalContext.current
    val favorites by viewModel.favorites.collectAsState()
    val playbackQueue by viewModel.playbackQueue.collectAsState()
    LazyColumn(modifier = Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 32.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        itemsIndexed(songs) { idx, trackData ->
            var showQueueMenu by remember(trackData.uri) { mutableStateOf(false) }
            Row(
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0x12FFFFFF))
                    .combinedClickable(
                        onClick = { onPlayAction(context, songs, idx) },
                        onLongClick = { onTrackLongClick(trackData) }
                    )
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(modifier = Modifier.size(48.dp), shape = RoundedCornerShape(6.dp), color = Color(0x22FFFFFF)) {
                    Box(contentAlignment = Alignment.Center) {
                        val songArt = rememberAlbumArtThumbnail(context, trackData)
                        if (songArt != null) AsyncImage(model = songArt, contentDescription = null, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                        else Icon(Icons.Default.MusicNote, contentDescription = null, tint = Color.White)
                    }
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = trackData.title, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(text = trackData.artist, color = Color.LightGray, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                // ── Favorite button ──
                IconButton(onClick = { onFavoriteClick(trackData) }, modifier = Modifier.size(36.dp)) {
                    Icon(
                        if (favorites.contains(trackData.uri.toString())) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                        contentDescription = "お気に入り",
                        tint = if (favorites.contains(trackData.uri.toString())) Color(0xFF1DB954) else Color(0x44FFFFFF),
                        modifier = Modifier.size(20.dp)
                    )
                }
                // ── Add to playlist button ──
                IconButton(onClick = { onAddToPlaylist(trackData) }, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Default.PlaylistAdd, contentDescription = "プレイリストに追加", tint = Color(0x44FFFFFF), modifier = Modifier.size(20.dp))
                }
                Box {
                    IconButton(onClick = { showQueueMenu = true }, modifier = Modifier.size(36.dp)) {
                        Icon(Icons.Default.QueueMusic, contentDescription = "再生キューに追加", tint = Color(0x44FFFFFF), modifier = Modifier.size(20.dp))
                    }
                    DropdownMenu(
                        expanded = showQueueMenu,
                        onDismissRequest = { showQueueMenu = false }
                    ) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    if (playbackQueue.shuffleEnabled) {
                                        "次に再生（シャッフル中は無効）"
                                    } else {
                                        "次に再生"
                                    }
                                )
                            },
                            enabled = !playbackQueue.shuffleEnabled && playbackQueue.currentIndex >= 0,
                            onClick = {
                                onEnqueueNext(trackData)
                                showQueueMenu = false
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("キューの最後に追加") },
                            onClick = {
                                onEnqueueEnd(trackData)
                                showQueueMenu = false
                            }
                        )
                        if (onRemoveFromPlaylist != null) {
                            DropdownMenuItem(
                                text = { Text("このプレイリストから外す") },
                                onClick = {
                                    showQueueMenu = false
                                    onRemoveFromPlaylist(idx)
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun tagEditFailureMessage(category: TagEditFailureCategory): String = when (category) {
    TagEditFailureCategory.UNSUPPORTED_FORMAT -> "この音源形式のタグ保存は未対応です。音源は変更されていません。"
    TagEditFailureCategory.READ_ACCESS -> "音源を読み取れません。フォルダのアクセス権を確認してください。"
    TagEditFailureCategory.WRITE_ACCESS -> "保存先への書き込みが許可されていません。フォルダを選び直して書き込みを許可してください。"
    TagEditFailureCategory.RECOVERY_COPY -> "復旧コピーを作成・確認できませんでした。音源は変更されていません。"
    TagEditFailureCategory.VERIFY_RESTORED -> "保存後の確認に失敗したため、元の音源を復元して確認しました。"
    TagEditFailureCategory.RECOVERY_REQUIRED -> "保存後の確認に失敗しました。復旧コピーを保持しています。"
    TagEditFailureCategory.SAVE_FAILED -> "タグの保存に失敗しました。音源への変更は確認できていません。"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrackEditDialog(track: TrackData, viewModel: PlayerViewModel, onDismiss: () -> Unit) {
    val isSavingMetadata by viewModel.isSavingMetadata.collectAsState()
    val canEditMetadata by viewModel.canEditMetadata.collectAsState()
    val tagEditFailureCategory by viewModel.tagEditFailureCategory.collectAsState()
    val context = LocalContext.current
    var formatAvailability by remember(track.uri) { mutableStateOf<TagEditFailureCategory?>(null) }
    var formatCheckComplete by remember(track.uri) { mutableStateOf(false) }
    var title by remember { mutableStateOf(track.title) }
    var artist by remember { mutableStateOf(track.artist) }
    var album by remember { mutableStateOf(track.album) }
    var trackNumber by remember { mutableStateOf(track.trackNumber ?: "") }
    var genre by remember { mutableStateOf(track.genre ?: "") }
    var year by remember { mutableStateOf(track.year ?: "") }
    var composer by remember { mutableStateOf(track.composer ?: "") }
    var albumArtist by remember { mutableStateOf(track.albumArtist ?: "") }
    var discNumber by remember { mutableStateOf(track.discNumber ?: "") }
    var comment by remember { mutableStateOf(track.comment ?: "") }
    var selectBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var artworkSelectionError by remember { mutableStateOf(false) }
    val savedCoverBytes = rememberAlbumArtThumbnail(context, track) ?: track.albumArtBytes
    val savedCover = remember(savedCoverBytes) {
        savedCoverBytes?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
    }
    val imageScope = rememberCoroutineScope()
    var isLoadingImage by remember { mutableStateOf(false) }

    LaunchedEffect(track.uri, canEditMetadata) {
        formatCheckComplete = false
        viewModel.clearTagEditFailure()
        formatAvailability = viewModel.tagEditAvailability(context, track.uri)
        formatCheckComplete = true
    }

    val imagePickerLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        uri?.let { selectedUri ->
            isLoadingImage = true
            imageScope.launch {
                val bitmap = withContext(Dispatchers.IO) {
                    runCatching {
                        decodeArtworkBitmap(openInput = { context.contentResolver.openInputStream(selectedUri) })
                    }.getOrNull()
                }
                selectBitmap = bitmap
                artworkSelectionError = bitmap == null
                isLoadingImage = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!isSavingMetadata) onDismiss() },
        title = { Text("楽曲情報の編集", color = Color.White, fontWeight = FontWeight.Bold) },
        text = {
            Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                tagEditFailureCategory?.let { category ->
                    Text(tagEditFailureMessage(category), color = Color(0xFFFF5252), fontSize = 13.sp)
                }
                if (artworkSelectionError) {
                    Text("画像を読み込めません。別の画像を選んでください。", color = Color(0xFFFFC107), fontSize = 12.sp)
                }
                if (!canEditMetadata) {
                    Text(
                        "このフォルダは読み取り専用です。タグを保存するには、フォルダをもう一度選択して書き込み権限を許可してください。",
                        color = Color(0xFFFFC107),
                        fontSize = 12.sp
                    )
                } else if (!formatCheckComplete) {
                    Text("音源形式を確認しています…", color = Color.LightGray, fontSize = 12.sp)
                } else if (formatAvailability != null) {
                    Text(
                        tagEditFailureMessage(formatAvailability!!),
                        color = Color(0xFFFFC107),
                        fontSize = 12.sp
                    )
                }
                Box(modifier = Modifier.size(120.dp).clip(RoundedCornerShape(8.dp)).clickable { imagePickerLauncher.launch("image/*") }.background(Color(0x33FFFFFF)), contentAlignment = Alignment.Center) {
                    val bitmapToShow = selectBitmap ?: savedCover
                    if (bitmapToShow != null) Image(bitmap = bitmapToShow.asImageBitmap(), contentDescription = "ジャケット写真", modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    else Text("画像をタップして変更", color = Color.White, fontSize = 12.sp, style = androidx.compose.ui.text.TextStyle(textAlign = androidx.compose.ui.text.style.TextAlign.Center))
                }
                OutlinedTextField(value = title, onValueChange = { title = it }, label = { Text("曲名") }, colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White, focusedLabelColor = Color(0xFF1DB954), unfocusedLabelColor = Color.Gray), modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(value = artist, onValueChange = { artist = it }, label = { Text("アーティスト") }, colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White, focusedLabelColor = Color(0xFF1DB954), unfocusedLabelColor = Color.Gray), modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(value = album, onValueChange = { album = it }, label = { Text("アルバム") }, colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White, focusedLabelColor = Color(0xFF1DB954), unfocusedLabelColor = Color.Gray), modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(value = albumArtist, onValueChange = { albumArtist = it }, label = { Text("アルバムアーティスト") }, colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White, focusedLabelColor = Color(0xFF1DB954), unfocusedLabelColor = Color.Gray), modifier = Modifier.fillMaxWidth(), singleLine = true)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = trackNumber, onValueChange = { trackNumber = it }, label = { Text("トラック番号") }, colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White, focusedLabelColor = Color(0xFF1DB954), unfocusedLabelColor = Color.Gray), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.width(150.dp), singleLine = true)
                    OutlinedTextField(value = discNumber, onValueChange = { discNumber = it }, label = { Text("ディスク番号") }, colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White, focusedLabelColor = Color(0xFF1DB954), unfocusedLabelColor = Color.Gray), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.weight(1f), singleLine = true)
                }
                OutlinedTextField(value = genre, onValueChange = { genre = it }, label = { Text("ジャンル") }, colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White, focusedLabelColor = Color(0xFF1DB954), unfocusedLabelColor = Color.Gray), modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(value = year, onValueChange = { year = it }, label = { Text("年") }, colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White, focusedLabelColor = Color(0xFF1DB954), unfocusedLabelColor = Color.Gray), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(value = composer, onValueChange = { composer = it }, label = { Text("作曲者") }, colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White, focusedLabelColor = Color(0xFF1DB954), unfocusedLabelColor = Color.Gray), modifier = Modifier.fillMaxWidth(), singleLine = true)
                OutlinedTextField(value = comment, onValueChange = { comment = it }, label = { Text("コメント") }, colors = OutlinedTextFieldDefaults.colors(focusedTextColor = Color.White, unfocusedTextColor = Color.White, focusedLabelColor = Color(0xFF1DB954), unfocusedLabelColor = Color.Gray), modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 3)
            }
        },
        confirmButton = {
            Button(
                onClick = { viewModel.updateTrackTags(context = context, trackUri = track.uri, title = title, artist = artist, album = album, trackNumber = trackNumber, genre = genre.takeIf { it.isNotBlank() }, year = year.takeIf { it.isNotBlank() }, composer = composer.takeIf { it.isNotBlank() }, albumArtist = albumArtist.takeIf { it.isNotBlank() }, discNumber = discNumber.takeIf { it.isNotBlank() }, comment = comment.takeIf { it.isNotBlank() }, artworkBitmap = selectBitmap) { if (it) onDismiss() } },
                enabled = !isSavingMetadata && !isLoadingImage && canEditMetadata && formatCheckComplete && formatAvailability == null,
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF1DB954))
            ) {
                if (isSavingMetadata) CircularProgressIndicator(modifier = Modifier.size(20.dp), color = Color.White, strokeWidth = 2.dp)
                else Text("保存", color = Color.White)
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !isSavingMetadata) { Text("キャンセル", color = Color.White) } },
        containerColor = Color(0xFF1E1E1E), shape = RoundedCornerShape(16.dp)
    )
}

@Composable
private fun FilterChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val bg = if (selected) Color(0xFF1DB954) else Color(0x33FFFFFF)
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(20.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp)
    ) {
        Text(
            text = label, color = Color.White, fontWeight = FontWeight.Medium, fontSize = 13.sp,
            maxLines = 1, softWrap = false
        )
    }
}

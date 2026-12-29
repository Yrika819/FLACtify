package com.flactify.viewmodel

import android.content.Context

class UserLibraryController internal constructor(
    private val libraryManager: LibraryManager
) {
    constructor(context: Context) : this(LibraryManager(context))

    fun getFavorites(): Set<String> = libraryManager.getFavorites()

    fun toggleFavorite(uri: String) = libraryManager.toggleFavorite(uri)

    fun getPlaylists(): List<Playlist> = libraryManager.getPlaylists()

    fun savePlaylist(playlist: Playlist) = libraryManager.savePlaylist(playlist)

    fun deletePlaylist(id: String) = libraryManager.deletePlaylist(id)

    fun addTrackToPlaylist(playlistId: String, uri: String) =
        libraryManager.addTrackToPlaylist(playlistId, uri)

    fun removeTrackFromPlaylist(playlistId: String, uri: String, occurrence: Int) =
        libraryManager.removeTrackFromPlaylist(playlistId, uri, occurrence)

    fun getPlaylistTracks(playlistId: String, allTracks: List<TrackData>): List<TrackData> {
        val playlist = getPlaylists().find { it.id == playlistId } ?: return emptyList()
        playlist.smartQuery?.let {
            val stats = getAllStats()
            return it.filter(
                allTracks,
                SmartPlaylistContext(
                    favorites = getFavorites(),
                    playCounts = stats.mapValues { entry -> entry.value.playCount },
                    lastPlayed = stats.mapValues { entry -> entry.value.lastPlayed }
                )
            )
        }
        val byUri = indexOf(allTracks)
        return playlist.trackUris.mapNotNull { byUri[it] }
    }

    /** The playlist tab asks for one playlist after another with the same library. */
    private class UriIndex(val tracks: List<TrackData>) {
        val byUri = tracks.associateBy { it.uri.toString() }
    }

    @Volatile private var uriIndex: UriIndex? = null

    private fun indexOf(allTracks: List<TrackData>): Map<String, TrackData> {
        val index = uriIndex?.takeIf { it.tracks === allTracks } ?: UriIndex(allTracks).also { uriIndex = it }
        return index.byUri
    }

    fun getCacheDirSize(): Long = libraryManager.getCacheDirSize()

    fun clearCache() = libraryManager.clearCache()

    fun recordPlay(uri: String) = libraryManager.recordPlay(uri)

    fun recordSkip(uri: String) = libraryManager.recordSkip(uri)

    fun getAllStats(): Map<String, LibraryManager.PlayStats> = libraryManager.getAllStats()

    fun getStatsFor(uri: String): LibraryManager.PlayStats = libraryManager.getStatsFor(uri)

    fun createBackup(): String = libraryManager.createBackup()

    fun restoreBackup(json: String): Boolean = libraryManager.restoreBackup(json)

    fun mergeBackup(json: String): Boolean = libraryManager.mergeBackup(json)

    fun pendingRestorePreview(): LibraryBackupPreview? = libraryManager.pendingRestorePreview()

    fun retryPendingRestore(): Boolean = libraryManager.retryPendingRestore()

    fun discardPendingRestore() = libraryManager.discardPendingRestore()
}

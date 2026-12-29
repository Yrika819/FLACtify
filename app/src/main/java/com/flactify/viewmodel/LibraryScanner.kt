package com.flactify.viewmodel

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import android.media.MediaMetadataRetriever
import android.util.AtomicFile

data class LibraryCacheSnapshot(val folderUri: Uri, val tracks: List<TrackData>)

data class LibraryScanResult(
    val tracks: List<TrackData>,
    val files: List<DocumentFile>,
    val changed: Boolean,
    val failedFiles: List<String> = emptyList(),
    val scanSucceeded: Boolean = true,
    val failure: Exception? = null
) {
    /**
     * Whether [tracks] may replace the current library. [scanSucceeded] means that every document
     * was read; a folder in which only some documents failed is still usable, and [failedFiles]
     * lists what is missing or shown from the cache. An unreadable folder, or one in which no
     * document could be read, never replaces the library.
     */
    val hasUsableLibrary: Boolean
        get() = scanSucceeded || (failedFiles.size in 1 until files.size && tracks.isNotEmpty())
}

data class LibraryScanProgress(
    val total: Int,
    val completed: Int,
    val currentFile: String,
    val failedFiles: List<String>,
    /**
     * Set now and then while new documents are being read: everything read so far plus the previous
     * entries of documents that were not reached yet. It was already handed to the cache writer, so
     * an interrupted scan continues from here instead of starting over.
     */
    val checkpoint: List<TrackData>? = null
)

private data class SeekableMetadata(
    val title: String,
    val artist: String,
    val album: String,
    val trackNumber: String?,
    val genre: String?,
    val year: String?,
    val composer: String?,
    val albumArtist: String?,
    val discNumber: String?,
    val comment: String?,
    val replayGain: com.flactify.audio.ReplayGainTags
)

/** One row of a folder listing: everything the scan needs to know before opening the document. */
private class ListedDocument(
    val uri: Uri,
    val name: String?,
    val lastModified: Long,
    val size: Long
)

/**
 * A document found by the folder walk together with its display name. Reading the name is a SAF
 * provider query, so it is taken once here and reused for sorting, progress and metadata. A name
 * that could not be read is kept as [nameFailure]: it concerns one document, not the whole walk.
 * [listed] is present when the folder was read in one query; [file] then needs no provider call.
 */
private class CandidateFile(
    val file: DocumentFile,
    val name: String?,
    val nameFailure: Exception? = null,
    private val listed: ListedDocument? = null
) {
    val uri: Uri get() = listed?.uri ?: file.uri
    fun lastModified(): Long = listed?.lastModified ?: file.lastModified()
    fun length(): Long = listed?.size ?: file.length()
}

/** [failedFolders] could not be listed, so documents missing from [candidates] may still exist. */
private class FolderWalk(val candidates: List<CandidateFile>, val failedFolders: List<String> = emptyList())

class LibraryScanner(
    private val metadataExtractor: TrackMetadataExtractor?,
    private val migrationWrite: (File, ByteArray) -> Unit = { file, bytes -> file.writeBytes(bytes) },
    private val migrationVerify: (File, ByteArray) -> Boolean = { file, bytes -> file.readBytes().contentEquals(bytes) }
) {
    /** Differential validation used by normal startup and folder-switch scans. */
    suspend fun scan(
        context: Context,
        folderUri: Uri,
        cachedTracks: List<TrackData>,
        onProgress: (LibraryScanProgress) -> Unit = {},
        shouldPersist: () -> Boolean = { true },
        persistIfCurrent: ((List<TrackData>) -> Unit)? = null
    ): LibraryScanResult = scanInternal(
        context, folderUri, cachedTracks, cachedTracks, onProgress, shouldPersist, persistIfCurrent
    )

    /**
     * Explicit recovery path for a user-facing “rescan all” action. It deliberately discards
     * cache entries for this invocation, refreshing metadata and format hints for every document.
     * The caller owns any UI action that invokes it; normal scans remain incremental. This is
     * required when provider mtime and size metadata are insufficient to identify replacements.
     * [previousTracks] is never reused for a readable document; it only keeps the entry of a
     * document that cannot be read this time.
     */
    suspend fun fullRescan(
        context: Context,
        folderUri: Uri,
        onProgress: (LibraryScanProgress) -> Unit = {},
        shouldPersist: () -> Boolean = { true },
        persistIfCurrent: ((List<TrackData>) -> Unit)? = null,
        previousTracks: List<TrackData> = emptyList()
    ): LibraryScanResult = scanInternal(
        context, folderUri, emptyList(), previousTracks, onProgress, shouldPersist, persistIfCurrent
    )

    private suspend fun scanInternal(
        context: Context,
        folderUri: Uri,
        reusableTracks: List<TrackData>,
        previousTracks: List<TrackData>,
        onProgress: (LibraryScanProgress) -> Unit,
        shouldPersist: () -> Boolean,
        persistIfCurrent: ((List<TrackData>) -> Unit)?
    ): LibraryScanResult = withContext(Dispatchers.IO) {
        runCatching { workDirectory(context) }
        val root = try {
            DocumentFile.fromTreeUri(context, folderUri)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withContext LibraryScanResult(emptyList(), emptyList(), false, scanSucceeded = false, failure = e)
        } ?: return@withContext LibraryScanResult(
            emptyList(), emptyList(), false, scanSucceeded = false,
            failure = SecurityException("Selected folder is no longer accessible")
        )
        try {
            if (!root.exists() || !root.isDirectory) {
                return@withContext LibraryScanResult(
                    emptyList(), emptyList(), false, scanSucceeded = false,
                    failure = SecurityException("Selected folder is unavailable")
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withContext LibraryScanResult(emptyList(), emptyList(), false, scanSucceeded = false, failure = e)
        }
        val walk = try {
            listFolder(context, folderUri) { ensureActive() }
                ?: FolderWalk(collectCandidateFiles(root) { ensureActive() })
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return@withContext LibraryScanResult(emptyList(), emptyList(), false, scanSucceeded = false, failure = e)
        }
        val candidates = walk.candidates
        val files = candidates.map { it.file }
        if (files.isEmpty() && walk.failedFolders.isNotEmpty()) {
            return@withContext LibraryScanResult(
                emptyList(), files, false, walk.failedFolders, scanSucceeded = false,
                failure = java.io.IOException("One or more folders could not be listed")
            )
        }
        if (files.isEmpty()) {
            val changed = reusableTracks.isNotEmpty()
            if (persistIfCurrent != null) {
                persistIfCurrent(emptyList())
            } else if (shouldPersist()) {
                saveCache(context, folderUri, emptyList())
            }
            return@withContext LibraryScanResult(emptyList(), files, changed)
        }

        val newParsedTracks = mutableListOf<TrackData>()
        val failedFiles = walk.failedFolders.toMutableList()
        val cachedMap = reusableTracks.associateBy { it.uri.toString() }
        val previousMap = if (previousTracks === reusableTracks) cachedMap else {
            previousTracks.associateBy { it.uri.toString() }
        }
        var hasChanges = false
        var cacheNeedsWrite = false
        var newlyRead = false
        val visited = HashSet<String>(candidates.size * 2)
        var uncheckpointed = 0
        var lastCheckpointNanos = System.nanoTime()

        fun persist(tracks: List<TrackData>) {
            if (persistIfCurrent != null) {
                persistIfCurrent(tracks)
            } else if (shouldPersist()) {
                saveCache(context, folderUri, tracks)
            }
        }

        // A failed document keeps its last good entry, including the old timestamp, so it stays
        // playable and the next scan tries to read it again.
        fun keepPrevious(uri: Uri, uriString: String, index: Int) {
            val previous = previousMap[uriString] ?: return
            previous.formatExtension?.let { metadataExtractor?.fileExtensionCache?.putIfAbsent(uri, it) }
            newParsedTracks.add(previous.copy(originalIndex = index))
        }

        for ((index, candidate) in candidates.withIndex()) {
            ensureActive()
            val file = candidate
            val fileName = candidate.name ?: ""
            if (candidate.nameFailure != null) {
                failedFiles.add("Unknown file: ${candidate.nameFailure.javaClass.simpleName}")
                runCatching { file.uri }.getOrNull()?.let {
                    visited += it.toString()
                    keepPrevious(it, it.toString(), index)
                }
                onProgress(LibraryScanProgress(files.size, index + 1, "", failedFiles.toList()))
                continue
            }
            val fileUriStr = try {
                file.uri.toString()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failedFiles.add(fileName.ifBlank { "Unknown file" })
                onProgress(LibraryScanProgress(files.size, index + 1, fileName, failedFiles.toList()))
                continue
            }
            visited += fileUriStr
            val cached = cachedMap[fileUriStr]
            val fileLastMod = try {
                file.lastModified()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failedFiles.add(fileName.ifBlank { fileUriStr })
                keepPrevious(file.uri, fileUriStr, index)
                onProgress(LibraryScanProgress(files.size, index + 1, fileName, failedFiles.toList()))
                continue
            }
            val fileSize = try {
                file.length().takeIf { it > 0L } ?: -1L
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                -1L
            }
            onProgress(LibraryScanProgress(files.size, index, fileName, failedFiles.toList()))

            // The detected container is persisted with each cached track. On a validation scan,
            // an unchanged document can therefore be reused without reopening the provider just
            // to sniff its first bytes. A missing hint is deliberately a cache miss: older cache
            // files and hand-built callers still receive the content-based detection path below.
            if (cached != null && isCacheEntryFresh(cached.lastModified, fileLastMod, cached.fileSize, fileSize) &&
                cached.formatExtension?.let(::isSupportedFormatExtension) == true
            ) {
                metadataExtractor?.fileExtensionCache?.set(file.uri, cached.formatExtension)
                newParsedTracks.add(cached.copy(originalIndex = index))
                continue
            }

            // Sniff even cache hits: a renamed container must get the same Media3 MIME hint
            // and audio-quality label as a correctly suffixed file. This is also the migration
            // path for cache entries written before formatExtension was persisted.
            val detectedExt = try {
                val stream = context.contentResolver.openInputStream(file.uri)
                    ?: throw java.io.IOException("Unable to open audio document for format detection")
                stream.use { AudioContainerDetector.sniff(it) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A provider read failure is not evidence that the file is unsupported. Keep
                // the last good library entry and make the incomplete scan visible to callers.
                failedFiles.add(fileName.ifBlank { fileUriStr })
                keepPrevious(file.uri, fileUriStr, index)
                onProgress(LibraryScanProgress(files.size, index + 1, fileName, failedFiles.toList()))
                continue
            }
            if (detectedExt == null) {
                // A successful read with an unknown signature is an unsupported/non-audio file.
                onProgress(LibraryScanProgress(files.size, index + 1, fileName, failedFiles.toList()))
                continue
            }
            metadataExtractor?.fileExtensionCache?.set(file.uri, detectedExt)

            if (cached != null && isCacheEntryFresh(cached.lastModified, fileLastMod, cached.fileSize, fileSize)) {
                val withFormat = cached.copy(
                    originalIndex = index,
                    formatExtension = detectedExt,
                    fileSize = fileSize.takeIf { it > 0L } ?: cached.fileSize
                )
                newParsedTracks.add(withFormat)
                cacheNeedsWrite = cacheNeedsWrite || cached.formatExtension != detectedExt ||
                    (cached.fileSize <= 0L && fileSize > 0L)
                continue
            }

            hasChanges = true
            try {
                Log.d("FLACtify", "Scanning new or changed file")
                var titleName = fileName.substringBeforeLast(".").ifBlank { "不明" }
                var artistName = ""
                var albumName = ""
                var trackNum: String? = null
                var genre: String? = null
                var year: String? = null
                var composer: String? = null
                var albumArtist: String? = null
                var discNumber: String? = null
                var comment: String? = null
                var artBytes: ByteArray? = null
                var replayGain = com.flactify.audio.ReplayGainTags.UNKNOWN

                val fileExt = detectedExt
                metadataExtractor?.fileExtensionCache?.set(file.uri, fileExt)

                var tempFile: File? = null
                var sourceCopied = false
                var usedSeekableDescriptor = false
                try {
                    if (usesSeekableDescriptor(fileSize)) {
                        val descriptorMetadata = readSeekableMetadata(
                            context,
                            file.uri,
                            fileExt,
                            titleName
                        ) ?: throw java.io.IOException("Unable to read oversized audio document through a seekable descriptor")
                        titleName = descriptorMetadata.title
                        artistName = descriptorMetadata.artist
                        albumName = descriptorMetadata.album
                        trackNum = descriptorMetadata.trackNumber
                        genre = descriptorMetadata.genre
                        year = descriptorMetadata.year
                        composer = descriptorMetadata.composer
                        albumArtist = descriptorMetadata.albumArtist
                        discNumber = descriptorMetadata.discNumber
                        comment = descriptorMetadata.comment
                        replayGain = descriptorMetadata.replayGain
                        sourceCopied = true
                        usedSeekableDescriptor = true
                    } else {
                        val scanFile = File.createTempFile("scan_", ".$fileExt", workDirectory(context))
                        tempFile = scanFile
                        val source = context.contentResolver.openInputStream(file.uri)
                            ?: throw java.io.IOException("Unable to open audio document")
                        source.use { input ->
                            FileOutputStream(scanFile).use { output -> AudioTagPrefix.copy(input, output, fileExt) }
                        }
                        sourceCopied = true

                        try {
                            val tag = AudioFileIO.read(scanFile).tag
                            replayGain = ReplayGainTagReader.fromTag(tag)
                            if (tag != null) {
                                tag.getFirst(FieldKey.TITLE).takeIf { it.isNotBlank() }?.let { titleName = it.trim() }
                                tag.getFirst(FieldKey.ARTIST).takeIf { it.isNotBlank() }?.let { artistName = it.trim() }
                                tag.getFirst(FieldKey.ALBUM).takeIf { it.isNotBlank() }?.let { albumName = it.trim() }
                                tag.getFirst(FieldKey.TRACK).takeIf { it.isNotBlank() }?.let { trackNum = it.trim() }
                                tag.getFirst(FieldKey.GENRE).takeIf { it.isNotBlank() }?.let { genre = it.trim() }
                                tag.getFirst(FieldKey.YEAR).takeIf { it.isNotBlank() }?.let { year = it.trim() }
                                tag.getFirst(FieldKey.COMPOSER).takeIf { it.isNotBlank() }?.let { composer = it.trim() }
                                tag.getFirst(FieldKey.ALBUM_ARTIST).takeIf { it.isNotBlank() }?.let { albumArtist = it.trim() }
                                tag.getFirst(FieldKey.DISC_NO).takeIf { it.isNotBlank() }?.let { discNumber = it.trim() }
                                tag.getFirst(FieldKey.COMMENT).takeIf { it.isNotBlank() }?.let { comment = it.trim() }
                                tag.firstArtwork?.let { artBytes = compactArtworkBytes(it.binaryData) }
                            }
                        } catch (e: Exception) {
                            // Opus tags are read below because jaudiotagger 3.0.1 has no Opus reader.
                            Log.d("FLACtify", "Primary tag reader did not recognize container")
                        }
                        if (fileExt == "opus") {
                            OpusTags.read(scanFile)?.let { tags ->
                                replayGain = ReplayGainTagReader.fromComments(tags)
                                tags["TITLE"]?.takeIf { it.isNotBlank() }?.let { titleName = it }
                                tags["ARTIST"]?.takeIf { it.isNotBlank() }?.let { artistName = it }
                                tags["ALBUM"]?.takeIf { it.isNotBlank() }?.let { albumName = it }
                                tags["TRACKNUMBER"]?.takeIf { it.isNotBlank() }?.let { trackNum = it }
                                tags["GENRE"]?.takeIf { it.isNotBlank() }?.let { genre = it }
                                tags["DATE"]?.takeIf { it.isNotBlank() }?.let { year = it }
                                tags["COMPOSER"]?.takeIf { it.isNotBlank() }?.let { composer = it }
                                tags["ALBUMARTIST"]?.takeIf { it.isNotBlank() }?.let { albumArtist = it }
                                tags["DISCNUMBER"]?.takeIf { it.isNotBlank() }?.let { discNumber = it }
                                tags["COMMENT"]?.takeIf { it.isNotBlank() }?.let { comment = it }
                                tags["METADATA_BLOCK_PICTURE"]?.let(OpusTags::decodePicture)?.let(::compactArtworkBytes)?.let { artBytes = it }
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.e("FLACtify", "Error reading tags", e)
                } finally {
                    tempFile?.delete()
                }

                if (!sourceCopied) {
                    failedFiles.add(fileName.ifBlank { fileUriStr })
                    keepPrevious(file.uri, fileUriStr, index)
                    onProgress(LibraryScanProgress(files.size, index + 1, fileName, failedFiles.toList()))
                    continue
                }

                if (!usedSeekableDescriptor && (artistName.isBlank() || albumName.isBlank())) {
                    val retriever = MediaMetadataRetriever()
                    try {
                        context.contentResolver.openFileDescriptor(file.uri, "r")?.use { fd ->
                            retriever.setDataSource(fd.fileDescriptor)
                            if (artistName.isBlank()) artistName =
                                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)?.trim() ?: ""
                            if (albumName.isBlank()) albumName =
                                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)?.trim() ?: ""
                            if (titleName == "不明") titleName =
                                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)?.trim() ?: "不明"
                            if (trackNum == null) trackNum =
                                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)?.trim()
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    } finally {
                        try {
                            retriever.release()
                        } catch (_: Exception) {
                        }
                    }
                }

                if (artistName.isBlank()) {
                    val rawName = fileName.substringBeforeLast(".")
                    if (rawName.contains(" - ")) {
                        val parts = rawName.split(" - ", limit = 2)
                        artistName = parts[0].trim()
                        if (titleName == "不明" || titleName == rawName) titleName = parts[1].trim()
                    }
                }

                newParsedTracks.add(
                    TrackData(
                        title = titleName,
                        artist = artistName.ifBlank { "不明なアーティスト" },
                        album = albumName.ifBlank { "不明なアルバム" },
                        trackNumber = trackNum,
                        genre = genre,
                        year = year,
                        composer = composer,
                        albumArtist = albumArtist,
                        discNumber = discNumber,
                        comment = comment,
                        originalIndex = index,
                        uri = file.uri,
                        albumArtBytes = artBytes,
                        lastModified = fileLastMod,
                        formatExtension = fileExt,
                        fileSize = fileSize,
                        replayGainTags = replayGain
                    )
                )
                newlyRead = true
                uncheckpointed++
            } catch (t: Throwable) {
                if (t is CancellationException) throw t
                if (t !is Exception) throw t
                Log.e("FLACtify", "Unable to read an audio document", t)
                failedFiles.add(fileName.ifBlank { fileUriStr })
                keepPrevious(file.uri, fileUriStr, index)
            }
            val checkpoint = if (
                uncheckpointed > 0 && index < candidates.lastIndex &&
                (uncheckpointed >= CHECKPOINT_TRACKS ||
                    System.nanoTime() - lastCheckpointNanos >= CHECKPOINT_INTERVAL_NANOS)
            ) {
                val pending = previousMap.filterKeys { it !in visited }.values
                (newParsedTracks + pending).also {
                    persist(it)
                    uncheckpointed = 0
                    lastCheckpointNanos = System.nanoTime()
                }
            } else null
            onProgress(
                LibraryScanProgress(files.size, index + 1, fileName, failedFiles.toList(), checkpoint)
            )
        }

        if (walk.failedFolders.isNotEmpty()) {
            // A folder that could not be listed is not an empty folder: keep what was known.
            previousMap.filterKeys { it !in visited }.values.forEach { previous ->
                newParsedTracks.add(previous.copy(originalIndex = newParsedTracks.size))
            }
        }

        val libraryChanged = hasChanges || reusableTracks.size != newParsedTracks.size || reusableTracks.isEmpty()
        // An incomplete scan is persisted only for what it actually read. If it merely lost entries,
        // the cache on disk stays as it was until a scan can read the folder again.
        val shouldWriteCache = if (failedFiles.isEmpty()) {
            libraryChanged || cacheNeedsWrite
        } else {
            newlyRead || cacheNeedsWrite
        }
        if (shouldWriteCache) persist(newParsedTracks)
        if (failedFiles.isNotEmpty()) {
            return@withContext LibraryScanResult(
                newParsedTracks, files, libraryChanged, failedFiles.toList(), scanSucceeded = false,
                failure = IllegalStateException("One or more files could not be read")
            )
        }
        LibraryScanResult(newParsedTracks, files, libraryChanged)
    }

    /**
     * Reads only seekable metadata for an oversized SAF document. The descriptor lets platform
     * extractors seek to headers without materializing the audio payload in the cache directory;
     * artwork is intentionally omitted because a provider may expose an unbounded embedded blob.
     */
    private fun readSeekableMetadata(
        context: Context,
        uri: Uri,
        extension: String,
        fallbackTitle: String
    ): SeekableMetadata? {
        var title = fallbackTitle
        var artist = ""
        var album = ""
        var trackNumber: String? = null
        var retriever: MediaMetadataRetriever? = null
        try {
            retriever = MediaMetadataRetriever()
            context.contentResolver.openFileDescriptor(uri, "r")?.use { descriptor ->
                retriever.setDataSource(descriptor.fileDescriptor)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_TITLE)
                    ?.trim()?.takeIf { it.isNotEmpty() }?.let { title = it }
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST)
                    ?.trim()?.takeIf { it.isNotEmpty() }?.let { artist = it }
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ALBUM)
                    ?.trim()?.takeIf { it.isNotEmpty() }?.let { album = it }
                trackNumber = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CD_TRACK_NUMBER)
                    ?.trim()?.takeIf { it.isNotEmpty() }
            } ?: return null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        } finally {
            try {
                retriever?.release()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }

        var genre: String? = null
        var year: String? = null
        var composer: String? = null
        var albumArtist: String? = null
        var discNumber: String? = null
        var comment: String? = null
        var replayGain = com.flactify.audio.ReplayGainTags.UNKNOWN
        if (extension == "opus") {
            try {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    OpusTags.read(input)?.let { tags ->
                        fun tag(key: String): String? = tags[key]?.takeIf { it.isNotBlank() }
                        tag("TITLE")?.let { title = it }
                        tag("ARTIST")?.let { artist = it }
                        tag("ALBUM")?.let { album = it }
                        trackNumber = tag("TRACKNUMBER")
                        genre = tag("GENRE")
                        year = tag("DATE")
                        composer = tag("COMPOSER")
                        albumArtist = tag("ALBUMARTIST")
                        discNumber = tag("DISCNUMBER")
                        comment = tag("COMMENT")
                        replayGain = ReplayGainTagReader.fromComments(tags)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The descriptor metadata remains useful when the optional Opus comment stream
                // is unavailable through a provider.
            }
        }
        return SeekableMetadata(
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
            replayGain = replayGain
        )
    }

    fun saveCache(context: Context, folderUri: Uri, tracks: List<TrackData>) {
        try {
            require(tracks.size <= MAX_CACHED_TRACKS) {
                "Library cache exceeds the $MAX_CACHED_TRACKS track limit"
            }
            val root = JSONObject().apply {
                put("version", 1)
                put("folderUri", folderUri.toString())
            }
            val array = JSONArray()
            tracks.forEach { track ->
                array.put(JSONObject().apply {
                    put("t", track.title)
                    put("ar", track.artist)
                    put("al", track.album)
                    put("tn", track.trackNumber ?: "")
                    put("g", track.genre ?: "")
                    put("y", track.year ?: "")
                    put("c", track.composer ?: "")
                    put("aa", track.albumArtist ?: "")
                    put("dn", track.discNumber ?: "")
                    put("cm", track.comment ?: "")
                    put("u", track.uri.toString())
                    put("lm", track.lastModified)
                    track.formatExtension?.let { put("fx", it) }
                    if (track.fileSize > 0L) put("fs", track.fileSize)
                    track.replayGainTags.trackGainDb?.let { put("rgtg", it) }
                    track.replayGainTags.albumGainDb?.let { put("rgag", it) }
                    track.replayGainTags.trackPeak?.let { put("rgtp", it) }
                    track.replayGainTags.albumPeak?.let { put("rgap", it) }
                    track.replayGainTags.referenceLoudnessDb?.let { put("rgrl", it) }
                    track.replayGainTags.r128TrackGainDb?.let { put("r128", it) }
                })
            }
            root.put("data", array)
            val bytes = root.toString().toByteArray(Charsets.UTF_8)
            require(bytes.size <= MAX_CACHE_BYTES) {
                "Library cache exceeds the $MAX_CACHE_BYTES byte limit"
            }

            val atomicFile = AtomicFile(cacheFile(context))
            val output = atomicFile.startWrite()
            try {
                output.write(bytes)
                atomicFile.finishWrite(output)
            } catch (e: Exception) {
                atomicFile.failWrite(output)
                throw e
            }
        } catch (e: Exception) {
            Log.e("FLACtify", "Unable to save library cache", e)
        }
    }

    fun loadCacheSnapshot(context: Context): LibraryCacheSnapshot? {
        return try {
            val destination = cacheFile(context)
            val legacy = File(context.filesDir, LEGACY_CACHE_FILE_NAME)
            val existing =
                destination.takeIf { it.isFile }?.let { runCatching { readCacheText(it)?.let(::parseCacheSnapshot) }.getOrNull() }
            if (existing != null) {
                if (legacy.isFile && legacy.length() <= MAX_CACHE_BYTES && runCatching {
                        legacy.readBytes().contentEquals(destination.readBytes())
                    }.getOrDefault(false)) {
                    legacy.delete()
                }
                return existing
            }
            if (destination.exists() || File(destination.path + ".bak").exists()) AtomicFile(destination).delete()
            if (legacy.isFile) migrateLegacyCache(legacy, destination)
            if (!destination.isFile) return null
            readCacheText(destination)?.let(::parseCacheSnapshot)
        } catch (e: Exception) {
            Log.e("FLACtify", "Unable to read library cache", e)
            null
        }
    }

    fun loadCache(context: Context, folderUri: Uri?): List<TrackData> {
        if (folderUri == null) return emptyList()
        val snapshot = loadCacheSnapshot(context) ?: return emptyList()
        return if (snapshot.folderUri.toString() == folderUri.toString()) snapshot.tracks else emptyList()
    }

    private fun parseCacheSnapshot(json: String): LibraryCacheSnapshot? {
        if (json.toByteArray(Charsets.UTF_8).size > MAX_CACHE_BYTES) return null
        val root = JSONObject(json)
        if (root.optInt("version", -1) != 1) return null
        val folderUri = root.optString("folderUri", "").takeIf { it.isNotBlank() }?.let(Uri::parse) ?: return null
        val array = root.optJSONArray("data") ?: return null
        if (array.length() > MAX_CACHED_TRACKS) return null
        val list = mutableListOf<TrackData>()

        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            list.add(
                TrackData(
                    title = obj.optString("t", "不明"),
                    artist = obj.optString("ar", "不明なアーティスト"),
                    album = obj.optString("al", "不明なアルバム"),
                    trackNumber = obj.optString("tn").takeIf { it.isNotEmpty() },
                    genre = obj.optString("g").takeIf { it.isNotEmpty() },
                    year = obj.optString("y").takeIf { it.isNotEmpty() },
                    composer = obj.optString("c").takeIf { it.isNotEmpty() },
                    albumArtist = obj.optString("aa").takeIf { it.isNotEmpty() },
                    discNumber = obj.optString("dn").takeIf { it.isNotEmpty() },
                    comment = obj.optString("cm").takeIf { it.isNotEmpty() },
                    uri = Uri.parse(obj.getString("u")),
                    lastModified = obj.optLong("lm", 0L),
                    formatExtension = obj.optString("fx")
                        .takeIf(::isSupportedFormatExtension),
                    fileSize = obj.optLong("fs", -1L).takeIf { it > 0L } ?: -1L,
                    replayGainTags = com.flactify.audio.ReplayGainTags(
                        trackGainDb = obj.optDouble("rgtg").takeUnless { it.isNaN() },
                        albumGainDb = obj.optDouble("rgag").takeUnless { it.isNaN() },
                        trackPeak = obj.optDouble("rgtp").takeUnless { it.isNaN() },
                        albumPeak = obj.optDouble("rgap").takeUnless { it.isNaN() },
                        referenceLoudnessDb = obj.optDouble("rgrl").takeUnless { it.isNaN() },
                        r128TrackGainDb = obj.optDouble("r128").takeUnless { it.isNaN() }
                    ),
                    originalIndex = i
                )
            )
        }
        return LibraryCacheSnapshot(folderUri, list)
    }

    private fun migrateLegacyCache(legacy: File, destination: File) {
        if (legacy.length() > MAX_CACHE_BYTES) return
        val source = legacy.readBytes()
        if (source.size > MAX_CACHE_BYTES) return
        if (parseCacheSnapshot(source.toString(Charsets.UTF_8)) == null) return
        val staged = File.createTempFile("${CACHE_FILE_NAME}.", ".migration", destination.parentFile)
        try {
            migrationWrite(staged, source)
            if (!migrationVerify(staged, source) || parseCacheSnapshot(staged.readText()) == null) {
                throw java.io.IOException("Staged library cache did not verify")
            }
            if (destination.exists() || File(destination.path + ".bak").exists()) AtomicFile(destination).delete()
            if (!staged.renameTo(destination)) throw java.io.IOException("Unable to commit migrated library cache")
            if (!migrationVerify(destination, source) || parseCacheSnapshot(destination.readText()) == null) {
                AtomicFile(destination).delete()
                throw java.io.IOException("Migrated library cache did not verify")
            }
            if (!legacy.delete() && legacy.exists()) {
                Log.w("FLACtify", "Migrated cache verified but legacy cache could not be removed")
            }
        } finally {
            staged.delete()
        }
    }

    private fun cacheFile(context: Context): File = File(libraryCacheDirectory(context), CACHE_FILE_NAME)

    private fun readCacheText(file: File): String? {
        if (!file.isFile || file.length() > MAX_CACHE_BYTES) return null
        return file.readText()
    }

    companion object {
        private fun isSupportedFormatExtension(extension: String): Boolean =
            extension in setOf("flac", "wav", "ogg", "opus", "m4a", "mp3")

        internal fun isTimestampFresh(cached: Long, current: Long): Boolean =
            cached > 0L && current > 0L && cached == current

        /**
         * Validates provider metadata for an incremental reuse. A non-positive timestamp is
         * untrustworthy, so equal size alone is never accepted: the caller must reopen and parse
         * the document. Size and mtime are metadata hints, not a content identity guarantee.
         */
        internal fun isCacheEntryFresh(
            cachedTimestamp: Long,
            currentTimestamp: Long,
            cachedSize: Long,
            currentSize: Long
        ): Boolean {
            val sizesKnown = cachedSize > 0L && currentSize > 0L
            if (sizesKnown && cachedSize != currentSize) return false
            if (cachedTimestamp <= 0L || currentTimestamp <= 0L) return false
            return cachedTimestamp == currentTimestamp
        }

        internal fun ownsFolder(snapshot: LibraryCacheSnapshot?, folderUri: Uri): Boolean =
            ownsFolderUri(snapshot?.folderUri?.toString(), folderUri.toString())

        internal fun ownsFolderUri(cachedFolderUri: String?, selectedFolderUri: String): Boolean =
            cachedFolderUri == selectedFolderUri

        const val CACHE_FILE_NAME = "track_cache.json"
        const val LEGACY_CACHE_FILE_NAME = "track_cache.json"
        /** Bounds temporary storage and I/O for a single SAF item during full metadata parsing. */
        const val MAX_TRACK_METADATA_COPY_BYTES = 1L shl 30

        internal fun copyBoundedMetadata(
            input: InputStream,
            output: OutputStream,
            maxBytes: Long = MAX_TRACK_METADATA_COPY_BYTES
        ): Long {
            require(maxBytes >= 0L)
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var copied = 0L
            while (true) {
                val count = input.read(buffer)
                if (count < 0) return copied
                if (copied + count > maxBytes) {
                    throw java.io.IOException("Audio document exceeds the metadata scan size limit")
                }
                output.write(buffer, 0, count)
                copied += count
            }
        }

        /** Files above the temp-copy budget must use a seekable SAF descriptor. */
        internal fun usesSeekableDescriptor(fileSize: Long): Boolean =
            fileSize > MAX_TRACK_METADATA_COPY_BYTES
        fun libraryCacheDirectory(context: Context): File =
            File(context.cacheDir, "flactify-library").apply { mkdirs() }

        private val cleanedWorkDirectories = HashSet<String>()

        /**
         * Copies of documents that a scan or a tag edit is working on, deleted when it ends. Only a
         * killed process leaves any behind, so the first use in a process, which comes before this
         * process has created one, removes whatever is there.
         */
        fun workDirectory(context: Context): File = File(context.cacheDir, "flactify-work").apply {
            mkdirs()
            synchronized(cleanedWorkDirectories) {
                if (cleanedWorkDirectories.add(absolutePath)) listFiles()?.forEach { it.delete() }
            }
        }

        /** How much newly read work an interrupted scan may lose. */
        private const val CHECKPOINT_TRACKS = 50
        private const val CHECKPOINT_INTERVAL_NANOS = 3_000_000_000L

        private val LISTING_COLUMNS = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_SIZE
        )

        private const val MAX_SCAN_DEPTH = 32
        private const val MAX_SCAN_FILES = 25_000
        private const val MAX_CACHED_TRACKS = MAX_SCAN_FILES
        private const val MAX_CACHE_BYTES = 16 * 1024 * 1024
    }

    fun collectAudioFiles(dir: DocumentFile): List<DocumentFile> {
        return collectCandidateFiles(dir) {}.filter { candidate ->
            candidate.nameFailure?.let { throw it }
            val name = candidate.name?.lowercase() ?: ""
            listOf(".mp3", ".flac", ".m4a", ".wav", ".ogg", ".opus").any(name::endsWith)
        }.map { it.file }
    }

    /**
     * Lists the tree with one provider query per folder. [DocumentFile] needs a separate query for
     * every name, type, date and size, which made checking an unchanged library slow.
     *
     * Document URIs are built exactly as [DocumentFile] builds them, because the cache, favorites
     * and playlists are keyed by them. The sort matches [collectCandidateFiles].
     *
     * @return null when [folderUri] is not a document tree; the caller then uses [DocumentFile].
     * @throws java.io.IOException when the selected folder itself cannot be listed.
     */
    private fun listFolder(context: Context, folderUri: Uri, ensureActive: () -> Unit): FolderWalk? {
        val rootId: String? = if (DocumentsContract.isDocumentUri(context, folderUri)) {
            DocumentsContract.getDocumentId(folderUri)
        } else {
            DocumentsContract.getTreeDocumentId(folderUri)
        }
        if (rootId == null) return null

        val found = mutableListOf<ListedDocument>()
        val failedFolders = mutableListOf<String>()

        fun visit(documentId: String, folderName: String, depth: Int) {
            if (depth > MAX_SCAN_DEPTH) {
                throw IllegalStateException("Library folder nesting exceeds the $MAX_SCAN_DEPTH level limit")
            }
            ensureActive()
            val folders = mutableListOf<Pair<String, String>>()
            try {
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(folderUri, documentId)
                val cursor = context.contentResolver.query(children, LISTING_COLUMNS, null, null, null)
                    ?: throw java.io.IOException("The storage provider returned no listing")
                val listed = mutableListOf<ListedDocument>()
                cursor.use {
                    while (it.moveToNext()) {
                        val childId = it.getString(0) ?: continue
                        val name = if (it.isNull(1)) null else it.getString(1)
                        val mimeType = if (it.isNull(2)) null else it.getString(2)
                        if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                            folders += childId to name.orEmpty()
                        } else if (!isClearlyNotAudio(mimeType)) {
                            listed += ListedDocument(
                                uri = DocumentsContract.buildDocumentUriUsingTree(folderUri, childId),
                                name = name,
                                lastModified = if (it.isNull(3)) 0L else it.getLong(3),
                                size = if (it.isNull(4)) 0L else it.getLong(4)
                            )
                        }
                    }
                }
                found += listed
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (depth == 0) throw java.io.IOException("フォルダを読み取れませんでした", e)
                failedFolders += folderName.ifBlank { "Unknown folder" }
                return
            }
            if (found.size > MAX_SCAN_FILES) {
                throw IllegalStateException("Library contains more than the $MAX_SCAN_FILES file limit")
            }
            folders.forEach { (id, name) -> visit(id, name, depth + 1) }
        }
        visit(rootId, "", 0)

        val candidates = found.sortedBy { it.name }.mapNotNull { document ->
            DocumentFile.fromSingleUri(context, document.uri)
                ?.let { CandidateFile(it, document.name, listed = document) }
        }
        return FolderWalk(candidates, failedFolders)
    }

    /** Covers and text files are common next to music and would otherwise be opened on every scan. */
    private fun isClearlyNotAudio(mimeType: String?): Boolean =
        mimeType != null && (mimeType.startsWith("image/") || mimeType.startsWith("text/"))

    /**
     * Walks the tree, reads each display name once, and sorts once at the end. The sort is stable,
     * so documents with equal names stay in traversal order and unnamed documents come first.
     */
    private fun collectCandidateFiles(dir: DocumentFile, ensureActive: () -> Unit): List<CandidateFile> {
        val found = mutableListOf<DocumentFile>()
        collectDocuments(dir, depth = 0, result = found, ensureActive)
        return found.map { file ->
            try {
                CandidateFile(file, file.name)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                CandidateFile(file, name = null, nameFailure = e)
            }
        }.sortedBy { it.name }
    }

    private fun collectDocuments(
        dir: DocumentFile,
        depth: Int,
        result: MutableList<DocumentFile>,
        ensureActive: () -> Unit
    ) {
        ensureActive()
        if (depth > MAX_SCAN_DEPTH) {
            throw IllegalStateException("Library folder nesting exceeds the $MAX_SCAN_DEPTH level limit")
        }
        if (result.size >= MAX_SCAN_FILES) {
            throw IllegalStateException("Library contains more than the $MAX_SCAN_FILES file limit")
        }
        dir.listFiles().forEach { file ->
            if (file.isDirectory) {
                collectDocuments(file, depth + 1, result, ensureActive)
            } else {
                if (result.size >= MAX_SCAN_FILES) {
                    throw IllegalStateException("Library contains more than the $MAX_SCAN_FILES file limit")
                }
                result.add(file)
            }
        }
    }
}

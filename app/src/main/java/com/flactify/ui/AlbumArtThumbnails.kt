package com.flactify.ui

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.flactify.viewmodel.TrackData
import com.flactify.viewmodel.compactArtworkBytes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.withContext

/** Identifies the cover of one version of a file: saving new tags changes [lastModified]. */
internal data class ThumbnailKey(val uri: String, val lastModified: Long)

/**
 * Small covers for list rows. Lazy lists drop a row's state as soon as it scrolls away, so without
 * this every scroll read the full-size picture from the audio file again.
 *
 * A file that was read and has no cover is remembered too. A file that could not be read is not.
 */
internal class ThumbnailCache(private val maxBytes: Int) {
    private val entries = LinkedHashMap<ThumbnailKey, ByteArray>(64, 0.75f, true)
    private var size = 0

    /** @return null when unknown, an empty array when the file has no cover. */
    @Synchronized
    fun get(key: ThumbnailKey): ByteArray? = entries[key]

    /** @param load returns null when the file has no cover and throws when it could not be read. */
    fun getOrLoad(key: ThumbnailKey, load: () -> ByteArray?): ByteArray {
        get(key)?.let { return it }
        val loaded = load() ?: NO_COVER
        put(key, loaded)
        return loaded
    }

    @Synchronized
    private fun put(key: ThumbnailKey, value: ByteArray) {
        if (cost(value) > maxBytes) return
        entries.put(key, value)?.let { size -= cost(it) }
        size += cost(value)
        val oldest = entries.entries.iterator()
        while (size > maxBytes) {
            size -= cost(oldest.next().value)
            oldest.remove()
        }
    }

    private fun cost(value: ByteArray) = value.size + ENTRY_OVERHEAD_BYTES

    private companion object {
        val NO_COVER = ByteArray(0)
        const val ENTRY_OVERHEAD_BYTES = 256
    }
}

/** Several hundred covers of about 256 pixels. */
private val thumbnails = ThumbnailCache(maxBytes = 8 * 1024 * 1024)

/** Reading covers must not take every IO thread away from playback bookkeeping and scans. */
@OptIn(ExperimentalCoroutinesApi::class)
private val thumbnailDispatcher = Dispatchers.IO.limitedParallelism(4)

@Composable
internal fun rememberAlbumArtThumbnail(context: Context, track: TrackData): ByteArray? {
    val key = remember(track.uri, track.lastModified) { ThumbnailKey(track.uri.toString(), track.lastModified) }
    var cover by remember(key) { mutableStateOf(thumbnails.get(key)) }
    LaunchedEffect(key) {
        if (cover != null) return@LaunchedEffect
        cover = withContext(thumbnailDispatcher) {
            runCatching {
                thumbnails.getOrLoad(key) { compactArtworkBytes(readEmbeddedPicture(context, track.uri)) }
            }.getOrNull()
        }
    }
    return cover?.takeIf { it.isNotEmpty() }
}

private fun readEmbeddedPicture(context: Context, uri: Uri): ByteArray? {
    val retriever = MediaMetadataRetriever()
    try {
        val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw java.io.IOException("Unable to open audio document")
        return descriptor.use {
            retriever.setDataSource(it.fileDescriptor)
            retriever.embeddedPicture
        }
    } finally {
        runCatching { retriever.release() }
    }
}

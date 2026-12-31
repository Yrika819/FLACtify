package com.flactify.viewmodel

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest

enum class OnlineLyricsStatus { IDLE, SEARCHING, FOUND, INSTRUMENTAL, NOT_FOUND, BUSY, OFFLINE, FAILED }

/** Lyrics found online for the track [trackUri], or how the search for them is going. */
data class OnlineLyricsState(
    val trackUri: String? = null,
    val status: OnlineLyricsStatus = OnlineLyricsStatus.IDLE,
    val lyrics: List<Pair<Long, String>> = emptyList()
) {
    /** The previous track's state can still be published for a moment after a track change. */
    fun forTrack(currentUri: String?): OnlineLyricsState =
        if (currentUri != null && currentUri == trackUri) this else OnlineLyricsState(currentUri)
}

/** Keeps found lyrics in the app's own storage. Music files are never written. */
class OnlineLyricsStore(locate: () -> File) {
    private val directory by lazy(locate)

    fun read(trackUri: String): String? = try {
        file(trackUri).takeIf(File::isFile)?.readText()?.takeIf(String::isNotBlank)
    } catch (_: IOException) {
        null
    }

    fun write(trackUri: String, text: String) {
        directory.mkdirs()
        val temporary = File.createTempFile("lyrics_", ".tmp", directory)
        try {
            temporary.writeText(text)
            if (!temporary.renameTo(file(trackUri))) throw IOException("Could not save the lyrics")
        } finally {
            temporary.delete()
        }
    }

    fun delete(trackUri: String) {
        file(trackUri).delete()
    }

    private fun file(trackUri: String): File = File(
        directory,
        MessageDigest.getInstance("SHA-256").digest(trackUri.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 0xff) } + ".lrc"
    )
}

/**
 * Shows saved lyrics of the current track and searches for them when the user asks.
 *
 * Only [search] uses the network. Every method is called on the thread of [scope], and a track
 * change cancels what the previous track started, so a late answer cannot reach the next song.
 */
class OnlineLyricsController(
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<OnlineLyricsState>,
    private val store: OnlineLyricsStore,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val find: suspend (LyricsQuery) -> LrclibResult
) {
    private var job: Job? = null

    fun show(trackUri: String?) {
        if (state.value.trackUri == trackUri) return
        job?.cancel()
        state.value = OnlineLyricsState(trackUri)
        if (trackUri == null) return
        job = scope.launch {
            withContext(io) { store.read(trackUri)?.let(LrcParser::parse) }
                ?.takeIf { it.isNotEmpty() }
                ?.let { state.value = OnlineLyricsState(trackUri, OnlineLyricsStatus.FOUND, it) }
        }
    }

    fun search(trackUri: String, query: LyricsQuery) {
        if (state.value.trackUri != trackUri || state.value.status == OnlineLyricsStatus.SEARCHING) return
        job?.cancel()
        state.value = OnlineLyricsState(trackUri, OnlineLyricsStatus.SEARCHING)
        job = scope.launch {
            val result = find(query)
            state.value = when (result) {
                is LrclibResult.Found -> found(trackUri, result.text)
                LrclibResult.Instrumental -> OnlineLyricsState(trackUri, OnlineLyricsStatus.INSTRUMENTAL)
                LrclibResult.NotFound -> OnlineLyricsState(trackUri, OnlineLyricsStatus.NOT_FOUND)
                LrclibResult.Busy -> OnlineLyricsState(trackUri, OnlineLyricsStatus.BUSY)
                LrclibResult.Offline -> OnlineLyricsState(trackUri, OnlineLyricsStatus.OFFLINE)
                LrclibResult.Failed -> OnlineLyricsState(trackUri, OnlineLyricsStatus.FAILED)
            }
        }
    }

    private suspend fun found(trackUri: String, text: String): OnlineLyricsState {
        val lyrics = withContext(io) {
            LrcParser.parse(text).also {
                // Without storage space the lyrics are still worth showing this time.
                if (it.isNotEmpty()) runCatching { store.write(trackUri, text) }
            }
        }
        return if (lyrics.isEmpty()) OnlineLyricsState(trackUri, OnlineLyricsStatus.NOT_FOUND)
        else OnlineLyricsState(trackUri, OnlineLyricsStatus.FOUND, lyrics)
    }

    /** Forgets the lyrics of [trackUri], for example because they belong to another song. */
    fun remove(trackUri: String) {
        if (state.value.trackUri != trackUri) return
        job?.cancel()
        state.value = OnlineLyricsState(trackUri)
        job = scope.launch(io) { store.delete(trackUri) }
    }
}

package com.flactify.viewmodel

import com.flactify.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.math.abs
import kotlin.math.roundToInt

/** Everything a lyrics search sends about a track. The lyrics sheet shows the same values. */
data class LyricsQuery(
    val title: String,
    val artist: String,
    val album: String? = null,
    val durationSeconds: Int? = null
) {
    companion object {
        private val UNKNOWN = setOf("不明", "不明なアーティスト", "不明なアルバム")

        /** @return null without a title and an artist, which the service requires. */
        fun of(title: String?, artist: String?, album: String?, durationMs: Long?): LyricsQuery? {
            fun known(value: String?) = value?.trim()?.takeUnless { it.isEmpty() || it in UNKNOWN }
            return LyricsQuery(
                title = known(title) ?: return null,
                artist = known(artist) ?: return null,
                album = known(album),
                durationSeconds = durationMs?.let { (it / 1000.0).roundToInt() }?.takeIf { it in 1..3600 }
            )
        }
    }
}

sealed interface LrclibResult {
    /** [text] is LRC when the service has synced lyrics, plain lines otherwise. */
    data class Found(val text: String) : LrclibResult
    data object Instrumental : LrclibResult
    data object NotFound : LrclibResult
    /** The service asked to wait. Nothing is sent again before that time. */
    data object Busy : LrclibResult
    data object Offline : LrclibResult
    data object Failed : LrclibResult
}

/**
 * Looks up lyrics in LRCLIB (https://lrclib.net), a free database that needs no account.
 *
 * One search is one request, or two when no entry matches the album. Nothing is retried on its
 * own, and a `Retry-After` answer is respected because ignoring it can lead to a ban.
 */
class LrclibClient internal constructor(
    private val calls: Call.Factory,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    constructor() : this(
        OkHttpClient.Builder()
            .followRedirects(false)
            // The first lookup of a track can take the service several seconds.
            .callTimeout(20, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    )

    @Volatile
    private var blockedUntilMs: Long? = null

    suspend fun search(query: LyricsQuery): LrclibResult {
        blockedUntilMs?.let { if (nowMs() < it) return LrclibResult.Busy }
        return try {
            val exact = request(url("get", query, withAlbum = true).build()) { body ->
                JSONObject(body).toResult()
            }
            // The exact lookup also compares the album, whose spelling differs between editions.
            // Without a duration there would be nothing left to tell versions of a song apart.
            if (exact != LrclibResult.NotFound || query.durationSeconds == null) exact
            else request(url("search", query, withAlbum = false).build()) { body ->
                bestMatch(JSONArray(body), query, query.durationSeconds)
            }
        } catch (_: JSONException) {
            LrclibResult.Failed
        }
    }

    private fun url(path: String, query: LyricsQuery, withAlbum: Boolean): HttpUrl.Builder =
        BASE_URL.newBuilder().addPathSegment(path)
            .addQueryParameter("track_name", query.title)
            .addQueryParameter("artist_name", query.artist)
            .apply {
                if (withAlbum) {
                    query.album?.let { addQueryParameter("album_name", it) }
                    query.durationSeconds?.let { addQueryParameter("duration", it.toString()) }
                }
            }

    private suspend fun request(url: HttpUrl, parse: (String) -> LrclibResult): LrclibResult {
        val call = calls.newCall(
            Request.Builder().url(url)
                .header("User-Agent", "FLACtify/${BuildConfig.VERSION_NAME}")
                .header("Accept", "application/json")
                .build()
        )
        return withContext(Dispatchers.IO) {
            // Executed here rather than enqueued: a build without the INTERNET permission throws a
            // SecurityException, which would end the process on OkHttp's own thread.
            suspendCancellableCoroutine<Result<LrclibResult>> { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                continuation.resume(runCatching { call.execute().use { read(it, parse) } })
            }
        }.getOrElse { failure ->
            when (failure) {
                is IOException -> LrclibResult.Offline
                is Exception -> LrclibResult.Failed
                else -> throw failure
            }
        }
    }

    private fun read(response: Response, parse: (String) -> LrclibResult): LrclibResult = when {
        response.code == 404 -> LrclibResult.NotFound
        response.code == 429 || response.code == 503 -> {
            val seconds = response.header("Retry-After")?.trim()?.toLongOrNull() ?: DEFAULT_WAIT_SECONDS
            blockedUntilMs = nowMs() + seconds.coerceIn(1L, MAX_WAIT_SECONDS) * 1000L
            LrclibResult.Busy
        }
        !response.isSuccessful -> LrclibResult.Failed
        else -> {
            val source = response.body!!.source()
            if (source.request(MAX_BODY_BYTES + 1)) LrclibResult.Failed
            else parse(source.readUtf8())
        }
    }

    private fun bestMatch(entries: JSONArray, query: LyricsQuery, duration: Int): LrclibResult {
        val title = LibrarySearch.normalize(query.title)
        return (0 until entries.length()).asSequence()
            .mapNotNull { entries.optJSONObject(it) }
            .filter { abs(it.optDouble("duration", Double.MAX_VALUE) - duration) <= DURATION_TOLERANCE_SECONDS }
            .filter { it.toResult() is LrclibResult.Found }
            .sortedWith(
                compareByDescending<JSONObject> { LibrarySearch.normalize(it.optString("trackName")) == title }
                    .thenByDescending { it.syncedLyrics() != null }
                    .thenBy { abs(it.optDouble("duration") - duration) }
            )
            .firstOrNull()?.toResult() ?: LrclibResult.NotFound
    }

    private fun JSONObject.toResult(): LrclibResult {
        (syncedLyrics() ?: text("plainLyrics"))?.let { return LrclibResult.Found(it) }
        return if (optBoolean("instrumental")) LrclibResult.Instrumental else LrclibResult.NotFound
    }

    private fun JSONObject.syncedLyrics(): String? =
        text("syncedLyrics")?.takeIf { lrc -> LrcParser.parse(lrc).any { it.first >= 0L } }

    // Android's optString turns a JSON null into the text "null".
    private fun JSONObject.text(key: String): String? =
        if (isNull(key)) null else optString(key).takeIf(String::isNotBlank)

    private companion object {
        val BASE_URL = "https://lrclib.net/api".toHttpUrl()
        const val MAX_BODY_BYTES = 2L * 1024 * 1024
        const val DURATION_TOLERANCE_SECONDS = 2.0
        const val DEFAULT_WAIT_SECONDS = 60L
        const val MAX_WAIT_SECONDS = 3600L
    }
}

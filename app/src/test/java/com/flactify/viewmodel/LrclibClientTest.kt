package com.flactify.viewmodel

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.UnknownHostException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Runs the real OkHttp request building against canned answers; nothing leaves the machine. */
class LrclibClientTest {
    private val requests = mutableListOf<Request>()
    private var now = 0L
    private val query = LyricsQuery("テスト曲 & 100%", "架空の歌手", "架空のアルバム", 233)

    private class Answer(val code: Int, val body: String = "", val headers: Map<String, String> = emptyMap())

    private fun client(vararg answers: Answer) = client { answers[requests.size - 1] }

    private fun client(answer: (Request) -> Answer) = LrclibClient(
        OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            requests += chain.request()
            val answered = answer(chain.request())
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_2).message("")
                .code(answered.code)
                .apply { answered.headers.forEach { (name, value) -> header(name, value) } }
                .body(answered.body.toResponseBody("application/json".toMediaType()))
                .build()
        }).build(),
        nowMs = { now }
    )

    private fun entry(
        title: String = query.title,
        duration: Any = 233,
        synced: String? = "[00:01.50] 一行目\n[00:03.25] 二行目",
        plain: String? = "一行目\n二行目",
        instrumental: Boolean = false
    ) = JSONObject()
        .put("id", 1).put("trackName", title).put("artistName", query.artist)
        .put("albumName", "別の版").put("duration", duration).put("instrumental", instrumental)
        .put("plainLyrics", plain ?: JSONObject.NULL).put("syncedLyrics", synced ?: JSONObject.NULL)

    private val notFound =
        Answer(404, """{"code":404,"name":"TrackNotFound","message":"Failed to find specified track"}""")

    @Test
    fun `a match returns lyrics that the existing parser reads`() = runBlocking {
        val result = client(Answer(200, entry().toString())).search(query) as LrclibResult.Found

        assertEquals(listOf(1_500L to "一行目", 3_250L to "二行目"), LrcParser.parse(result.text))
        assertEquals(1, requests.size)
    }

    @Test
    fun `Japanese text and reserved characters arrive unchanged and nothing else is sent`() = runBlocking {
        client(Answer(200, entry().toString())).search(query)

        val request = requests.single()
        assertEquals("https", request.url.scheme)
        assertEquals("lrclib.net", request.url.host)
        assertEquals("/api/get", request.url.encodedPath)
        assertTrue(request.url.encodedQuery!!.contains("track_name=%E3%83%86%E3%82%B9%E3%83%88%E6%9B%B2%20%26%20100%25"))
        assertEquals(query.title, request.url.queryParameter("track_name"))
        assertEquals(
            mapOf(
                "track_name" to query.title, "artist_name" to query.artist,
                "album_name" to query.album, "duration" to "233"
            ),
            request.url.queryParameterNames.associateWith { request.url.queryParameter(it) }
        )
        assertEquals(setOf("user-agent", "accept"), request.headers.names().map { it.lowercase() }.toSet())
        assertTrue(request.header("User-Agent")!!.startsWith("FLACtify/"))
        assertFalse(request.header("User-Agent")!!.contains("@"))
    }

    @Test
    fun `another album falls back to a search that keeps the right version`() = runBlocking {
        val hits = JSONArray()
            .put(entry(duration = 300, synced = "[00:01.00] 長い版"))
            .put(entry(title = "テスト曲 (Live)", duration = 233, synced = "[00:01.00] ライブ版"))
            .put(entry(duration = 234.4, synced = null, plain = "同期なし"))
            .put(entry(title = "ﾃｽﾄ曲 & 100%", duration = 234.8, synced = "[00:01.00] 正しい版"))
        val result = client(notFound, Answer(200, hits.toString())).search(query)

        assertEquals(LrclibResult.Found("[00:01.00] 正しい版"), result)
        assertEquals("/api/search", requests[1].url.encodedPath)
        assertEquals(setOf("track_name", "artist_name"), requests[1].url.queryParameterNames)
    }

    @Test
    fun `nothing within two seconds of the song is not found`() = runBlocking {
        val hits = JSONArray().put(entry(duration = 236)).put(entry(duration = JSONObject.NULL))
        assertEquals(LrclibResult.NotFound, client(notFound, Answer(200, hits.toString())).search(query))
        requests.clear()
        assertEquals(LrclibResult.NotFound, client(notFound, Answer(200, "[]")).search(query))
    }

    @Test
    fun `an unknown duration never guesses between versions`() = runBlocking {
        assertEquals(LrclibResult.NotFound, client(notFound).search(query.copy(durationSeconds = null)))
        assertEquals(1, requests.size)
        assertNull(requests.single().url.queryParameter("duration"))
    }

    @Test
    fun `null and unusable synced lyrics fall back to the plain ones`() = runBlocking {
        val plain = LrclibResult.Found("一行目\n二行目")
        assertEquals(plain, client(Answer(200, entry(synced = null).toString())).search(query))
        requests.clear()
        assertEquals(plain, client(Answer(200, entry(synced = "[ar:だれか]").toString())).search(query))
        requests.clear()
        assertEquals(
            LrclibResult.Instrumental,
            client(Answer(200, entry(synced = null, plain = null, instrumental = true).toString())).search(query)
        )
    }

    @Test
    fun `429 and 503 stop further requests until the service allows them`() = runBlocking {
        for (code in listOf(429, 503)) {
            requests.clear()
            val client = client { if (requests.size == 1) Answer(code, headers = mapOf("Retry-After" to "5")) else Answer(200, entry().toString()) }

            assertEquals(LrclibResult.Busy, client.search(query))
            now += 4_999
            assertEquals(LrclibResult.Busy, client.search(query))
            assertEquals(1, requests.size)
            now += 1
            assertTrue(client.search(query) is LrclibResult.Found)
        }
    }

    @Test
    fun `no connection, server errors and damaged answers are told apart`() = runBlocking {
        assertEquals(LrclibResult.Offline, client { throw UnknownHostException("lrclib.net") }.search(query))
        assertEquals(LrclibResult.Failed, client { throw SecurityException("missing INTERNET permission") }.search(query))
        for (answer in listOf(Answer(500), Answer(302, headers = mapOf("Location" to "https://example.com/")),
            Answer(200, "<html>"), Answer(200, "x".repeat(2 * 1024 * 1024 + 1)))
        ) {
            requests.clear()
            assertEquals(LrclibResult.Failed, client(answer).search(query))
        }
    }

    @Test
    fun `cancelling a search cancels its request`() = runBlocking {
        val started = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val client = LrclibClient(OkHttpClient.Builder().addInterceptor(Interceptor { chain ->
            started.countDown()
            while (!chain.call().isCanceled()) Thread.sleep(5)
            cancelled.countDown()
            throw java.io.IOException("Canceled")
        }).build())

        val search = async(Dispatchers.Default) { client.search(query) }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        withTimeout(5_000) { search.cancelAndJoin() }
        assertTrue(cancelled.await(5, TimeUnit.SECONDS))
    }

    @Test
    fun `placeholders for missing tags are never sent`() {
        assertNull(LyricsQuery.of("曲", "不明なアーティスト", "アルバム", 1_000))
        assertNull(LyricsQuery.of(" ", "歌手", "アルバム", 1_000))
        assertNull(LyricsQuery.of(null, null, null, null))
        assertEquals(LyricsQuery("曲", "歌手", null, 262), LyricsQuery.of(" 曲 ", "歌手", "不明なアルバム", 261_600))
        assertEquals(LyricsQuery("曲", "歌手"), LyricsQuery.of("曲", "歌手", "", 3_700_000))
    }
}

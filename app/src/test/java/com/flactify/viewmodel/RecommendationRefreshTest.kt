package com.flactify.viewmodel

import android.content.Context
import android.content.SharedPreferences
import android.net.TestUri
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.URL

class RecommendationRefreshTest {
    private val stored = mutableMapOf<String, String?>()
    private var requests = 0
    private var answer: () -> String = { response("One") }

    private val manager = RecommendationManager(context(), apiKey = "test") { _: URL -> requests++; answer() }
    private val library = mapOf("Artist" to (1..5).map {
        TrackData("T$it", "Artist", originalIndex = it, uri = TestUri("content://t/$it"))
    })
    private val stats = (1..5).associate { "content://t/$it" to LibraryManager.PlayStats(1, 0, 1L) }

    @Test
    fun `a failed refresh keeps the previous recommendations`() {
        assertEquals(listOf("One"), titles(manager.getRecommendations(library, stats)))
        val fetchedAt = manager.lastFetchedAt()
        assertTrue(fetchedAt > 0L)

        answer = { throw IOException("offline") }
        assertTrue(manager.getRecommendations(library, stats, forceRefresh = true).isFailure)

        assertEquals(listOf("One"), titles(manager.getRecommendations(library, stats)))
        assertEquals(fetchedAt, manager.lastFetchedAt())
        assertEquals(2, requests)
    }

    @Test
    fun `a refresh asks the server although the last result is recent`() {
        manager.getRecommendations(library, stats)
        answer = { response("Two") }

        assertEquals(listOf("One"), titles(manager.getRecommendations(library, stats)))
        assertEquals(listOf("Two"), titles(manager.getRecommendations(library, stats, forceRefresh = true)))
        assertEquals(listOf("Two"), titles(manager.getRecommendations(library, stats)))
        assertEquals(2, requests)
    }

    private fun titles(result: Result<List<RecommendedTrack>>) = result.getOrThrow().map { it.title }

    private fun response(title: String) =
        """{"toptracks":{"track":[{"name":"$title","artist":{"name":"Artist"}}]}}"""

    private fun context(): Context {
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { editor.putString(any(), any()) } answers { stored[firstArg()] = secondArg(); editor }
        every { editor.remove(any()) } answers { stored.remove(firstArg<String>()); editor }
        val preferences = mockk<SharedPreferences>(relaxed = true)
        every { preferences.edit() } returns editor
        every { preferences.getString(any(), any()) } answers { stored[firstArg()] ?: secondArg() }
        return mockk<Context>().also { every { it.getSharedPreferences(any(), any()) } returns preferences }
    }
}

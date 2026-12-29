package com.flactify.viewmodel

import android.content.Context
import android.content.SharedPreferences
import com.flactify.viewmodel.LibraryManager.PlayStats
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class LibraryStatisticsTest {
    private val stored = mutableMapOf<String, Any?>()

    @Test
    fun `plays and skips recorded by separate instances add up`() {
        val screen = manager()
        val service = manager()

        screen.recordPlay("a")
        service.recordPlay("a")
        service.recordSkip("b")
        screen.recordPlay("b")

        val stats = manager().getAllStats()
        assertEquals(2, stats.getValue("a").playCount)
        assertEquals(1, stats.getValue("b").playCount)
        assertEquals(1, stats.getValue("b").skipCount)
        // What is kept in memory is what the stored text says.
        assertEquals(LibraryStatsCodec.decode(stored["stats"] as String).stats, stats)
    }

    @Test
    fun `text replaced by someone else is read again`() {
        val manager = manager()
        manager.recordPlay("a")
        stored["stats"] = LibraryStatsCodec.encode(mapOf("restored" to PlayStats(7, 1, 5L)))
        assertEquals(mapOf("restored" to PlayStats(7, 1, 5L)), manager.getAllStats())
    }

    @Test
    fun `unchanged text is parsed once`() {
        stored["stats"] = LibraryStatsCodec.encode(mapOf("a" to PlayStats(1, 0, 1L)))
        stored["playlists"] = LibraryBackupCodec.encodePlaylists(listOf(Playlist("id", "Name", listOf("a"))))
        val manager = manager()
        assertSame(manager.getAllStats(), manager().getAllStats())
        assertSame(manager.getPlaylists(), manager().getPlaylists())

        manager.addTrackToPlaylist("id", "b")
        assertEquals(listOf("a", "b"), manager.getPlaylists().single().trackUris)
    }

    @Test
    fun `text with unknown data is still never overwritten`() {
        val unknown = """{"a":{"pc":1,"sc":0,"lp":1},"b":{"future":true}}"""
        stored["stats"] = unknown
        val manager = manager()
        manager.recordPlay("a")
        manager.recordPlay("a")
        assertEquals(unknown, stored["stats"])
        assertEquals(1, manager.getStatsFor("a").playCount)
    }

    @Test
    fun `a tap does not wait for the statistics to be written`() {
        val started = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val written = CountDownLatch(1)
        val library = mockk<UserLibraryController>(relaxed = true)
        every { library.recordPlay(any()) } answers {
            started.countDown()
            finish.await(30, TimeUnit.SECONDS)
            written.countDown()
        }
        val player = mockk<PlaybackController>(relaxed = true)
        val viewModel = PlayerViewModel().apply {
            setField("userLibraryController", library)
            setField("playbackController", player)
        }

        viewModel.playAllTrack(mockk(), listOf(TrackData("t", "a", originalIndex = 0, uri = mockk(relaxed = true))), 0)

        assertTrue(started.await(30, TimeUnit.SECONDS))
        assertEquals(1L, written.count)
        verify { player.playTracks(any(), 0, any(), any()) }
        finish.countDown()
        assertTrue(written.await(30, TimeUnit.SECONDS))
    }

    private fun PlayerViewModel.setField(name: String, value: Any?) {
        PlayerViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.set(this, value)
    }

    private fun manager(): LibraryManager {
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { editor.putString(any(), any()) } answers { stored[firstArg()] = secondArg(); editor }
        val preferences = mockk<SharedPreferences>(relaxed = true)
        every { preferences.edit() } returns editor
        every { preferences.getString(any(), any()) } answers { stored[firstArg()] as String? ?: secondArg() }
        val directory = java.io.File(System.getProperty("java.io.tmpdir"), "flactify-statistics-test")
        val context = mockk<Context>(relaxed = true)
        every { context.cacheDir } returns directory
        every { context.noBackupFilesDir } returns directory
        return LibraryManager.withPreferencesForTesting(context, preferences)
    }
}

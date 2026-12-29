package com.flactify.viewmodel

import android.content.Context
import android.content.SharedPreferences
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Test

class PlaylistEntryRemovalTest {
    private val stored = mutableMapOf<String, String?>()

    private fun manager(): LibraryManager {
        val editor = mockk<SharedPreferences.Editor>(relaxed = true)
        every { editor.putString(any(), any()) } answers {
            stored[firstArg()] = secondArg()
            editor
        }
        val preferences = mockk<SharedPreferences>(relaxed = true)
        every { preferences.getString(any(), any()) } answers { stored[firstArg()] ?: secondArg() }
        every { preferences.edit() } returns editor
        val context = mockk<Context>(relaxed = true)
        every { context.getSharedPreferences(any(), any()) } returns preferences
        val directory = java.io.File(System.getProperty("java.io.tmpdir"), "flactify-playlist-test")
        every { context.cacheDir } returns directory
        every { context.noBackupFilesDir } returns directory
        return LibraryManager(context)
    }

    @Test
    fun `only the chosen entry of a repeated track is removed`() {
        val manager = manager()
        manager.savePlaylist(Playlist(id = "p", name = "P", trackUris = listOf("a", "b", "a", "c")))
        manager.savePlaylist(Playlist(id = "other", name = "O", trackUris = listOf("a")))

        manager.removeTrackFromPlaylist("p", "a", occurrence = 1)
        assertEquals(listOf("a", "b", "c"), manager.getPlaylists().first { it.id == "p" }.trackUris)

        manager.removeTrackFromPlaylist("p", "b")
        assertEquals(listOf("a", "c"), manager.getPlaylists().first { it.id == "p" }.trackUris)
        assertEquals(listOf("a"), manager.getPlaylists().first { it.id == "other" }.trackUris)
    }

    @Test
    fun `an unknown entry or playlist changes nothing`() {
        val manager = manager()
        manager.savePlaylist(Playlist(id = "p", name = "P", trackUris = listOf("a")))

        manager.removeTrackFromPlaylist("p", "missing")
        manager.removeTrackFromPlaylist("p", "a", occurrence = 1)
        manager.removeTrackFromPlaylist("missing", "a")

        assertEquals(listOf("a"), manager.getPlaylists().single().trackUris)
    }
}

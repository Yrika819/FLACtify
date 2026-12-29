package com.flactify.viewmodel

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
import android.net.TestUri
import android.net.Uri
import android.provider.DocumentsContract
import androidx.documentfile.provider.DocumentFile
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileNotFoundException

/** A tree is listed with one query per folder, and a failed listing never looks like an empty one. */
class LibraryScannerFolderListingTest {
    private class Entry(val id: String, val mimeType: String = "audio/ogg", val modified: Long = 100L)

    private val context = mockk<Context>(relaxed = true)
    private val resolver = mockk<ContentResolver>(relaxed = true)
    private val tree = TestUri("content://provider/tree/root")
    private val folders = mutableMapOf<String, List<Entry>?>()
    private val opened = mutableListOf<String>()
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = kotlin.io.path.createTempDirectory("folder-listing").toFile()
        val opus = File("src/test/resources/audio/opus_untagged.opus").readBytes()
        every { context.contentResolver } returns resolver
        every { context.cacheDir } returns tempDir
        every { resolver.openInputStream(any()) } answers {
            opened += firstArg<Uri>().toString()
            ByteArrayInputStream(opus)
        }
        every { resolver.query(any(), any(), any(), any(), any()) } answers {
            val folder = firstArg<Uri>().toString().removePrefix("children:")
            cursor(folders[folder] ?: throw FileNotFoundException(folder))
        }
        mockkStatic(DocumentsContract::class, DocumentFile::class)
        every { DocumentsContract.isDocumentUri(any(), any()) } returns false
        every { DocumentsContract.getTreeDocumentId(tree) } returns "root"
        every { DocumentsContract.buildChildDocumentsUriUsingTree(tree, any()) } answers {
            TestUri("children:${secondArg<String>()}")
        }
        every { DocumentsContract.buildDocumentUriUsingTree(tree, any()) } answers { uri(secondArg()) }
        val root = mockk<DocumentFile>()
        every { root.exists() } returns true
        every { root.isDirectory } returns true
        every { DocumentFile.fromTreeUri(context, tree) } returns root
        every { DocumentFile.fromSingleUri(context, any()) } answers { mockk() }
    }

    @After
    fun tearDown() {
        unmockkStatic(DocumentsContract::class, DocumentFile::class)
        tempDir.deleteRecursively()
    }

    @Test
    fun `adding one song costs one query per folder and opens only that song`() = runBlocking {
        folders["root"] = listOf(dir("one"), dir("two"), Entry("a.opus"))
        folders["one"] = listOf(Entry("b.opus"), Entry("cover.jpg", "image/jpeg"), Entry("notes.txt", "text/plain"))
        folders["two"] = listOf(Entry("c.opus"), Entry("new.opus"))

        val result = scan(track("a.opus"), track("b.opus"), track("c.opus"))

        assertTrue(result.changed)
        assertEquals(uris("a.opus", "b.opus", "c.opus", "new.opus"), result.tracks.map { it.uri.toString() })
        assertEquals(setOf(uri("new.opus").toString()), opened.toSet())
        verify(exactly = 3) { resolver.query(any(), any(), any(), any(), any()) }
    }

    @Test
    fun `an unchanged folder is not reported as changed`() = runBlocking {
        folders["root"] = listOf(Entry("a.opus"))

        val result = scan(track("a.opus"))

        assertFalse(result.changed)
        assertTrue(opened.isEmpty())
    }

    @Test
    fun `songs of a folder that cannot be listed are kept while others are added`() = runBlocking {
        folders["root"] = listOf(dir("offline"), Entry("a.opus"), Entry("new.opus"), Entry("new2.opus"))
        folders["offline"] = null

        val result = scan(track("a.opus"), track("kept.opus"))

        assertTrue(result.hasUsableLibrary)
        assertEquals(listOf("offline"), result.failedFiles)
        assertEquals(
            uris("a.opus", "new.opus", "new2.opus", "kept.opus"),
            result.tracks.map { it.uri.toString() }
        )
    }

    @Test
    fun `a selected folder that cannot be listed never empties the library`() = runBlocking {
        folders["root"] = null
        val saved = mutableListOf<List<TrackData>>()

        val result = scan(track("a.opus"), saved = saved)

        assertFalse(result.hasUsableLibrary)
        assertTrue(saved.isEmpty())
    }

    private suspend fun scan(
        vararg cached: TrackData,
        saved: MutableList<List<TrackData>> = mutableListOf()
    ) = LibraryScanner(null).scan(context, tree, cached.toList(), persistIfCurrent = { saved += it })

    private fun dir(id: String) = Entry(id, DocumentsContract.Document.MIME_TYPE_DIR)

    private fun uri(id: String): Uri = TestUri("content://provider/tree/root/document/$id")

    private fun uris(vararg ids: String) = ids.map { uri(it).toString() }

    private fun track(id: String) = TrackData(
        title = id, artist = "Artist", originalIndex = 0, uri = uri(id),
        lastModified = 100L, formatExtension = "opus", fileSize = 10L
    )

    private fun cursor(entries: List<Entry>): Cursor {
        var row = -1
        val cursor = mockk<Cursor>(relaxed = true)
        every { cursor.moveToNext() } answers { ++row < entries.size }
        every { cursor.isNull(any()) } returns false
        every { cursor.getString(any()) } answers {
            if (firstArg<Int>() == 2) entries[row].mimeType else entries[row].id
        }
        every { cursor.getLong(any()) } answers { if (firstArg<Int>() == 3) entries[row].modified else 10L }
        return cursor
    }
}

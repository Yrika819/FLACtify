package com.flactify.viewmodel

import android.content.ContentResolver
import android.content.Context
import android.net.TestUri
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException

/** One unreadable document must not cost the user the rest of the library. */
class LibraryScannerPartialFailureTest {
    private val context = mockk<Context>(relaxed = true)
    private val resolver = mockk<ContentResolver>(relaxed = true)
    private val folderUri = TestUri("content://synthetic-library/partial")
    private val opus = File("src/test/resources/audio/opus_untagged.opus").readBytes()
    private val root = mockk<DocumentFile>()
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = kotlin.io.path.createTempDirectory("partial-failure").toFile()
        every { context.contentResolver } returns resolver
        every { context.cacheDir } returns tempDir
        every { root.exists() } returns true
        every { root.isDirectory } returns true
        mockkStatic(DocumentFile::class)
        every { DocumentFile.fromTreeUri(context, folderUri) } returns root
    }

    @After
    fun tearDown() {
        unmockkStatic(DocumentFile::class)
        tempDir.deleteRecursively()
    }

    @Test
    fun `first scan keeps and persists readable tracks when one document cannot be opened`() = runBlocking {
        val broken = document("b.opus")
        every { resolver.openInputStream(broken.uri) } throws IOException("unreadable")
        every { root.listFiles() } returns arrayOf(document("a.opus"), broken, document("c.opus"))
        var persisted: List<TrackData>? = null

        val result = LibraryScanner(null).scan(context, folderUri, emptyList(), persistIfCurrent = { persisted = it })

        assertTrue(result.hasUsableLibrary)
        assertEquals(listOf("a", "c"), result.tracks.map { it.title })
        assertEquals(listOf("b.opus"), result.failedFiles)
        // Without this every later start would read the whole folder again.
        assertEquals(listOf("a", "c"), persisted?.map { it.title })
    }

    @Test
    fun `cached entries of failed documents are kept and persisted for every kind of read failure`() = runBlocking {
        val noName = document("1.opus").also { every { it.name } throws IllegalStateException("name") }
        val noTimestamp = document("2.opus").also { every { it.lastModified() } throws IllegalStateException("mtime") }
        val noOpen = document("3.opus").also { every { resolver.openInputStream(it.uri) } throws IOException("open") }
        val noCopy = document("4.opus").also {
            every { resolver.openInputStream(it.uri) } returns ByteArrayInputStream(opus) andThenThrows IOException("copy")
        }
        val failing = listOf(noName, noTimestamp, noOpen, noCopy)
        every { root.listFiles() } returns (failing + document("new.opus")).toTypedArray()
        val cached = failing.mapIndexed { index, file -> cachedTrack("cached${index + 1}", file.uri, index) }
        val extractor = TrackMetadataExtractor(context)
        var persisted: List<TrackData>? = null

        val result = LibraryScanner(extractor).scan(context, folderUri, cached, persistIfCurrent = { persisted = it })

        val expected = listOf("cached1", "cached2", "cached3", "cached4", "new")
        assertTrue(result.hasUsableLibrary)
        assertEquals(expected, result.tracks.map { it.title })
        assertEquals(expected, persisted?.map { it.title })
        assertEquals(4, result.failedFiles.size)
        // The stale timestamp stays, so the next scan tries these documents again.
        assertEquals(List(4) { 1L }, result.tracks.take(4).map { it.lastModified })
        // Playback still needs the container hint of a track restored from the cache.
        failing.forEach { assertEquals("opus", extractor.fileExtensionCache[it.uri]) }
    }

    @Test
    fun `full rescan keeps the previous entry of a failed document and refreshes the others`() = runBlocking {
        val broken = document("b.opus")
        every { resolver.openInputStream(broken.uri) } throws IOException("unreadable")
        val readable = document("a.opus")
        every { root.listFiles() } returns arrayOf(readable, broken)

        val result = LibraryScanner(null).fullRescan(
            context, folderUri, persistIfCurrent = {},
            previousTracks = listOf(cachedTrack("old a", readable.uri, 0), cachedTrack("old b", broken.uri, 1))
        )

        assertTrue(result.hasUsableLibrary)
        assertEquals(listOf("a", "old b"), result.tracks.map { it.title })
        assertEquals(listOf("b.opus"), result.failedFiles)
    }

    @Test
    fun `nothing readable and nothing cached is still a failure`() = runBlocking {
        val broken = document("b.opus")
        every { resolver.openInputStream(broken.uri) } throws IOException("unreadable")
        every { root.listFiles() } returns arrayOf(broken)
        var persisted: List<TrackData>? = null

        val result = LibraryScanner(null).scan(context, folderUri, emptyList(), persistIfCurrent = { persisted = it })

        assertFalse(result.hasUsableLibrary)
        assertNull(persisted)
    }

    @Test
    fun `no document readable is still a failure when only the cache could supply tracks`() = runBlocking {
        val broken = document("b.opus")
        every { resolver.openInputStream(broken.uri) } throws SecurityException("revoked during the scan")
        every { root.listFiles() } returns arrayOf(broken)
        var persisted: List<TrackData>? = null

        val result = LibraryScanner(null).scan(
            context, folderUri, listOf(cachedTrack("cached", broken.uri, 0)), persistIfCurrent = { persisted = it }
        )

        assertFalse(result.hasUsableLibrary)
        assertEquals(listOf("b.opus"), result.failedFiles)
        assertNull(persisted)
    }

    @Test
    fun `unreadable folder is still a failure even with a cache`() = runBlocking {
        every { root.listFiles() } throws SecurityException("revoked")
        val cached = listOf(cachedTrack("cached", TestUri("content://synthetic-library/x.opus"), 0))
        var persisted: List<TrackData>? = null

        val result = LibraryScanner(null).scan(context, folderUri, cached, persistIfCurrent = { persisted = it })

        assertFalse(result.scanSucceeded)
        assertFalse(result.hasUsableLibrary)
        assertNull(persisted)
    }

    private fun cachedTrack(title: String, uri: Uri, index: Int) = TrackData(
        title = title, artist = "Artist", originalIndex = index, uri = uri,
        lastModified = 1L, formatExtension = "opus"
    )

    private fun document(name: String): DocumentFile {
        val uri: Uri = TestUri("content://synthetic-library/$name")
        val file = mockk<DocumentFile>()
        every { file.isDirectory } returns false
        every { file.name } returns name
        every { file.uri } returns uri
        every { file.lastModified() } returns 100L
        every { file.length() } returns opus.size.toLong()
        every { resolver.openInputStream(uri) } answers { ByteArrayInputStream(opus) }
        return file
    }
}

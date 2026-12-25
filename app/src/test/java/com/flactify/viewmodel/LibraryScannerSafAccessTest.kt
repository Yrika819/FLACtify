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
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File

/**
 * Every [DocumentFile.getName] call is a provider query on a real SAF tree, so the number of
 * queries, not only the resulting order, is part of the scanner's contract.
 */
class LibraryScannerSafAccessTest {
    private val context = mockk<Context>(relaxed = true)
    private val resolver = mockk<ContentResolver>(relaxed = true)
    private val folderUri = TestUri("content://synthetic-library/saf-access")
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = kotlin.io.path.createTempDirectory("saf-access").toFile()
        every { context.contentResolver } returns resolver
        every { context.cacheDir } returns tempDir
        mockkStatic(DocumentFile::class)
    }

    @After
    fun tearDown() {
        unmockkStatic(DocumentFile::class)
        tempDir.deleteRecursively()
    }

    @Test
    fun `scan queries each document name exactly once across nested folders`() = runBlocking {
        val opus = File("src/test/resources/audio/opus_untagged.opus").readBytes()
        // Reverse order forces a comparison sort to move every element.
        val top = (9 downTo 0).map { document("Artist - top$it.opus", opus) }
        val nested = (9 downTo 0).map { document("Artist - mid$it.opus", opus) }
        val deep = (9 downTo 0).map { document("Artist - deep$it.opus", opus) }
        val deepDir = directory(deep)
        val nestedDir = directory(nested + deepDir)
        // Folders before files: each recursion level used to re-sort everything found so far.
        root(listOf(nestedDir) + top)

        val result = LibraryScanner(null).scan(context, folderUri, emptyList(), persistIfCurrent = {})

        val all = top + nested + deep
        assertTrue(result.scanSucceeded)
        assertEquals(all.map { it.uri.toString() }.sorted(), result.tracks.map { it.uri.toString() })
        assertEquals(result.tracks.indices.toList(), result.tracks.map { it.originalIndex })
        all.forEach { file -> verify(exactly = 1) { file.name } }
    }

    @Test
    fun `equal and missing names keep the previous order`() = runBlocking {
        val opus = File("src/test/resources/audio/opus_untagged.opus").readBytes()
        val sameNested = document("same.opus", opus, id = "nested/same.opus")
        val sameTop = document("same.opus", opus, id = "top/same.opus")
        val upper = document("Zulu.opus", opus)
        val unnamed = document(null, opus, id = "unnamed")
        root(listOf(directory(listOf(sameNested)), sameTop, upper, unnamed))

        val result = LibraryScanner(null).scan(context, folderUri, emptyList(), persistIfCurrent = {})

        // Unnamed documents first, then case-sensitive order, then traversal order for ties.
        assertEquals(
            listOf(unnamed, upper, sameNested, sameTop).map { it.uri.toString() },
            result.tracks.map { it.uri.toString() }
        )
    }

    @Test
    fun `collectAudioFiles queries each document name exactly once`() {
        val files = listOf("c.flac", "b.txt", "a.MP3").map { document(it, byteArrayOf()) }

        val collected = LibraryScanner(null).collectAudioFiles(directory(files))

        assertEquals(listOf(files[2], files[0]), collected)
        files.forEach { file -> verify(exactly = 1) { file.name } }
    }

    private fun root(children: List<DocumentFile>) {
        val root = directory(children)
        every { root.exists() } returns true
        every { DocumentFile.fromTreeUri(context, folderUri) } returns root
    }

    private fun directory(children: List<DocumentFile>): DocumentFile = mockk<DocumentFile>().also {
        every { it.isDirectory } returns true
        every { it.listFiles() } returns children.toTypedArray()
    }

    private fun document(name: String?, bytes: ByteArray, id: String = name.orEmpty()): DocumentFile {
        val uri: Uri = TestUri("content://synthetic-library/$id")
        val file = mockk<DocumentFile>()
        every { file.isDirectory } returns false
        every { file.name } returns name
        every { file.uri } returns uri
        every { file.lastModified() } returns 100L
        every { file.length() } returns bytes.size.toLong()
        every { resolver.openInputStream(uri) } answers { ByteArrayInputStream(bytes) }
        return file
    }
}

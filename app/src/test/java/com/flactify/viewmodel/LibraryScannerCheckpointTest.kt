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
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File

/** Leaving the app in the middle of a long import must not throw the finished part away. */
class LibraryScannerCheckpointTest {
    private val context = mockk<Context>(relaxed = true)
    private val resolver = mockk<ContentResolver>(relaxed = true)
    private val folder = TestUri("content://provider/tree/A")
    private val opened = mutableSetOf<String>()
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = kotlin.io.path.createTempDirectory("checkpoint").toFile()
        val opus = File("src/test/resources/audio/opus_untagged.opus").readBytes()
        every { context.contentResolver } returns resolver
        every { context.cacheDir } returns tempDir
        every { resolver.openInputStream(any()) } answers {
            opened += firstArg<Uri>().toString()
            ByteArrayInputStream(opus)
        }
        val root = mockk<DocumentFile>()
        every { root.exists() } returns true
        every { root.isDirectory } returns true
        every { root.listFiles() } returns Array(120) { document("%03d.opus".format(it)) }
        mockkStatic(DocumentFile::class)
        every { DocumentFile.fromTreeUri(context, folder) } returns root
    }

    @After
    fun tearDown() {
        unmockkStatic(DocumentFile::class)
        tempDir.deleteRecursively()
    }

    @Test
    fun `an interrupted scan keeps what it read and the next one continues`() = runBlocking {
        var saved = listOf(cached("119.opus"))
        val leaving = Job()
        runCatching {
            withContext(leaving) {
                LibraryScanner(null).scan(
                    context, folder, saved,
                    onProgress = { if (it.completed == 110) leaving.cancel() },
                    persistIfCurrent = { saved = it }
                )
            }
        }

        val kept = saved.map { it.uri.toString() }.toSet()
        assertTrue("only ${kept.size} songs were kept", kept.size >= 101)
        assertTrue("a known song was lost before it was reached", uri("119.opus").toString() in kept)

        opened.clear()
        val result = LibraryScanner(null).scan(context, folder, saved, persistIfCurrent = { saved = it })

        assertEquals(120, result.tracks.size)
        assertEquals(120, saved.size)
        assertTrue("finished songs were read again", opened.none { it in kept })
    }

    @Test
    fun `every checkpoint is saved before it is published`() = runBlocking {
        val events = mutableListOf<String>()
        LibraryScanner(null).scan(
            context, folder, emptyList(),
            onProgress = { progress -> progress.checkpoint?.let { events += "shown ${it.size}" } },
            persistIfCurrent = { events += "saved ${it.size}" }
        )

        assertTrue(events.any { it.startsWith("shown") })
        events.forEachIndexed { index, event ->
            if (event.startsWith("shown")) {
                assertEquals(event.replace("shown", "saved"), events[index - 1])
            }
        }
        assertEquals("saved 120", events.last())
    }

    private fun uri(name: String): Uri = TestUri("content://provider/tree/A/$name")

    private fun cached(name: String) = TrackData(
        title = name, artist = "Artist", originalIndex = 0, uri = uri(name),
        lastModified = 100L, formatExtension = "opus", fileSize = 10L
    )

    private fun document(name: String): DocumentFile = mockk<DocumentFile>().also {
        every { it.isDirectory } returns false
        every { it.name } returns name
        every { it.uri } returns uri(name)
        every { it.lastModified() } returns 100L
        every { it.length() } returns 10L
    }
}

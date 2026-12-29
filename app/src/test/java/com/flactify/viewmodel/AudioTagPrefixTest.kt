package com.flactify.viewmodel

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.flac.FlacTag
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

class AudioTagPrefixTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val audio = ByteArray(5_000_000) { (it * 31).toByte() }

    private fun fixture(name: String) = File("src/test/resources/audio/$name").readBytes()

    private fun prefix(bytes: ByteArray, extension: String): ByteArray {
        val output = ByteArrayOutputStream()
        val copied = AudioTagPrefix.copy(ByteArrayInputStream(bytes), output, extension)
        assertEquals(output.size().toLong(), copied)
        assertArrayEquals(bytes.copyOf(output.size()), output.toByteArray())
        return output.toByteArray()
    }

    private fun taggedFlac(): ByteArray {
        val file = folder.newFile("tagged.flac").apply { writeBytes(fixture("flac_44100_16_stereo.flac")) }
        AudioFileIO.read(file).apply {
            tagOrCreateAndSetDefault.apply {
                setField(FieldKey.TITLE, "曲名")
                setField(FieldKey.ARTIST, "演者")
                setField(FieldKey.TRACK, "7")
                val cover = ByteArray(40_000) { it.toByte() }
                setField((this as FlacTag).createArtworkField(cover, 3, "image/jpeg", "", 1, 1, 24, 0))
            }
            commit()
        }
        return file.readBytes()
    }

    private fun assertSameTags(whole: ByteArray, prefix: ByteArray) {
        val expected = AudioFileIO.read(folder.newFile("whole.flac").apply { writeBytes(whole) }).tag
        val actual = AudioFileIO.read(folder.newFile("prefix.flac").apply { writeBytes(prefix) }).tag
        listOf(FieldKey.TITLE, FieldKey.ARTIST, FieldKey.TRACK).forEach {
            assertEquals(expected.getFirst(it), actual.getFirst(it))
        }
        assertEquals("曲名", actual.getFirst(FieldKey.TITLE))
        assertArrayEquals(expected.firstArtwork.binaryData, actual.firstArtwork.binaryData)
    }

    @Test
    fun `FLAC tags and cover are read without the audio`() {
        val whole = taggedFlac() + audio
        val prefix = prefix(whole, "flac")

        assertTrue("copied ${prefix.size} bytes", prefix.size < 100_000)
        assertSameTags(whole, prefix)
    }

    @Test
    fun `FLAC behind an ID3 tag is read without the audio`() {
        val id3 = "ID3".toByteArray() + byteArrayOf(4, 0, 0, 0, 0, 2, 0) + ByteArray(256)
        val whole = id3 + taggedFlac() + audio
        val prefix = prefix(whole, "flac")

        assertTrue("copied ${prefix.size} bytes", prefix.size < 100_000)
        assertSameTags(whole, prefix)
    }

    @Test
    fun `Opus tags are read without the audio`() {
        val whole = fixture("opus_tagged.opus") + audio
        val prefix = prefix(whole, "opus")

        assertTrue("copied ${prefix.size} bytes", prefix.size < fixture("opus_tagged.opus").size)
        val expected = OpusTags.read(ByteArrayInputStream(whole))
        assertEquals("Synthetic Opus", expected["TITLE"])
        assertEquals(expected, OpusTags.read(ByteArrayInputStream(prefix)))
    }

    @Test
    fun `other formats and unexpected structures are copied whole`() {
        for ((name, extension) in listOf("synthetic.mp3" to "mp3", "aac.m4a" to "m4a", "synthetic.wav" to "wav")) {
            val whole = fixture(name)
            assertArrayEquals(whole, prefix(whole, extension))
        }
        val mislabelled = fixture("synthetic.wav")
        assertArrayEquals(mislabelled, prefix(mislabelled, "flac"))
        assertArrayEquals(mislabelled, prefix(mislabelled, "opus"))
        val truncated = taggedFlac().copyOf(1_000)
        assertArrayEquals(truncated, prefix(truncated, "flac"))
        assertArrayEquals(ByteArray(0), prefix(ByteArray(0), "flac"))
    }

    @Test
    fun `the size limit also covers the tags`() {
        val output = ByteArrayOutputStream()
        assertThrows(IOException::class.java) {
            AudioTagPrefix.copy(ByteArrayInputStream(taggedFlac()), output, "flac", maxBytes = 1_000)
        }
        assertTrue(output.size() <= 1_000)
    }

    @Test
    fun `work files of a killed process are removed once and current ones are kept`() {
        val context = mockk<Context>()
        every { context.cacheDir } returns folder.root
        val leftover = File(folder.newFolder("flactify-work"), "scan_1.flac").apply { writeText("old") }

        val work = LibraryScanner.workDirectory(context)
        assertTrue(!leftover.exists())

        val current = File(work, "edit_source_2.flac").apply { writeText("in use") }
        LibraryScanner.workDirectory(context)
        assertTrue(current.exists())
    }
}

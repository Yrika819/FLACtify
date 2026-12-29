package com.flactify.viewmodel

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer

class EmbeddedLyricsTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val lyrics = "[00:01.00]夜明けの歌\n[00:02.50]Second line"

    private fun fixture(name: String) = File("src/test/resources/audio/$name").readBytes()

    private fun read(bytes: ByteArray, extension: String) =
        EmbeddedLyrics.read(ByteArrayInputStream(bytes), extension)

    private fun tagged(fixture: String): ByteArray {
        val file = folder.newFile(fixture).apply { writeBytes(fixture(fixture)) }
        AudioFileIO.read(file).apply {
            tagOrCreateAndSetDefault.apply {
                setField(FieldKey.TITLE, "曲名")
                setField(FieldKey.LYRICS, lyrics)
            }
            commit()
        }
        return file.readBytes()
    }

    @Test
    fun `lyrics written by a tagger are read from MP3 and M4A`() {
        assertEquals(lyrics, read(tagged("synthetic.mp3"), "mp3"))
        val m4a = read(tagged("aac.m4a"), "m4a")
        assertEquals(lyrics, m4a)
        assertEquals(listOf(1_000L to "夜明けの歌", 2_500L to "Second line"), LrcParser.parse(m4a))
    }

    @Test
    fun `the lyrics of an MP3 reach the player`() = runBlocking {
        val bytes = tagged("synthetic.mp3")
        val uri = mockk<Uri>()
        val resolver = mockk<ContentResolver>(relaxed = true)
        every { resolver.openInputStream(uri) } answers { ByteArrayInputStream(bytes) }
        val context = mockk<Context>(relaxed = true)
        every { context.contentResolver } returns resolver
        val extractor = TrackMetadataExtractor(context)
        extractor.fileExtensionCache[uri] = "mp3"

        assertEquals(LrcParser.parse(lyrics), extractor.extractMetadata(uri).lyrics)
    }

    @Test
    fun `files without lyrics have none`() {
        for ((name, extension) in listOf("synthetic.mp3" to "mp3", "aac.m4a" to "m4a", "synthetic.wav" to "wav")) {
            assertNull(read(fixture(name), extension))
        }
        assertNull(read(ByteArray(0), "mp3"))
        assertNull(read(tagged("synthetic.mp3"), "flac"))
    }

    // ── Hand-made tags for what the tagger does not write ──

    private fun ascii(text: String) = text.toByteArray(Charsets.ISO_8859_1)
    private fun int(value: Int) = ByteBuffer.allocate(4).putInt(value).array()
    private fun syncSafe(value: Int) =
        byteArrayOf((value shr 21 and 0x7f).toByte(), (value shr 14 and 0x7f).toByte(), (value shr 7 and 0x7f).toByte(), (value and 0x7f).toByte())

    private fun id3(version: Int, frames: ByteArray, flags: Int = 0) =
        ascii("ID3") + byteArrayOf(version.toByte(), 0, flags.toByte()) + syncSafe(frames.size) + frames

    private fun frame(version: Int, id: String, content: ByteArray, flags: Int = 0): ByteArray = when (version) {
        2 -> ascii(id) + int(content.size).copyOfRange(1, 4) + content
        3 -> ascii(id) + int(content.size) + byteArrayOf(0, flags.toByte()) + content
        else -> ascii(id) + syncSafe(content.size) + byteArrayOf(0, flags.toByte()) + content
    }

    private fun text(encoding: Int, charset: java.nio.charset.Charset, end: Int, text: String) =
        byteArrayOf(encoding.toByte()) + ascii("jpn") + ByteArray(end) + text.toByteArray(charset)

    @Test
    fun `every ID3 version and text encoding is understood`() {
        val cover = ByteArray(300) { 7 }
        assertEquals("ラララ", read(id3(4, frame(4, "APIC", cover) + frame(4, "USLT", text(3, Charsets.UTF_8, 1, "ラララ"))), "mp3"))
        assertEquals("ラララ", read(id3(4, frame(4, "USLT", text(2, Charsets.UTF_16BE, 2, "ラララ"))), "mp3"))
        assertEquals("ラララ", read(id3(3, frame(3, "APIC", cover) + frame(3, "USLT", text(1, Charsets.UTF_16, 2, "ラララ"))), "mp3"))
        assertEquals("La la", read(id3(2, frame(2, "ULT", text(0, Charsets.ISO_8859_1, 1, "La la"))), "mp3"))
    }

    @Test
    fun `extended headers and unsynchronised tags are decoded`() {
        val frame = frame(3, "USLT", byteArrayOf(1) + ascii("jpn") +
            byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0, 0) + byteArrayOf(0xff.toByte(), 0xfe.toByte()) +
            "歌".toByteArray(Charsets.UTF_16LE))
        assertEquals("歌", read(id3(3, int(6) + ByteArray(6) + frame, flags = 0x40), "mp3"))
        val stuffed = frame.flatMap { if (it == 0xff.toByte()) listOf(it, 0) else listOf(it) }.toByteArray()
        assertEquals("歌", read(id3(3, stuffed, flags = 0x80), "mp3"))
        val perFrame = text(3, Charsets.UTF_8, 1, "la")
        assertEquals("la", read(id3(4, frame(4, "USLT", syncSafe(perFrame.size) + perFrame, flags = 0x03)), "mp3"))
    }

    @Test
    fun `lyrics in the ID3 chunk of a WAV file are read`() {
        val tag = id3(4, frame(4, "USLT", text(3, Charsets.UTF_8, 1, "波")))
        val wav = fixture("synthetic.wav")
        val size = tag.size
        val chunk = ascii("id3 ") + byteArrayOf(size.toByte(), (size shr 8).toByte(), 0, 0) + tag
        assertEquals("波", read(wav + chunk, "wav"))
    }

    @Test
    fun `damaged lengths are refused`() {
        val valid = tagged("aac.m4a")
        for (cut in 0 until valid.size step 7) read(valid.copyOf(cut), "m4a")
        val mp3 = tagged("synthetic.mp3")
        for (cut in 0 until mp3.size step 7) read(mp3.copyOf(cut), "mp3")

        val lying = ascii("USLT") + int(Int.MAX_VALUE) + byteArrayOf(0, 0)
        assertNull(read(id3(3, lying), "mp3"))
        assertNull(read(int(4) + ascii("moov"), "m4a"))
        assertNull(read(id3(3, frame(3, "USLT", text(0, Charsets.ISO_8859_1, 1, "   "))), "mp3"))
    }

    @Test
    fun `a failing provider leaves the track without lyrics`() {
        val failing = object : InputStream() {
            override fun read(): Int = throw IOException("provider unavailable")
        }
        assertNull(EmbeddedLyrics.read(failing, "mp3"))
    }
}

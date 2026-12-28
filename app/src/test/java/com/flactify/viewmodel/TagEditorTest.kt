package com.flactify.viewmodel

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import io.mockk.every
import io.mockk.mockk
import java.io.File
import java.nio.file.Files
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.Tag
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TagEditorTest {
    private lateinit var tempCacheDir: File

    @Before
    fun setUp() {
        tempCacheDir = Files.createTempDirectory("tag-editor-test-").toFile()
    }

    @After
    fun tearDown() {
        tempCacheDir.deleteRecursively()
    }

    @Test
    fun `tag edit copy rejects a stream that exceeds its configured byte limit`() = runTest {
        val destination = ByteArrayOutputStream()
        val error = runCatching {
            copyBounded(ByteArrayInputStream(ByteArray(33) { it.toByte() }), destination, maxBytes = 32)
        }.exceptionOrNull()

        assertTrue(error is IOException)
        assertEquals(0, destination.size())
    }

    @Test
    fun `updateTrackTags returns failure when source URI cannot be read`() = runTest {
        val context = mockk<Context>()
        val resolver = mockk<ContentResolver>()
        val uri = mockk<Uri>()
        every { context.cacheDir } returns tempCacheDir
        every { context.contentResolver } returns resolver
        every { resolver.openInputStream(uri) } returns null

        val result = TagEditor().updateTrackTags(
            context = context,
            trackUri = uri,
            request = TagEditRequest(
                title = "Title",
                artist = "Artist",
                album = "Album",
                trackNumber = "1",
                genre = null,
                year = null,
                composer = null,
                albumArtist = null,
                discNumber = null,
                comment = null,
                artworkBitmap = null
            ),
            fileExtension = "flac"
        )

        assertFalse(result.isSuccess)
        assertTrue(File(tempCacheDir, "flactify-work").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `unknown source is rejected before recovery or output begins`() = runTest {
        val context = mockk<Context>()
        val resolver = mockk<ContentResolver>()
        val uri = mockk<Uri>()
        every { context.cacheDir } returns tempCacheDir
        every { context.contentResolver } returns resolver
        every { resolver.openInputStream(uri) } answers { ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)) }

        val result = TagEditor().updateTrackTags(
            context,
            uri,
            TagEditRequest("曲", "演者", "盤", "", null, null, null, null, null, null, null),
            "opus"
        )

        assertFalse(result.isSuccess)
        assertEquals(TagEditFailureCategory.UNSUPPORTED_FORMAT, (result.exceptionOrNull() as TagEditFailure).category)
        assertTrue(File(tempCacheDir, "flactify-work").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `Opus edit through SAF writes Japanese tags and reads them back`() = runTest {
        val original = File("src/test/resources/audio/opus_tagged.opus").readBytes()
        var destination = original
        val (context, resolver, uri) = fakeSafContext { destination }
        every { resolver.openOutputStream(uri, "rwt") } answers {
            persistingOutput { destination = it }
        }

        val result = TagEditor(recoveryMetadataWriter = { _, _, _, _, _ -> }).updateTrackTags(
            context = context,
            trackUri = uri,
            request = opusEditRequest(),
            fileExtension = "m4a"
        )

        assertTrue("renamed Opus source should save through SAF: ${result.exceptionOrNull()}", result.isSuccess)
        val tags = OpusTags.read(destination.inputStream())
        assertEquals("日本語の曲名", tags["TITLE"])
        assertEquals("日本語の演者", tags["ARTIST"])
        assertEquals("[00:00.00]Synthetic Opus lyric", tags["LYRICS"])
    }

    @Test
    fun `Opus SAF partial write restores the complete original and retains recovery copy`() = runTest {
        val original = File("src/test/resources/audio/opus_tagged.opus").readBytes()
        var destination = original
        val (context, resolver, uri) = fakeSafContext { destination }
        var outputAttempts = 0
        every { resolver.openOutputStream(uri, "rwt") } answers {
            outputAttempts++
            if (outputAttempts == 1) {
                object : OutputStream() {
                    private val partial = ByteArrayOutputStream()
                    override fun write(value: Int) { partial.write(value) }
                    override fun write(buffer: ByteArray, offset: Int, length: Int) {
                        partial.write(buffer, offset, minOf(length, 48))
                        destination = partial.toByteArray()
                        throw IOException("synthetic provider interruption")
                    }
                    override fun close() { destination = partial.toByteArray() }
                }
            } else {
                persistingOutput { destination = it }
            }
        }

        val result = TagEditor(recoveryMetadataWriter = { _, _, _, _, _ -> }).updateTrackTags(
            context = context,
            trackUri = uri,
            request = opusEditRequest(),
            fileExtension = "opus"
        )

        assertFalse(result.isSuccess)
        assertEquals(TagEditFailureCategory.VERIFY_RESTORED, (result.exceptionOrNull() as TagEditFailure).category)
        assertEquals(2, outputAttempts)
        assertTrue("the SAF document is restored byte-for-byte", original.contentEquals(destination))
        assertTrue(
            "verified recovery copy is retained for audit/recovery",
            TagRecoveryManager.recoveryDirectory(context).listFiles().orEmpty().any { it.extension == "opus" }
        )
    }

    @Test
    fun `SAF replacement succeeds only after exact content can be read back`() = runTest {
        val original = File(tempCacheDir, "original.flac").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val replacement = File(tempCacheDir, "replacement.flac").apply { writeBytes(byteArrayOf(4, 5, 6, 7)) }
        val destination = ByteArrayOutputStream()

        writeSafDocumentAndVerify(
            original, replacement, File(tempCacheDir, "recovery.flac"),
            openOutput = { destination },
            openInput = { ByteArrayInputStream(destination.toByteArray()) }
        )

        assertTrue(destination.toByteArray().contentEquals(replacement.readBytes()))
        assertTrue("the caller can remove the recovery copy only after verified success", File(tempCacheDir, "recovery.flac").exists())
    }

    @Test
    fun `SAF replacement fails if destination cannot be opened`() = runTest {
        val original = File(tempCacheDir, "original.flac").apply { writeBytes(byteArrayOf(1)) }
        val replacement = File(tempCacheDir, "replacement.flac").apply { writeBytes(byteArrayOf(2)) }

        val error = runCatching {
            writeSafDocumentAndVerify(original, replacement, File(tempCacheDir, "recovery.flac"), openOutput = { null }, openInput = { null })
        }.exceptionOrNull()

        assertTrue(error is IOException)
        assertTrue("an unopened destination still leaves a recovery copy", File(tempCacheDir, "recovery.flac").exists())
    }

    @Test
    fun `SAF replacement propagates a destination failure during write`() = runTest {
        val original = File(tempCacheDir, "original.flac").apply { writeBytes(byteArrayOf(1, 1, 1, 1)) }
        val replacement = File(tempCacheDir, "replacement.flac").apply { writeBytes(ByteArray(16) { 2 }) }
        val destination = ByteArrayOutputStream()
        val failingOutput = object : OutputStream() {
            override fun write(value: Int) {
                if (destination.size() >= 2) throw IOException("provider interrupted write")
                destination.write(value)
            }

            override fun write(buffer: ByteArray, offset: Int, length: Int) {
                for (index in offset until offset + length) write(buffer[index].toInt())
            }
        }

        val error = runCatching {
            writeSafDocumentAndVerify(original, replacement, File(tempCacheDir, "recovery.flac"), { failingOutput }, { null })
        }.exceptionOrNull()

        assertTrue(error is IOException)
        assertTrue("the original working copy remains available", original.readBytes().contentEquals(byteArrayOf(1, 1, 1, 1)))
        assertTrue("a recovery file is retained after a partial write", File(tempCacheDir, "recovery.flac").exists())
        assertTrue("the retained recovery copy is the complete original", File(tempCacheDir, "recovery.flac").readBytes().contentEquals(original.readBytes()))
        assertTrue("a partial destination must not count as success", !destination.toByteArray().contentEquals(replacement.readBytes()))
    }

    @Test
    fun `cancellation during SAF replacement restores and verifies the original`() = runTest {
        val originalBytes = byteArrayOf(8, 7, 6, 5)
        val original = File(tempCacheDir, "original.flac").apply { writeBytes(originalBytes) }
        val replacement = File(tempCacheDir, "replacement.flac").apply { writeBytes(ByteArray(128) { 2 }) }
        val recovery = File(tempCacheDir, "recovery.flac")
        var destination = originalBytes
        var outputAttempts = 0
        lateinit var editJob: Job

        editJob = launch {
            writeSafDocumentAndVerify(
                original = original,
                replacement = replacement,
                recoveryFile = recovery,
                openOutput = {
                    val attempt = ++outputAttempts
                    val buffer = ByteArrayOutputStream()
                    object : OutputStream() {
                        override fun write(value: Int) {
                            buffer.write(value)
                            if (attempt == 1) editJob.cancel()
                        }

                        override fun write(bytes: ByteArray, offset: Int, length: Int) {
                            buffer.write(bytes, offset, length)
                            if (attempt == 1) editJob.cancel()
                        }

                        override fun close() {
                            destination = buffer.toByteArray()
                        }
                    }
                },
                openInput = { ByteArrayInputStream(destination) }
            )
        }
        editJob.join()

        assertTrue(editJob.isCancelled)
        assertEquals(2, outputAttempts)
        assertTrue("cancellation must restore the complete original", destination.contentEquals(originalBytes))
        assertTrue("recovery remains available for an interrupted edit", recovery.readBytes().contentEquals(originalBytes))
    }

    @Test
    fun `SAF destination is not opened when recovery copy cannot be created`() = runTest {
        val original = File(tempCacheDir, "original.flac").apply { writeBytes(byteArrayOf(8, 7, 6)) }
        val replacement = File(tempCacheDir, "replacement.flac").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val impossibleRecovery = File(tempCacheDir, "missing-directory/recovery.flac")
        var destinationOpened = false

        val error = runCatching {
            writeSafDocumentAndVerify(
                original, replacement, impossibleRecovery,
                openOutput = { destinationOpened = true; ByteArrayOutputStream() },
                openInput = { ByteArrayInputStream(replacement.readBytes()) }
            )
        }.exceptionOrNull()

        assertTrue(error is IOException)
        assertFalse(destinationOpened)
        assertTrue(original.readBytes().contentEquals(byteArrayOf(8, 7, 6)))
        assertFalse(impossibleRecovery.exists())
    }

    @Test
    fun `SAF replacement rejects mismatched readback`() = runTest {
        val original = File(tempCacheDir, "original.flac").apply { writeBytes(byteArrayOf(1)) }
        val replacement = File(tempCacheDir, "replacement.flac").apply { writeBytes(byteArrayOf(2, 3)) }
        val destination = ByteArrayOutputStream()

        val error = runCatching {
            writeSafDocumentAndVerify(
                original, replacement, File(tempCacheDir, "recovery.flac"),
                openOutput = { destination },
                openInput = { ByteArrayInputStream(byteArrayOf(9, 9)) }
            )
        }.exceptionOrNull()

        assertTrue(error is IOException)
    }

    @Test
    fun `recovery copy restores a partially replaced document and verifies it`() = runTest {
        val recovery = File(tempCacheDir, "recovery.flac").apply { writeBytes(byteArrayOf(8, 7, 6, 5, 4)) }
        var destination = byteArrayOf(1, 2)
        var writes = 0

        restoreSafDocumentAndVerify(
            recoveryFile = recovery,
            openOutput = {
                writes++
                object : ByteArrayOutputStream() {
                    override fun close() {
                        destination = toByteArray()
                        super.close()
                    }
                }
            },
            openInput = { ByteArrayInputStream(destination) }
        )

        assertTrue(destination.contentEquals(byteArrayOf(8, 7, 6, 5, 4)))
        assertTrue(writes == 1)
    }

    @Test
    fun `tag editor advertises Opus and supported standard containers only`() {
        val editor = TagEditor()

        assertTrue(editor.supportsFormat("opus"))
        assertTrue(editor.supportsFormat("ogg"))
        assertTrue(editor.supportsFormat("flac"))
        assertTrue(editor.supportsFormat("mp3"))
        assertTrue(editor.supportsFormat("m4a"))
        assertTrue(editor.supportsFormat("wav"))
        assertFalse(editor.supportsFormat("aac"))
        assertFalse(editor.supportsFormat("unknown"))
    }

    @Test
    fun `track and disc totals are split for containers with numeric fields`() = runTest {
        for (file in listOf("synthetic.mp3", "aac.m4a", "synthetic.wav")) {
            val tag = editAndRead(file, trackNumber = "3/12", discNumber = "1/2")
            assertEquals(file, "3", tag.getFirst(FieldKey.TRACK))
            assertEquals(file, "12", tag.getFirst(FieldKey.TRACK_TOTAL))
            assertEquals(file, "1", tag.getFirst(FieldKey.DISC_NO))
            assertEquals(file, "2", tag.getFirst(FieldKey.DISC_TOTAL))
        }
        val flac = editAndRead("flac_44100_16_stereo.flac", trackNumber = "3/12", discNumber = "1/2")
        assertEquals("3/12", flac.getFirst(FieldKey.TRACK))
        assertEquals("1/2", flac.getFirst(FieldKey.DISC_NO))
    }

    @Test
    fun `a leading zero in the track number does not make an M4A edit fail`() = runTest {
        assertEquals("3", editAndRead("aac.m4a", trackNumber = "03").getFirst(FieldKey.TRACK))
    }

    @Test
    fun `a track number that the container cannot store still leaves the file alone`() = runTest {
        for (file in listOf("synthetic.mp3", "aac.m4a", "synthetic.wav")) {
            val original = File("src/test/resources/audio/$file").readBytes()
            val (result, saved) = edit(original, file, trackNumber = "A1")
            assertFalse(file, result.isSuccess)
            assertTrue(file, original.contentEquals(saved))
        }
    }

    @Test
    fun `changing the title keeps the stored track total`() = runTest {
        val (_, withTotal) = edit(
            File("src/test/resources/audio/synthetic.mp3").readBytes(), "synthetic.mp3", trackNumber = "3/12"
        )
        val (result, saved) = edit(withTotal, "synthetic.mp3", trackNumber = "3")
        assertTrue(result.isSuccess)
        assertEquals("12", readTag(saved, "mp3").getFirst(FieldKey.TRACK_TOTAL))
    }

    @Test
    fun `a WAV file with only an INFO chunk can be edited and keeps its audio`() = runTest {
        val original = File("src/test/resources/audio/synthetic.wav").readBytes()
        assertTrue("the fixture must have an INFO chunk", String(original, Charsets.ISO_8859_1).contains("INFO"))

        val (result, saved) = edit(original, "synthetic.wav", trackNumber = "3")

        assertTrue("${result.exceptionOrNull()}", result.isSuccess)
        assertEquals("曲名", readTag(saved, "wav").getFirst(FieldKey.TITLE))
        assertTrue(wavData(original).contentEquals(wavData(saved)))
    }

    @Test
    fun `growing and shrinking tags leave the audio of every format untouched`() = runTest {
        val m4a = fixtureBytes("aac.m4a")
        val sources = listOf(
            Triple("mp3", fixtureBytes("synthetic.mp3"), ::mp3Audio),
            Triple("m4a", m4a, ::mp4Audio),
            Triple("m4a", mp4WithIndexFirst(m4a), ::mp4Audio),
            Triple("wav", fixtureBytes("synthetic.wav"), ::wavData),
            Triple("flac", fixtureBytes("flac_44100_16_stereo.flac"), ::flacAudio)
        )
        for ((extension, original, audio) in sources) {
            var file = original
            for (comment in listOf("short", "long ".repeat(40_000), "short again")) {
                file = editComment(file, extension, comment)
                assertEquals(extension, comment, readTag(file, extension).getFirst(FieldKey.COMMENT))
                assertArrayEquals("$extension audio", audio(original), audio(file))
            }
        }
    }

    private fun fixtureBytes(name: String) = File("src/test/resources/audio/$name").readBytes()

    private suspend fun editComment(bytes: ByteArray, extension: String, comment: String): ByteArray {
        var document = bytes
        val (context, resolver, uri) = fakeSafContext { document }
        every { resolver.openOutputStream(uri, "rwt") } answers { persistingOutput { document = it } }
        every { resolver.query(any(), any(), any(), any(), any()) } returns null
        TagEditor(recoveryMetadataWriter = { _, _, _, _, _ -> }).updateTrackTags(
            context, uri,
            TagEditRequest("曲", "演者", "盤", "3/12", "Pop", "2024", "作曲", "演者", "1/2", comment, null),
            extension
        ).getOrThrow()
        return document
    }

    private fun mp3Audio(file: ByteArray): ByteArray {
        val tagged = String(file, 0, 3, Charsets.ISO_8859_1) == "ID3"
        var start = if (tagged) 10 + (6..9).fold(0) { size, i -> (size shl 7) or file[i].toInt() } else 0
        while (file[start].toInt() == 0) start++
        val hasV1 = file.size > 128 && String(file, file.size - 128, 3, Charsets.ISO_8859_1) == "TAG"
        return file.copyOfRange(start, if (hasV1) file.size - 128 else file.size)
    }

    private fun flacAudio(file: ByteArray): ByteArray {
        var position = 4
        while (true) {
            val last = file[position].toInt() and 0x80 != 0
            position += 4 + (java.nio.ByteBuffer.wrap(file, position, 4).int and 0xffffff)
            if (last) return file.copyOfRange(position, file.size)
        }
    }

    /** The sample data that the index points to, which is what a player reads. */
    private fun mp4Audio(file: ByteArray): ByteArray {
        val data = java.nio.ByteBuffer.wrap(file)
        val stco = indexOf(file, "stco") + 8
        val stsz = indexOf(file, "stsz") + 8
        val chunk = data.getInt(stco + 4)
        val size = if (data.getInt(stsz) != 0) data.getInt(stsz) else data.getInt(stsz + 8)
        assertTrue("sample outside of the file", chunk > 0 && chunk + size <= file.size)
        val chunks = (0 until data.getInt(stco)).map { data.getInt(stco + 4 + 4 * it) - chunk }
        return file.copyOfRange(chunk, chunk + size) + chunks.joinToString().toByteArray()
    }

    private fun indexOf(file: ByteArray, atom: String): Int =
        String(file, Charsets.ISO_8859_1).indexOf(atom).also { assertTrue("no $atom", it > 0) }

    /** Files made for streaming have the index in front, so a longer tag moves the audio. */
    private fun mp4WithIndexFirst(file: ByteArray): ByteArray {
        val data = java.nio.ByteBuffer.wrap(file)
        val atoms = linkedMapOf<String, ByteArray>()
        var position = 0
        while (position < file.size) {
            val size = data.getInt(position)
            atoms[String(file, position + 4, 4, Charsets.ISO_8859_1)] = file.copyOfRange(position, position + size)
            position += size
        }
        val names = atoms.keys.toList()
        assertTrue("the fixture has its index last", names.indexOf("moov") > names.indexOf("mdat"))
        val moov = atoms.getValue("moov")
        val index = java.nio.ByteBuffer.wrap(moov)
        val stco = indexOf(moov, "stco") + 8
        val shift = moov.size
        repeat(index.getInt(stco)) { index.putInt(stco + 4 + 4 * it, index.getInt(stco + 4 + 4 * it) + shift) }
        return atoms.getValue("ftyp") + moov +
            (atoms - "ftyp" - "moov").values.fold(ByteArray(0)) { all, atom -> all + atom }
    }

    private fun wavData(file: ByteArray): ByteArray {
        val buffer = java.nio.ByteBuffer.wrap(file).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        while (offset + 8 <= file.size) {
            val size = buffer.getInt(offset + 4)
            if (String(file, offset, 4, Charsets.US_ASCII) == "data") {
                return file.copyOfRange(offset + 8, offset + 8 + size)
            }
            offset += 8 + size + (size and 1)
        }
        error("no data chunk")
    }

    private suspend fun editAndRead(file: String, trackNumber: String, discNumber: String? = null): Tag {
        val (result, saved) = edit(
            File("src/test/resources/audio/$file").readBytes(), file, trackNumber, discNumber
        )
        assertTrue("$file: ${result.exceptionOrNull()?.cause}", result.isSuccess)
        return readTag(saved, file.substringAfterLast('.'))
    }

    private suspend fun edit(
        original: ByteArray,
        file: String,
        trackNumber: String,
        discNumber: String? = null
    ): Pair<Result<TagEditResult>, ByteArray> {
        var destination = original
        val (context, resolver, uri) = fakeSafContext { destination }
        every { resolver.query(any(), any(), any(), any(), any()) } returns null
        every { resolver.openOutputStream(uri, "rwt") } answers { persistingOutput { destination = it } }
        val result = TagEditor(recoveryMetadataWriter = { _, _, _, _, _ -> }).updateTrackTags(
            context = context,
            trackUri = uri,
            request = opusEditRequest().copy(title = "曲名", trackNumber = trackNumber, discNumber = discNumber),
            fileExtension = file.substringAfterLast('.')
        )
        return result to destination
    }

    private fun readTag(bytes: ByteArray, extension: String): Tag {
        val file = File(tempCacheDir, "read-back.$extension").apply { writeBytes(bytes) }
        return AudioFileIO.read(file).tag
    }

    private fun opusEditRequest() = TagEditRequest(
        title = "日本語の曲名",
        artist = "日本語の演者",
        album = "合成アルバム",
        trackNumber = "",
        genre = null,
        year = null,
        composer = null,
        albumArtist = null,
        discNumber = null,
        comment = null,
        artworkBitmap = null
    )

    private fun fakeSafContext(readTarget: () -> ByteArray): Triple<Context, ContentResolver, Uri> {
        val context = mockk<Context>()
        val resolver = mockk<ContentResolver>()
        val uri = mockk<Uri>()
        val noBackup = File(tempCacheDir, "no-backup").apply { mkdirs() }
        val files = File(tempCacheDir, "files").apply { mkdirs() }
        every { context.cacheDir } returns tempCacheDir
        every { context.filesDir } returns files
        every { context.noBackupFilesDir } returns noBackup
        every { context.contentResolver } returns resolver
        every { resolver.openInputStream(uri) } answers { ByteArrayInputStream(readTarget()) }
        return Triple(context, resolver, uri)
    }

    private fun persistingOutput(save: (ByteArray) -> Unit): OutputStream = object : ByteArrayOutputStream() {
        override fun close() {
            save(toByteArray())
            super.close()
        }
    }
}

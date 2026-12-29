package com.flactify.viewmodel

import java.io.InputStream
import java.io.OutputStream

/**
 * Copies a document only as far as its tags go. FLAC and Opus keep every tag in front of the audio,
 * so reading them does not need the other tens of megabytes.
 *
 * Only the lengths that lead to the end of the tags are read here; the tag readers still judge the
 * content. A document that does not have the expected structure is copied whole, as is every other
 * format, because MP3, M4A, WAV and Ogg Vorbis may need bytes from the end of the file.
 */
internal object AudioTagPrefix {
    fun copy(
        input: InputStream,
        output: OutputStream,
        extension: String,
        maxBytes: Long = LibraryScanner.MAX_TRACK_METADATA_COPY_BYTES
    ): Long {
        val copier = Copier(input, output, maxBytes)
        val foundEnd = when (extension) {
            "flac" -> copier.copyFlacMetadata()
            "opus" -> copier.copyOpusHeaders()
            else -> false
        }
        if (foundEnd) return copier.copied
        return copier.copied +
            LibraryScanner.copyBoundedMetadata(input, output, maxBytes - copier.copied)
    }

    private class Copier(
        private val input: InputStream,
        private val output: OutputStream,
        private val maxBytes: Long
    ) {
        private val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var copied = 0L
            private set

        /** An optional ID3v2 tag, `fLaC`, and the metadata blocks up to the one marked as last. */
        fun copyFlacMetadata(): Boolean {
            var marker = take(4) ?: return false
            if (marker.startsWith("ID3")) {
                val rest = take(6) ?: return false
                val size = rest.drop(2).fold(0) { value, byte -> (value shl 7) or (byte.toInt() and 0x7f) }
                if (!pass(size)) return false
                marker = take(4) ?: return false
            }
            if (!marker.startsWith("fLaC")) return false
            while (true) {
                val header = take(4) ?: return false
                val length = header.drop(1).fold(0) { value, byte -> (value shl 8) or (byte.toInt() and 0xff) }
                if (!pass(length)) return false
                if (header[0].toInt() and 0x80 != 0) return true
            }
        }

        /** The Ogg pages that hold the first two packets: OpusHead and OpusTags. */
        fun copyOpusHeaders(): Boolean {
            var packets = 0
            while (packets < 2) {
                val header = take(27) ?: return false
                if (!header.startsWith("OggS")) return false
                val lacing = take(header[26].toInt() and 0xff) ?: return false
                if (!pass(lacing.sumOf { it.toInt() and 0xff })) return false
                packets += lacing.count { it != 0xff.toByte() }
            }
            return true
        }

        private fun take(count: Int): ByteArray? {
            val bytes = ByteArray(count)
            var filled = 0
            while (filled < count) {
                val read = input.read(bytes, filled, count - filled)
                if (read < 0) break
                filled += read
            }
            write(bytes, filled)
            return bytes.takeIf { filled == count }
        }

        private fun pass(count: Int): Boolean {
            var left = count
            while (left > 0) {
                val read = input.read(buffer, 0, minOf(left, buffer.size))
                if (read < 0) return false
                write(buffer, read)
                left -= read
            }
            return true
        }

        private fun write(bytes: ByteArray, count: Int) {
            if (copied + count > maxBytes) {
                throw java.io.IOException("Audio document exceeds the metadata scan size limit")
            }
            output.write(bytes, 0, count)
            copied += count
        }

        private fun ByteArray.startsWith(text: String): Boolean =
            size >= text.length && text.indices.all { this[it] == text[it].code.toByte() }
    }
}

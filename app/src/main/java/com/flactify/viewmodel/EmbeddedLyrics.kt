package com.flactify.viewmodel

import java.io.InputStream
import java.nio.charset.Charset

/**
 * Reads lyrics that are stored inside MP3, WAV (ID3v2 `USLT`) and M4A (`©lyr`) files.
 *
 * [android.media.MediaMetadataRetriever] has no key for them. Every length comes from the file, so
 * each one is checked against its container and [MAX_LYRICS_BYTES] before anything is allocated.
 * Large parts such as covers and audio are skipped, which is a seek for a local document.
 */
internal object EmbeddedLyrics {
    private const val MAX_LYRICS_BYTES = 1024 * 1024
    private const val MAX_SKIPPED_IN_PLACE = 16 * 1024 * 1024

    fun supports(extension: String): Boolean = extension in setOf("mp3", "wav", "m4a")

    /** Null when the file has no lyrics or they cannot be read. The rest of the track still loads. */
    fun read(input: InputStream, extension: String): String? = try {
        val source = Source(input)
        when (extension) {
            "mp3" -> source.readId3Lyrics()
            "wav" -> source.readWavLyrics()
            "m4a" -> source.readMp4Lyrics()
            else -> null
        }
    } catch (_: Exception) {
        null
    }

    private class DamagedTagException : Exception()

    private class Source(private val input: InputStream) {
        fun bytes(count: Int): ByteArray {
            val result = bytesOrShorter(count)
            if (result.size != count) throw DamagedTagException()
            return result
        }

        private fun bytesOrShorter(count: Int): ByteArray {
            val result = ByteArray(count)
            var filled = 0
            while (filled < count) {
                val read = input.read(result, filled, count - filled)
                if (read < 0) return result.copyOf(filled)
                filled += read
            }
            return result
        }

        fun skip(count: Long) {
            var left = count
            while (left > 0) {
                val skipped = input.skip(left)
                if (skipped > 0) {
                    left -= skipped
                } else {
                    if (input.read() < 0) throw DamagedTagException()
                    left--
                }
            }
        }

        // ── ID3v2 ──

        fun readId3Lyrics(): String? {
            val header = bytesOrShorter(10)
            if (header.size < 10 || header.text(0, 3) != "ID3") return null
            val version = header[3].toInt()
            if (version !in 2..4) return null
            val unsynchronised = header[5].toInt() and 0x80 != 0
            val hasExtendedHeader = version > 2 && header[5].toInt() and 0x40 != 0
            val tagSize = header.syncSafeInt(6)
            // ID3v2.4 marks this for each frame. Before that the whole tag has to be decoded first.
            if (unsynchronised && version < 4) {
                if (tagSize > MAX_SKIPPED_IN_PLACE) return null
                val decoded = bytes(tagSize).withoutUnsynchronisation()
                return Source(decoded.inputStream()).readFrames(version, decoded.size.toLong(), hasExtendedHeader)
            }
            return readFrames(version, tagSize.toLong(), hasExtendedHeader)
        }

        private fun readFrames(version: Int, tagSize: Long, hasExtendedHeader: Boolean): String? {
            var left = tagSize
            if (hasExtendedHeader) {
                val field = bytes(4)
                // The size covers its own field in ID3v2.4 but not in ID3v2.3.
                val rest = if (version == 4) field.syncSafeInt(0) - 4L else field.int(0, 4).toLong()
                left -= 4 + rest
                if (rest < 0 || left < 0) throw DamagedTagException()
                skip(rest)
            }
            val idLength = if (version == 2) 3 else 4
            val headerLength = if (version == 2) 6 else 10
            while (left >= headerLength) {
                val header = bytes(headerLength)
                left -= headerLength
                if (header[0].toInt() == 0) return null // Padding.
                val size = when (version) {
                    2 -> header.int(3, 3)
                    3 -> header.int(4, 4)
                    else -> header.syncSafeInt(4)
                }
                if (size < 0 || size > left) throw DamagedTagException()
                left -= size
                val id = header.text(0, idLength)
                if ((id != "USLT" && id != "ULT") || size > MAX_LYRICS_BYTES) {
                    skip(size.toLong())
                    continue
                }
                val flags = if (version == 2) 0 else header[9].toInt()
                frameContent(bytes(size), version, flags)?.let(::unsynchronisedLyrics)?.let { return it }
            }
            return null
        }

        /** Null for compressed and encrypted frames, which taggers do not use for lyrics. */
        private fun frameContent(frame: ByteArray, version: Int, flags: Int): ByteArray? = when (version) {
            3 -> frame.takeIf { flags and 0xC0 == 0 }?.drop(if (flags and 0x20 != 0) 1 else 0)
            4 -> frame.takeIf { flags and 0x0C == 0 }
                ?.drop((if (flags and 0x40 != 0) 1 else 0) + (if (flags and 0x01 != 0) 4 else 0))
                ?.let { if (flags and 0x02 != 0) it.withoutUnsynchronisation() else it }
            else -> frame
        }

        /** Encoding, three letters for the language, a description that ends in zero, the text. */
        private fun unsynchronisedLyrics(content: ByteArray): String? {
            if (content.size < 5) return null
            val charset = when (content[0].toInt()) {
                0 -> Charsets.ISO_8859_1
                1 -> Charsets.UTF_16
                2 -> Charsets.UTF_16BE
                3 -> Charsets.UTF_8
                else -> return null
            }
            val width = if (charset == Charsets.UTF_16 || charset == Charsets.UTF_16BE) 2 else 1
            var end = 4
            while (end + width <= content.size && (0 until width).any { content[end + it].toInt() != 0 }) end += width
            val start = end + width
            if (start >= content.size) return null
            return content.lyrics(start, charset)
        }

        // ── WAV ──

        fun readWavLyrics(): String? {
            val header = bytesOrShorter(12)
            if (header.size < 12 || header.text(0, 4) != "RIFF" || header.text(8, 4) != "WAVE") return null
            while (true) {
                val chunk = bytesOrShorter(8)
                if (chunk.size < 8) return null
                if (chunk.text(0, 4).equals("id3 ", ignoreCase = true)) return readId3Lyrics()
                val size = (0 until 4).sumOf { (chunk[4 + it].toLong() and 0xff) shl (8 * it) }
                skip(size + (size and 1L))
            }
        }

        // ── MP4 ──

        fun readMp4Lyrics(): String? {
            var left = Long.MAX_VALUE
            for (name in listOf("moov", "udta", "meta", "ilst", LYRICS_ATOM, "data")) {
                left = enterAtom(name, left) ?: return null
                // `meta` starts with a version, `data` with a type and a locale.
                val prefix = when (name) {
                    "meta" -> 4L
                    "data" -> 8L
                    else -> 0L
                }
                if (left < prefix) throw DamagedTagException()
                skip(prefix)
                left -= prefix
            }
            if (left > MAX_LYRICS_BYTES) return null
            return bytes(left.toInt()).lyrics(0, Charsets.UTF_8)
        }

        /** Skips siblings up to [name]. Returns the length of its content, or null without one. */
        private fun enterAtom(name: String, parentLength: Long): Long? {
            var left = parentLength
            while (left >= 8) {
                val header = bytesOrShorter(8)
                if (header.size < 8) return null
                var headerLength = 8L
                var size = header.int(0, 4).toLong() and 0xffffffffL
                if (size == 1L) {
                    size = bytes(8).fold(0L) { value, byte -> (value shl 8) or (byte.toLong() and 0xff) }
                    headerLength = 16L
                } else if (size == 0L) {
                    size = left // The last atom may reach to the end of the file.
                }
                if (size < headerLength || size > left) throw DamagedTagException()
                if (header.text(4, 4) == name) return size - headerLength
                skip(size - headerLength)
                left -= size
            }
            return null
        }
    }

    private const val LYRICS_ATOM = "\u00A9lyr"

    private fun ByteArray.text(offset: Int, length: Int) = String(this, offset, length, Charsets.ISO_8859_1)

    private fun ByteArray.int(offset: Int, length: Int): Int =
        (offset until offset + length).fold(0) { value, index -> (value shl 8) or (this[index].toInt() and 0xff) }

    private fun ByteArray.syncSafeInt(offset: Int): Int =
        (offset until offset + 4).fold(0) { value, index -> (value shl 7) or (this[index].toInt() and 0x7f) }

    private fun ByteArray.drop(count: Int): ByteArray = copyOfRange(minOf(count, size), size)

    private fun ByteArray.lyrics(offset: Int, charset: Charset): String? =
        String(this, offset, size - offset, charset).trim('\u0000', '\uFEFF').takeIf { it.isNotBlank() }

    /** A zero that was inserted after 0xFF is not part of the data. */
    private fun ByteArray.withoutUnsynchronisation(): ByteArray {
        val output = java.io.ByteArrayOutputStream(size)
        var index = 0
        while (index < size) {
            output.write(this[index].toInt())
            if (this[index] == 0xff.toByte() && index + 1 < size && this[index + 1].toInt() == 0) index++
            index++
        }
        return output.toByteArray()
    }
}

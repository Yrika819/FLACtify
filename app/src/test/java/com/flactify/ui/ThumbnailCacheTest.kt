package com.flactify.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

class ThumbnailCacheTest {
    private var loads = 0

    private fun ThumbnailCache.load(uri: String, version: Long = 1L, bytes: ByteArray? = ByteArray(1_000)) =
        getOrLoad(ThumbnailKey(uri, version)) { loads++; bytes }

    @Test
    fun `scrolling back does not read the file again`() {
        val cache = ThumbnailCache(maxBytes = 10_000)
        val first = cache.load("a")
        cache.load("b")

        assertSame(first, cache.load("a"))
        assertSame(first, cache.get(ThumbnailKey("a", 1L)))
        assertEquals(2, loads)
    }

    @Test
    fun `a file without a cover is remembered but a failed read is tried again`() {
        val cache = ThumbnailCache(maxBytes = 10_000)
        assertEquals(0, cache.load("none", bytes = null).size)
        assertEquals(0, cache.load("none", bytes = null).size)
        assertEquals(1, loads)

        assertThrows(IOException::class.java) {
            cache.getOrLoad(ThumbnailKey("broken", 1L)) { throw IOException("provider unavailable") }
        }
        assertNull(cache.get(ThumbnailKey("broken", 1L)))
        assertEquals(1_000, cache.load("broken").size)
    }

    @Test
    fun `a changed file is read again`() {
        val cache = ThumbnailCache(maxBytes = 10_000)
        cache.load("a", version = 1L)
        cache.load("a", version = 2L)
        assertEquals(2, loads)
    }

    @Test
    fun `the least recently shown covers make room`() {
        val cache = ThumbnailCache(maxBytes = 4_000) // Room for three.
        listOf("a", "b", "c").forEach { cache.load(it) }
        cache.load("a")
        cache.load("d")

        assertNull(cache.get(ThumbnailKey("b", 1L)))
        assertEquals(1_000, cache.get(ThumbnailKey("a", 1L))?.size)

        cache.load("huge", bytes = ByteArray(5_000))
        assertNull(cache.get(ThumbnailKey("huge", 1L)))
        assertEquals(1_000, cache.get(ThumbnailKey("d", 1L))?.size)
    }
}

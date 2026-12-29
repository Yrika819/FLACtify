package com.flactify.ui

import com.flactify.viewmodel.PositionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SeekDragTest {
    private val playing = PositionState(positionMs = 10_000L, durationMs = 200_000L, isSeekable = true)

    @Test
    fun `playback moves once to where the drag ended`() {
        val drag = SeekDrag()
        assertEquals(10_000L, drag.shownPositionMs(playing))

        drag.moveTo(0.25f)
        assertEquals(50_000L, drag.shownPositionMs(playing))
        drag.moveTo(0.5f)
        // Playback goes on during the drag, and the thumb stays under the finger.
        assertEquals(100_000L, drag.shownPositionMs(playing.copy(positionMs = 11_000L)))

        assertEquals(100_000L, drag.release(playing))
        assertNull(drag.release(playing))
        assertEquals(10_000L, drag.shownPositionMs(playing))
    }

    @Test
    fun `an unknown or fixed position is never moved`() {
        for (position in listOf(playing.copy(durationMs = null), playing.copy(isSeekable = false))) {
            val drag = SeekDrag()
            drag.moveTo(0.5f)
            assertEquals(10_000L, drag.shownPositionMs(position))
            assertNull(drag.release(position))
        }
    }

    @Test
    fun `the end of the bar is the end of the track`() {
        val drag = SeekDrag()
        drag.moveTo(1.2f)
        assertEquals(200_000L, drag.release(playing))
    }
}

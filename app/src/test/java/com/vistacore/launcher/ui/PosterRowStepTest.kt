package com.vistacore.launcher.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Holding RIGHT along a Movies / TV Shows / Kids category row used to drop the highlight
 * out of the row every few posters and resume somewhere else.
 *
 * Two things were involved. The old stepping focused posters that were not on screen yet,
 * and the next layout threw them away (see RecyclerView.stepFocus; VodBrowserHoldKeyTest
 * exercises that on a device). And every case the handler could not answer was handed
 * back to Android's default focus search, which picks the nearest focusable anywhere in
 * the window.
 *
 * These pin the second half: the arithmetic that decides where a press goes. The rule
 * is that a null answer means "stay put" — never "let the framework decide".
 */
class PosterRowStepTest {

    private fun right(position: Int, count: Int) =
        FocusPreserve.stepTarget(position, forward = true, itemCount = count)

    private fun left(position: Int, count: Int) =
        FocusPreserve.stepTarget(position, forward = false, itemCount = count)

    @Test
    fun `a step in the middle of a row moves exactly one poster`() {
        assertEquals(41, right(position = 40, count = 812))
        assertEquals(39, left(position = 40, count = 812))
    }

    @Test
    fun `holding left runs all the way back to the first poster and stops there`() {
        var position = 30
        var presses = 0
        while (true) {
            position = left(position, count = 812) ?: break
            presses++
        }
        assertEquals("should have stepped through every poster on the way", 30, presses)
        assertEquals("should rest on the first poster", 0, position)
        assertNull("another press at the first poster goes nowhere", left(0, 812))
    }

    @Test
    fun `holding right runs to the last poster and stops there`() {
        var position = 0
        while (true) position = right(position, count = 25) ?: break
        assertEquals(24, position)
        assertNull(right(24, 25))
    }

    @Test
    fun `every position in a row has an answer inside the row`() {
        val count = 150
        for (p in 0 until count) {
            for (target in listOfNotNull(left(p, count), right(p, count))) {
                assert(target in 0 until count) { "step from $p landed outside the row at $target" }
            }
        }
    }

    @Test
    fun `a row with one poster never moves`() {
        assertNull(right(0, 1))
        assertNull(left(0, 1))
    }

    @Test
    fun `an empty row never moves`() {
        assertNull(right(0, 0))
        assertNull(left(0, 0))
    }

    @Test
    fun `a position that cannot be trusted stays put rather than guessing`() {
        // NO_POSITION (-1) is what RecyclerView reports for a view mid-rebind. The old
        // handler returned false here and the framework moved the highlight out of the
        // row; staying put costs one dropped press, and a held key repeats 50ms later.
        assertNull(right(-1, 300))
        assertNull(left(-1, 300))
        assertNull(right(300, 300))
        assertNull(left(999, 300))
    }
}

package com.amrrady.keystar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Typo effect: the printed character must be a physical neighbour of the key that was really
 * hit, chosen by the drift direction, and it must never be that key's own character. The record
 * and the print have to move together, and only a deletion that empties a long-enough record
 * may fire the effect.
 */
class TypoEngineTest {

    private fun hit(ch: Char, dx: Float, dy: Float, digits: Boolean = true): Char? =
        TypoEngine.decoyFor(
            intended = ch,
            driftX = dx,
            driftY = dy,
            isArabic = false,
            includeDigitRow = digits
        )

    @Test
    fun driftingUpRightOfTPrintsADigitToTheRight() {
        // Amr's example: aiming at T and drifting up-right prints 5 or 6.
        val printed = hit('t', 0.30f, -0.30f)
        assertNotNull(printed)
        assertTrue("up-right of t printed $printed", printed == '5' || printed == '6')
    }

    @Test
    fun driftingDownRightOfTPrintsG() {
        assertEquals('g', hit('t', 0.30f, 0.30f))
    }

    @Test
    fun driftingRightOfTPrintsY() {
        assertEquals('y', hit('t', 0.40f, 0.0f))
    }

    @Test
    fun driftingLeftOfTPrintsR() {
        assertEquals('r', hit('t', -0.40f, 0.0f))
    }

    @Test
    fun digitRowOnlyOffersDigitsWhenTheRowIsOnScreen() {
        // With the number row hidden the space above the top letter row is empty: T must then
        // print a letter that is actually on screen.
        val printed = hit('t', 0.30f, -0.30f, digits = false)
        assertNotNull(printed)
        assertTrue("up-right of t without a number row printed $printed", printed!!.isLetter())
    }

    @Test
    fun centreTapStillPrintsANeighbour() {
        val printed = hit('t', 0f, 0f)
        assertNotNull(printed)
        assertNotEquals('t', printed)
    }

    @Test
    fun printedCharacterIsNeverTheRecordedOne() {
        val drifts = listOf(
            0f to 0f, 0.4f to 0f, -0.4f to 0f, 0f to 0.4f, 0f to -0.4f,
            0.3f to 0.3f, -0.3f to -0.3f, 0.3f to -0.3f, -0.3f to 0.3f, 0.05f to 0.05f
        )
        for (ch in "abcdefghijklmnopqrstuvwxyz") {
            for ((dx, dy) in drifts) {
                val printed = hit(ch, dx, dy)
                assertNotNull("no neighbour for $ch at $dx/$dy", printed)
                assertNotEquals("printed the recorded key for $ch at $dx/$dy", ch, printed)
            }
        }
    }

    @Test
    fun printedCharacterIsAPhysicalNeighbour() {
        val centre = SpatialDecoder.keyCenter('t', false)!!
        for (ch in "abcdefghijklmnopqrstuvwxyz") {
            val printed = hit(ch, 0.25f, 0.25f)!!
            val from = SpatialDecoder.keyCenter(ch, false)!!
            val to = SpatialDecoder.keyCenter(printed, false)
                ?: continue // digits and other non-letter keys are only checked by the never-equal test
            val dist = kotlin.math.hypot((to.first - from.first).toDouble(), (to.second - from.second).toDouble())
            assertTrue("$ch -> $printed is $dist keys away", dist <= 2.6)
        }
        // sanity: the reference key really is where we think it is
        assertEquals(4f, centre.first, 0.001f)
        assertEquals(0f, centre.second, 0.001f)
    }

    @Test
    fun symbolsAndNumpadDigitsArePrintedAsTyped() {
        // '@' has no key in the letter grid, so nothing is recorded and nothing is replaced.
        assertEquals('@', TypoEngine.onKeyHit('@', 0.2f, 0.2f, isArabic = false, includeDigitRow = true))
        assertEquals('5', TypoEngine.onKeyHit('5', 0.2f, 0.2f, isArabic = false, includeDigitRow = true))
        assertTrue(!TypoEngine.hasWordInProgress())
    }

    @Test
    fun recordAndPrintStayInStepAcrossBackspaces() {
        TypoEngine.reset()
        for (ch in "test") {
            TypoEngine.onKeyHit(ch, 0.1f, 0.1f, isArabic = false, includeDigitRow = true)
        }
        assertTrue(TypoEngine.hasWordInProgress())
        assertNull(TypoEngine.onDelete(1, minLength = 2))
        assertNull(TypoEngine.onDelete(1, minLength = 2))
        assertNull(TypoEngine.onDelete(1, minLength = 2))
        val completed = TypoEngine.onDelete(1, minLength = 2)
        assertNotNull(completed)
        assertEquals("test", completed!!.word)
        assertEquals(4, completed.touches.size)
        assertTrue(!TypoEngine.hasWordInProgress())
    }

    @Test
    fun aShortWordNeverFires() {
        TypoEngine.reset()
        TypoEngine.onKeyHit('a', 0.1f, 0.1f, isArabic = false, includeDigitRow = true)
        assertNull("one character must not fire", TypoEngine.onDelete(1, minLength = 2))
        assertTrue(!TypoEngine.hasWordInProgress())
    }

    @Test
    fun aLongerWordRespectsARaisedMinimum() {
        TypoEngine.reset()
        for (ch in "cat") {
            TypoEngine.onKeyHit(ch, 0.1f, 0.1f, isArabic = false, includeDigitRow = true)
        }
        assertNull(TypoEngine.onDelete(3, minLength = 4))
        TypoEngine.reset()
        for (ch in "cats") {
            TypoEngine.onKeyHit(ch, 0.1f, 0.1f, isArabic = false, includeDigitRow = true)
        }
        val completed = TypoEngine.onDelete(4, minLength = 4)
        assertNotNull(completed)
        assertEquals("cats", completed!!.word)
    }

    @Test
    fun deletingMoreThanTheWordStillFinishesIt() {
        // Select-all delete (or a swipe that takes the whole field) clears the record in one go.
        TypoEngine.reset()
        for (ch in "word") {
            TypoEngine.onKeyHit(ch, 0.1f, 0.1f, isArabic = false, includeDigitRow = true)
        }
        val completed = TypoEngine.onDelete(12, minLength = 2)
        assertNotNull(completed)
        assertEquals("word", completed!!.word)
    }

    @Test
    fun resetEndsTheWordWithoutFiring() {
        TypoEngine.reset()
        for (ch in "test") {
            TypoEngine.onKeyHit(ch, 0.1f, 0.1f, isArabic = false, includeDigitRow = true)
        }
        TypoEngine.reset()
        assertNull(TypoEngine.onDelete(1, minLength = 2))
        assertTrue(!TypoEngine.hasWordInProgress())
    }

    @Test
    fun capitalisedWordsAreRemembered() {
        TypoEngine.reset()
        TypoEngine.onKeyHit('T', 0.1f, 0.1f, isArabic = false, includeDigitRow = true)
        for (ch in "est") {
            TypoEngine.onKeyHit(ch, 0.1f, 0.1f, isArabic = false, includeDigitRow = true)
        }
        val completed = TypoEngine.onDelete(4, minLength = 2)
        assertNotNull(completed)
        assertEquals("test", completed!!.word)
        assertTrue(completed.capitalised)
    }

    @Test
    fun arabicLettersPickArabicNeighbours() {
        TypoEngine.reset()
        val printed = TypoEngine.decoyFor(
            intended = '\u0628', // ب
            driftX = 0.3f,
            driftY = 0.3f,
            isArabic = true,
            includeDigitRow = true
        )
        assertNotNull(printed)
        assertNotEquals('\u0628', printed)
        assertTrue(printed!!.isLetter())
    }
}

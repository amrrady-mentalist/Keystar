package com.amrrady.keystar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Typo effect.
 *
 * Two things have to hold: the printed character is a physical neighbour of the key that was
 * really hit and never that key itself, and the word that gets delivered is the recorded word -
 * never the decoy text on screen, never a fragment of it, never a two-word answer from the
 * suggestion engine.
 */
class TypoEngineTest {

    /** Stands in for the editor: what the field actually holds while the spectator types. */
    private val field = StringBuilder()

    @Before
    fun setUp() {
        TypoEngine.reset()
        field.setLength(0)
    }

    private fun fieldWord(): String {
        var i = field.length
        while (i > 0 && (field[i - 1].isLetterOrDigit() || field[i - 1] == '\'' || field[i - 1] == '-')) i--
        return field.substring(i)
    }

    private fun press(ch: Char, dx: Float = 0.1f, dy: Float = 0.1f): Char {
        val printed = TypoEngine.onKeyHit(ch, dx, dy, false, true, 0f, fieldWord())
        field.append(printed)
        return printed
    }

    private fun pressWord(word: String): String {
        val out = StringBuilder()
        for (ch in word) out.append(press(ch))
        return out.toString()
    }

    private fun backspace(times: Int = 1): TypoEngine.CompletedWord? {
        var result: TypoEngine.CompletedWord? = null
        repeat(times) {
            if (field.isNotEmpty()) field.deleteCharAt(field.length - 1)
            result = TypoEngine.onDelete(1, 2, fieldWord())
        }
        return result
    }

    private fun decoy(ch: Char, dx: Float, dy: Float, digits: Boolean = true): Char? =
        TypoEngine.decoyFor(ch, dx, dy, isArabic = false, includeDigitRow = digits)

    // ---------- how the neighbour is picked ----------

    @Test
    fun driftingUpRightOfTPrintsADigitToTheRight() {
        val printed = decoy('t', 0.30f, -0.30f)
        assertNotNull(printed)
        assertTrue("up-right of t printed $printed", printed == '5' || printed == '6')
    }

    @Test
    fun driftingDownRightOfTPrintsG() {
        assertEquals('g', decoy('t', 0.30f, 0.30f))
    }

    @Test
    fun driftingRightOfTPrintsY() {
        assertEquals('y', decoy('t', 0.40f, 0.0f))
    }

    @Test
    fun driftingLeftOfTPrintsR() {
        assertEquals('r', decoy('t', -0.40f, 0.0f))
    }

    @Test
    fun digitRowOnlyOffersDigitsWhenTheRowIsOnScreen() {
        val printed = decoy('t', 0.30f, -0.30f, digits = false)
        assertNotNull(printed)
        assertTrue("up-right of t without a number row printed $printed", printed!!.isLetter())
    }

    @Test
    fun centreTapStillPrintsANeighbour() {
        val printed = decoy('t', 0f, 0f)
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
                val printed = decoy(ch, dx, dy)
                assertNotNull("no neighbour for $ch at $dx/$dy", printed)
                assertNotEquals("printed the recorded key for $ch at $dx/$dy", ch, printed)
            }
        }
    }

    @Test
    fun symbolsAndNumpadDigitsArePrintedAsTyped() {
        assertEquals('@', TypoEngine.onKeyHit('@', 0.2f, 0.2f, false, true))
        assertEquals('5', TypoEngine.onKeyHit('5', 0.2f, 0.2f, false, true))
        assertFalse(TypoEngine.hasWordInProgress())
    }

    // ---------- the delivered word is the record ----------

    @Test
    fun deliveredWordIsTheRecordedWordNotTheDecoys() {
        // "north" typed blind: the field shows neighbours, the record holds the word.
        val shown = pressWord("north")
        assertNotEquals("north", shown)
        assertTrue(TypoEngine.hasWordInProgress())

        val completed = backspace(5)
        assertNotNull("the word did not complete", completed)
        assertEquals("north", completed!!.word)
        assertEquals(5, completed.touches.size)

        // And the correction runs on the record, so the decoy text can never be the payload.
        val delivered = TypoEngine.correct(completed)
        assertEquals("north", delivered)
        assertFalse(delivered.equals(shown, ignoreCase = true))
        assertFalse(delivered.contains(" "))
    }

    @Test
    fun aTwoWordSplitIsNeverTheAnswer() {
        // The reported failure: record "noeth" (a genuine one-key miss of "north") and the
        // missed-space splitter offering "no eth" ahead of the real correction.
        assertEquals("north", TypoEngine.pickCorrection("noeth", listOf("no eth", "north")))
        assertNull(TypoEngine.pickCorrection("noeth", listOf("no eth")))
        assertFalse(TypoEngine.isPlausibleCorrection("noeth", "no eth"))
        assertTrue(TypoEngine.isPlausibleCorrection("noeth", "north"))
        assertFalse(TypoEngine.isPlausibleCorrection("noeth", "northeastern"))
        assertFalse(TypoEngine.isPlausibleCorrection("noeth", "no"))
        // A word that is already right must never be swapped for a shorter word.
        assertFalse(TypoEngine.isPlausibleCorrection("north", "not"))
    }

    @Test
    fun deviceReproDecoyMkrfgNeverDeliversNoEth() {
        // Device repro, 15 Dec: he aimed at "north" typing blind and the field showed "mkrfg";
        // the notification arrived carrying "no eth". "mkrfg" is the print of the taps
        // n-o-e-t-h: his finger landed on E instead of R, which is the one-key miss this effect
        // exists to fix, so the record was "noeth" and the missed-space splitter answered
        // "no eth".
        val drifts = listOf(
            0.3f to 0f,
            -0.3f to 0.3f,
            0.3f to 0f,
            -0.3f to 0.3f,
            -0.3f to 0f
        )
        val shown = StringBuilder()
        "noeth".forEachIndexed { i, ch -> shown.append(press(ch, drifts[i].first, drifts[i].second)) }
        assertEquals("mkrfg", shown.toString())

        val completed = backspace(5)
        assertNotNull(completed)
        assertEquals("noeth", completed!!.word)

        // What gets delivered: never the decoy text, never a two-token fragment.
        val delivered = TypoEngine.correct(completed)
        assertNotEquals("mkrfg", delivered)
        assertNotEquals("no eth", delivered)
        assertFalse("a delivered word must never contain a space", delivered.contains(" "))

        // And when the real correction is on offer, it wins over the split.
        assertEquals("north", TypoEngine.pickCorrection("noeth", listOf("no eth", "north")))
    }

    @Test
    fun anUnresolvableRecordIsDeliveredAsTypedAndNeverSplit() {
        // When the correction has nothing better to offer, the record goes out exactly as typed.
        val completed = TypoEngine.CompletedWord("noeth", emptyList(), false, false)
        val delivered = TypoEngine.correct(completed)
        assertFalse("a delivered word must never contain a space", delivered.contains(" "))
        assertEquals("noeth", delivered)
    }

    @Test
    fun recordAndPrintStayInStepAcrossBackspaces() {
        pressWord("test")
        assertNull(backspace(1))
        assertNull(backspace(1))
        assertNull(backspace(1))
        val completed = backspace(1)
        assertNotNull(completed)
        assertEquals("test", completed!!.word)
        assertFalse(TypoEngine.hasWordInProgress())
    }

    // ---------- drift between the record and the field ----------

    @Test
    fun aFieldThatNoLongerShowsOurPrintedWordDropsTheWord() {
        pressWord("north")
        // The host app (or a tapped suggestion) rewrote the word behind our back.
        field.setLength(0)
        field.append("hello")

        assertNull("a rewritten field must not fire", backspace(1))
        assertFalse("the stale record must be dropped", TypoEngine.hasWordInProgress())
    }

    @Test
    fun aKeystrokeAfterTheFieldChangedStartsAFreshRecord() {
        pressWord("nor")
        field.setLength(0)
        field.append("hello")
        pressWord("th")
        // The record now covers only what was typed after the change, and it can never be
        // delivered as if it were the whole word: deleting it leaves "hello" in the field.
        assertNull(backspace(2))
        assertFalse(TypoEngine.hasWordInProgress())
    }

    @Test
    fun textInTheFieldWeNeverTypedBlocksTheDelivery() {
        // The word we printed is gone, but the field still holds characters in that word - so
        // the record is only part of what is on screen and must not be sent as a whole word.
        field.append("x")
        pressWord("north")
        assertNull(backspace(5))
        assertFalse(TypoEngine.hasWordInProgress())
    }

    @Test
    fun resetEndsTheWordWithoutFiring() {
        pressWord("test")
        TypoEngine.reset()
        assertNull(backspace(1))
        assertFalse(TypoEngine.hasWordInProgress())
    }

    @Test
    fun aDeletionOnAnEmptyRecordDoesNothing() {
        assertNull(TypoEngine.onDelete(1, 2, ""))
        assertFalse(TypoEngine.hasWordInProgress())
    }

    // ---------- firing rules ----------

    @Test
    fun aShortWordNeverFires() {
        press('a')
        assertNull("one character must not fire", backspace(1))
        assertFalse(TypoEngine.hasWordInProgress())
    }

    @Test
    fun aLongerWordRespectsARaisedMinimum() {
        pressWord("cat")
        assertNull(TypoEngine.onDelete(3, 4, ""))
        TypoEngine.reset()
        field.setLength(0)
        pressWord("cats")
        val completed = TypoEngine.onDelete(4, 4, "")
        assertNotNull(completed)
        assertEquals("cats", completed!!.word)
    }

    @Test
    fun deletingMoreThanTheWordStillFinishesIt() {
        // Select-all, or a swipe that takes the whole field: one deletion, whole word.
        pressWord("word")
        val completed = TypoEngine.onDelete(12, 2, "")
        assertNotNull(completed)
        assertEquals("word", completed!!.word)
    }

    @Test
    fun capitalisedWordsAreRemembered() {
        press('T')
        pressWord("est")
        val completed = backspace(4)
        assertNotNull(completed)
        assertEquals("test", completed!!.word)
        assertTrue(completed!!.capitalised)
    }

    @Test
    fun arabicLettersPickArabicNeighbours() {
        val printed = TypoEngine.decoyFor('\u0628', 0.3f, 0.3f, isArabic = true, includeDigitRow = true)
        assertNotNull(printed)
        assertNotEquals('\u0628', printed)
        assertTrue(printed!!.isLetter())
    }
}

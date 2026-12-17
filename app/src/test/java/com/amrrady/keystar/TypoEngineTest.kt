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
 * Three things have to hold: the printed character is a physical neighbour of the key that was
 * really hit (and always a letter, never a digit) except for the free prefix the performer
 * chooses; the word that gets delivered is the recorded word, never the decoy text, never a
 * fragment and never a two-token answer; and the trigger fires when the field word returns to the
 * baseline it had before the spectator started typing, whatever was already on the line.
 */
class TypoEngineTest {

    /** Stands in for the editor: what the field actually holds while the spectator types. */
    private val field = StringBuilder()
    private var prefix = 0

    @Before
    fun setUp() {
        TypoEngine.reset()
        field.setLength(0)
        prefix = 0
    }

    private fun fieldWord(): String {
        var i = field.length
        while (i > 0 && (field[i - 1].isLetterOrDigit() || field[i - 1] == '\'' || field[i - 1] == '-')) i--
        return field.substring(i)
    }

    private fun press(ch: Char, dx: Float = 0.1f, dy: Float = 0.1f): Char {
        val printed = TypoEngine.onKeyHit(ch, dx, dy, false, 0f, fieldWord(), prefix)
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

    private fun decoy(ch: Char, dx: Float, dy: Float): Char? =
        TypoEngine.decoyFor(ch, dx, dy, isArabic = false)

    // ---------- how the neighbour is picked ----------

    @Test
    fun driftingUpRightOfTPrintsY() {
        // The number row is out of the map now, so the key above-right of T is Y, never 6.
        assertEquals('y', decoy('t', 0.30f, -0.30f))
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
    fun centreTapStillPrintsANeighbour() {
        val printed = decoy('t', 0f, 0f)
        assertNotNull(printed)
        assertNotEquals('t', printed)
    }

    @Test
    fun decoyIsAlwaysALetterNeverADigit() {
        // q used to give 1 and w give 2: a digit under the finger of someone typing a word.
        val drifts = listOf(
            0f to 0f, 0.4f to 0f, -0.4f to 0f, 0f to 0.4f, 0f to -0.4f,
            0.3f to 0.3f, -0.3f to -0.3f, 0.3f to -0.3f, -0.3f to 0.3f, 0.05f to 0.05f
        )
        for (ch in "abcdefghijklmnopqrstuvwxyz") {
            for ((dx, dy) in drifts) {
                val printed = decoy(ch, dx, dy)
                assertNotNull("no neighbour for $ch at $dx/$dy", printed)
                assertTrue("$ch printed a non-letter $printed", printed!!.isLetter())
                assertNotEquals("printed the recorded key for $ch", ch, printed)
            }
        }
    }

    @Test
    fun symbolsAndDigitsArePrintedAsTyped() {
        assertEquals('@', TypoEngine.onKeyHit('@', 0.2f, 0.2f, false))
        assertEquals('5', TypoEngine.onKeyHit('5', 0.2f, 0.2f, false))
        assertFalse(TypoEngine.hasWordInProgress())
    }

    // ---------- the free prefix ----------

    @Test
    fun theFirstCharactersPrintAsTypedAndTheDecoyStartsAfterThem() {
        prefix = 2
        val shown = pressWord("north")
        assertEquals('n', shown[0])
        assertEquals('o', shown[1])
        assertNotEquals('r', shown[2])
        assertNotEquals('t', shown[3])
        // The record still holds the whole word, and it is what gets delivered.
        val completed = backspace(5)
        assertNotNull(completed)
        assertEquals("north", completed!!.word)
        assertEquals("north", TypoEngine.correct(completed))
    }

    @Test
    fun aPrefixOfZeroDecoysEveryCharacter() {
        prefix = 0
        val shown = pressWord("north")
        assertNotEquals('n', shown[0])
        assertNotEquals("north", shown)
    }

    @Test
    fun aPrefixLongerThanTheWordIsHarmless() {
        prefix = 3
        val shown = pressWord("ab")
        assertEquals("ab", shown)
        val completed = backspace(2)
        assertNotNull(completed)
        assertEquals("ab", completed!!.word)
    }

    // ---------- the delivered word is the record ----------

    @Test
    fun deliveredWordIsTheRecordedWordNotTheDecoys() {
        val shown = pressWord("north")
        assertNotEquals("north", shown)
        assertTrue(TypoEngine.hasWordInProgress())

        val completed = backspace(5)
        assertNotNull("the word did not complete", completed)
        assertEquals("north", completed!!.word)
        assertEquals(5, completed.touches.size)

        val delivered = TypoEngine.correct(completed)
        assertEquals("north", delivered)
        assertFalse(delivered.equals(shown, ignoreCase = true))
        assertFalse(delivered.contains(" "))
    }

    @Test
    fun aTwoWordSplitIsNeverTheAnswer() {
        assertEquals("north", TypoEngine.pickCorrection("noeth", listOf("no eth", "north")))
        assertNull(TypoEngine.pickCorrection("noeth", listOf("no eth")))
        assertFalse(TypoEngine.isPlausibleCorrection("noeth", "no eth"))
        assertTrue(TypoEngine.isPlausibleCorrection("noeth", "north"))
        assertFalse(TypoEngine.isPlausibleCorrection("noeth", "northeastern"))
        assertFalse(TypoEngine.isPlausibleCorrection("noeth", "no"))
        assertFalse(TypoEngine.isPlausibleCorrection("north", "not"))
    }

    @Test
    fun deviceReproDecoyMkrfgNeverDeliversNoEth() {
        // Device repro, 15 Dec: he aimed at "north" typing blind and the field showed "mkrfg";
        // the notification arrived carrying "no eth". The taps were n-o-e-t-h (E for R), so the
        // record was "noeth" and the missed-space splitter answered "no eth".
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

        val delivered = TypoEngine.correct(completed)
        assertNotEquals("mkrfg", delivered)
        assertNotEquals("no eth", delivered)
        assertFalse("a delivered word must never contain a space", delivered.contains(" "))
        assertEquals("north", TypoEngine.pickCorrection("noeth", listOf("no eth", "north")))
    }

    @Test
    fun anUnresolvableRecordIsDeliveredAsTypedAndNeverSplit() {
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

    // ---------- the baseline: text already on the line ----------

    @Test
    fun firesWhenTheFieldWordReturnsToTheBaselineOnTheSameLine() {
        // He had "world" on the line, switched Typo on, the spectator typed straight after it
        // with no separator, then deleted their word: the field word came back to "world".
        field.append("world")
        pressWord("north")
        assertTrue(fieldWord().startsWith("world"))

        val completed = backspace(5)
        assertNotNull("the word must fire even though the field word is not empty", completed)
        assertEquals("north", completed!!.word)
        assertEquals("world", fieldWord())
    }

    @Test
    fun firesWhenTheBaselineWasAnEmptyWord() {
        val completed = run {
            pressWord("north")
            backspace(5)
        }
        assertNotNull(completed)
        assertEquals("north", completed!!.word)
    }

    @Test
    fun aFieldWordWithSomethingElseLeftInItDoesNotFire() {
        field.append("world")
        pressWord("north")
        // Something else is still in the word after the deletions: not the spectator's word.
        field.setLength(0)
        field.append("worldx")
        assertNull(backspace(1))
        assertFalse(TypoEngine.hasWordInProgress())
    }

    // ---------- drift between the record and the field ----------

    @Test
    fun aFieldThatNoLongerShowsOurPrintedWordDropsTheWord() {
        pressWord("north")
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
        // The record restarts at the change, so it covers only what was typed after it, and its
        // baseline is the word that was there at that moment.
        val completed = backspace(2)
        assertNotNull(completed)
        assertEquals("th", completed!!.word)
        assertEquals("hello", fieldWord())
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

    // ---------- the other ending: a word boundary ----------

    @Test
    fun aSpaceAfterTheWordFiresTheRecord() {
        // He typed the word and pressed space. The field word moves to a new empty word, so the
        // delete-back-to-the-baseline path can never see it: the boundary has to deliver it.
        pressWord("north")
        val completed = TypoEngine.onWordBoundary(2, fieldWord())
        assertNotNull("a space after the word must fire it", completed)
        assertEquals("north", completed!!.word)
        assertFalse(TypoEngine.hasWordInProgress())
    }

    @Test
    fun theWordFromABoundaryIsTheRecordNotTheDecoy() {
        val decoyText = pressWord("north")
        val completed = TypoEngine.onWordBoundary(2, fieldWord())
        assertNotNull(completed)
        assertEquals("north", completed!!.word)
        assertNotEquals(decoyText, completed!!.word)
    }

    @Test
    fun aRecordCannotFireTwiceWhenBothEndingsAreHit() {
        // Space first, then a delete back to the baseline: the boundary consumed the record, so
        // the deletion has nothing left to deliver.
        pressWord("north")
        val fromBoundary = TypoEngine.onWordBoundary(2, fieldWord())
        assertNotNull(fromBoundary)
        field.setLength(0)
        assertNull("the delete path must not fire the same record again", backspace(1))
        assertFalse(TypoEngine.hasWordInProgress())
    }

    @Test
    fun aWordAlreadyFiredByDeletingDoesNotFireOnALaterBoundary() {
        pressWord("north")
        val fromDelete = backspace(5)
        assertNotNull(fromDelete)
        assertEquals("north", fromDelete!!.word)
        assertNull(
            "the boundary must not fire a record the delete path already consumed",
            TypoEngine.onWordBoundary(2, "")
        )
    }

    @Test
    fun aBoundaryOnAWordTheFieldNoLongerShowsDoesNotFire() {
        pressWord("north")
        field.setLength(0)
        field.append("other")
        assertNull(TypoEngine.onWordBoundary(2, fieldWord()))
        assertFalse(TypoEngine.hasWordInProgress())
    }

    @Test
    fun aShortWordDoesNotFireOnABoundary() {
        press('a')
        assertNull(TypoEngine.onWordBoundary(2, fieldWord()))
        assertFalse(TypoEngine.hasWordInProgress())
    }

    @Test
    fun aBoundaryAfterAPartialDeleteDeliversWhatIsLeft() {
        // Two backspaces, then space: the deleted characters are not part of the word any more.
        pressWord("north")
        field.deleteCharAt(field.length - 1)
        field.deleteCharAt(field.length - 1)
        assertNull(TypoEngine.onDelete(2, 2, fieldWord()))
        val completed = TypoEngine.onWordBoundary(2, fieldWord())
        assertNotNull(completed)
        assertEquals("nor", completed!!.word)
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
        val printed = TypoEngine.decoyFor('\u0628', 0.3f, 0.3f, isArabic = true)
        assertNotNull(printed)
        assertNotEquals('\u0628', printed)
        assertTrue(printed!!.isLetter())
    }
}

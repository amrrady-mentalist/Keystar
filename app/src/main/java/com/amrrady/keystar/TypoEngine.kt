package com.amrrady.keystar

import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/**
 * Typo - the blind-type peek effect.
 *
 * The spectator is asked to type a word they are thinking of, without looking at the keyboard.
 * Every keystroke is recorded as the key their finger actually landed on, but the field is given
 * a physical neighbour of that key instead: a key one step away, picked by the direction the
 * touch drifted from the key's centre. The spectator sees nonsense; the record holds the word.
 *
 * The first few characters can be left alone (the performer's "correct first letters" setting),
 * so a blind typist is not wrong from the very first key: those characters print as typed and the
 * decoy starts after them.
 *
 * Decoys are always letters. The neighbouring-key map never reaches the number row, so a
 * spectator typing a word never sees a digit appear under their finger.
 *
 * Backspace removes the printed character and the recorded one in step. A word can end two ways
 * and both are a trigger: the backspace that takes the field word back to where it stood before
 * the spectator started typing, and a boundary character after the word - a space, enter, or the
 * punctuation that commits it. [correct] fixes the one or two keys that were genuinely missed,
 * and the caller dispatches the word through the normal delivery paths. Whichever ending comes
 * first consumes the record, so a word can never be delivered twice.
 *
 * Two invariants keep the delivered word honest:
 *  - The field can never hold the whole word: every character past the free prefix is printed as
 *    a different key, and the prefix is the performer's deliberate choice.
 *  - The record is only ever trusted while the field still shows the characters this object
 *    printed. Anything else that rewrites the word - a tapped suggestion, the host app's own
 *    autocorrect, a replaced field - invalidates the record, and the effect stays silent rather
 *    than dispatching part of a word.
 */
object TypoEngine {

    /** A key of the active layout and its centre, in the same key-grid units SpatialDecoder uses. */
    private data class KeyPos(val ch: Char, val x: Float, val y: Float)

    /** A drift shorter than this carries no usable direction, so the nearest key wins instead. */
    private const val DIRECTION_THRESHOLD = 0.08f

    /** Keys further apart than this are never printed as a neighbour of the key hit. */
    private const val MAX_NEIGHBOUR_DISTANCE = 2.6f

    /** How strongly a distant neighbour is penalised against one that lies in the drift direction. */
    private const val DISTANCE_PENALTY = 0.30f

    /** A correction may be this many characters shorter than the record, and this many longer. */
    private const val MAX_CORRECTION_SHORTER = 1
    private const val MAX_CORRECTION_LONGER = 2

    /** Beyond this spatial distance a "correction" is a different word, not a near miss. */
    private const val MAX_CORRECTION_DISTANCE = 1.65f

    data class CompletedWord(
        val word: String,
        val touches: List<SpatialDecoder.TouchPoint>,
        val isArabic: Boolean,
        val capitalised: Boolean
    )

    // ---- session state: the word being typed right now ----
    /** The keys the spectator really hit, in order. This is the word that gets delivered. */
    private val recorded = StringBuilder()
    /** Exactly the characters this object committed to the field, in order. */
    private val printed = StringBuilder()
    private val recordedTouches = ArrayList<SpatialDecoder.TouchPoint>()
    /** How many of [printed]'s characters have been deleted from the field but not yet settled. */
    private var deletedChars = 0
    /** The word before the cursor when this word started, i.e. the text that was already there. */
    private var baselineWord = ""
    private var sessionIsArabic = false
    private var sessionCapitalised = false

    /** True while a word is being recorded, i.e. the field and the record are mid-word. */
    fun hasWordInProgress(): Boolean = recorded.isNotEmpty()

    /** Drops the current word without dispatching anything. */
    fun reset() {
        recorded.setLength(0)
        printed.setLength(0)
        recordedTouches.clear()
        deletedChars = 0
        baselineWord = ""
        sessionIsArabic = false
        sessionCapitalised = false
    }

    /**
     * Folds deletions that were only counted into the buffers themselves, so a word that is still
     * being typed keeps its record and its print the same length as what is on screen.
     */
    private fun settlePendingDeletions() {
        if (deletedChars <= 0) return
        val keep = (recorded.length - deletedChars).coerceAtLeast(0)
        recorded.setLength(keep)
        printed.setLength(keep)
        while (recordedTouches.size > keep) {
            recordedTouches.removeAt(recordedTouches.size - 1)
        }
        deletedChars = 0
    }

    /**
     * Letters of the active layout, with centres in key-grid units: column on x, row on y.
     *
     * The number row is deliberately not part of this map. A decoy has to be a key the spectator
     * could plausibly have hit while typing a word, and "q gives 1" reads as a broken keyboard
     * rather than a slip of the finger.
     */
    private fun layoutPositions(isArabic: Boolean): List<KeyPos> {
        val out = ArrayList<KeyPos>(32)
        if (isArabic) {
            KeyboardLayoutData.arabicRows.forEachIndexed { row, keys ->
                keys.forEachIndexed { col, k -> out.add(KeyPos(k[0], col.toFloat(), row.toFloat())) }
            }
        } else {
            KeyboardLayoutData.englishRows.forEachIndexed { row, keys ->
                val offset = when (row) {
                    0 -> 0f
                    1 -> 0.5f
                    else -> 1.5f
                }
                keys.forEachIndexed { col, k -> out.add(KeyPos(k[0], col + offset, row.toFloat())) }
            }
        }
        return out
    }

    /**
     * The neighbour to print for a touch that landed on [intended] and drifted by
     * ([driftX], [driftY]) from that key's centre, in key-grid units.
     *
     * Returns null when the character has no letter key in this layout (a symbol, or a digit typed
     * from the number pad), in which case nothing is recorded and the character prints as typed.
     */
    fun decoyFor(
        intended: Char,
        driftX: Float,
        driftY: Float,
        isArabic: Boolean,
        angleJitter: Float = 0f
    ): Char? {
        val base = intended.lowercaseChar()
        val positions = layoutPositions(isArabic)
        val origin = positions.firstOrNull { it.ch == base } ?: return null

        val hasDirection = hypot(driftX, driftY) >= DIRECTION_THRESHOLD
        var ux = 0f
        var uy = 0f
        if (hasDirection) {
            val len = hypot(driftX, driftY)
            ux = driftX / len
            uy = driftY / len
            if (angleJitter != 0f) {
                // Rotate the drift a little so the same tap does not always print the same letter.
                val c = cos(angleJitter)
                val s = sin(angleJitter)
                val rx = ux * c - uy * s
                val ry = ux * s + uy * c
                ux = rx
                uy = ry
            }
        }

        var bestCh: Char? = null
        var bestScore = Float.NEGATIVE_INFINITY
        for (p in positions) {
            if (p.ch == base) continue
            val dx = p.x - origin.x
            val dy = p.y - origin.y
            val dist = hypot(dx, dy)
            if (dist < 0.01f || dist > MAX_NEIGHBOUR_DISTANCE) continue
            val score = if (hasDirection) {
                (dx / dist) * ux + (dy / dist) * uy - DISTANCE_PENALTY * dist
            } else {
                -dist
            }
            if (score > bestScore) {
                bestScore = score
                bestCh = p.ch
            }
        }
        return bestCh
    }

    /**
     * Records the key the spectator actually hit and returns the character to print.
     *
     * [fieldWord] is the word in the editor immediately before the cursor, before this keystroke
     * is committed. If the field no longer ends with the characters this object printed, the word
     * on screen is no longer the one being recorded - a suggestion was tapped, the host app
     * autocorrected it, or the field was replaced - so the old record is dropped and this
     * keystroke starts a fresh one. A record that does not match the screen is never delivered.
     *
     * [correctPrefix] characters at the start of the word print as typed, so a blind typist gets
     * the opening of the word right; the decoy starts after them.
     */
    fun onKeyHit(
        intended: Char,
        driftX: Float,
        driftY: Float,
        isArabic: Boolean,
        angleJitter: Float = 0f,
        fieldWord: String = "",
        correctPrefix: Int = 0
    ): Char {
        // Only letters take part: a digit or a symbol is not part of a word being typed blind,
        // so it is printed as typed and never recorded.
        if (!intended.isLetter()) return intended
        settlePendingDeletions()
        if (recorded.isNotEmpty() && !fieldStillShowsPrinted(fieldWord)) reset()

        val positions = layoutPositions(isArabic)
        val base = intended.lowercaseChar()
        val origin = positions.firstOrNull { it.ch == base } ?: return intended

        if (recorded.isEmpty()) {
            baselineWord = fieldWord
            sessionIsArabic = isArabic
            sessionCapitalised = intended.isUpperCase()
        }

        val decoy = if (recorded.length < correctPrefix.coerceAtLeast(0)) {
            base
        } else {
            decoyFor(intended, driftX, driftY, isArabic, angleJitter) ?: return intended
        }

        recorded.append(base)
        printed.append(decoy)
        recordedTouches.add(
            SpatialDecoder.TouchPoint(base, origin.x + driftX, origin.y + driftY)
        )
        return decoy
    }

    /**
     * Applies [count] characters being deleted from the field, and [fieldWordAfterDelete] is the
     * word left before the cursor once the deletion landed.
     *
     * Returns the finished word only when the characters deleted were the ones this object
     * printed, the field word is back to exactly what stood there before the spectator started
     * typing, and at least [minLength] characters had been recorded. Anything else - a deletion
     * that did not touch our printed characters, text we never typed still in the word, a word too
     * short to be worth dispatching - returns null, and a field that disagrees drops the record.
     */
    fun onDelete(count: Int, minLength: Int, fieldWordAfterDelete: String = ""): CompletedWord? {
        if (count <= 0 || recorded.isEmpty()) return null

        // [recorded] always holds the whole word; [deletedChars] says how much of it is already
        // gone from the field. The deletion that finishes the word therefore reports it in full.
        val stillOnScreen = printed.substring(0, printed.length - deletedChars)
        val pop = min(count, stillOnScreen.length)
        val expectedRemaining = stillOnScreen.substring(0, stillOnScreen.length - pop)
        if (!fieldWordAfterDelete.endsWith(expectedRemaining, ignoreCase = true)) {
            // The field does not agree with what we printed: the word is not ours any more.
            reset()
            return null
        }

        deletedChars += pop
        if (deletedChars < recorded.length) return null

        val word = recorded.toString()
        val touches = recordedTouches.toList()
        val isArabic = sessionIsArabic
        val capitalised = sessionCapitalised
        val baseline = baselineWord
        reset()

        // The spectator's own text is gone only when the field word is back to the baseline it
        // had before they started typing. Comparing against the baseline rather than against an
        // empty word is what makes this work when the line already carried text.
        if (!fieldWordAfterDelete.equals(baseline, ignoreCase = true)) return null
        return if (word.length >= minLength) CompletedWord(word, touches, isArabic, capitalised) else null
    }

    /**
     * Applies a boundary character that ends the word - a space, enter, or a punctuation key that
     * commits it - where [fieldWordBeforeBoundary] is the word before the cursor at that moment.
     *
     * A spectator who types the word and then hits space never deletes it, so the field word moves
     * to a new empty word and the delete-back-to-baseline path can never see it. This is the other
     * way a word ends: if the field still shows exactly what this object printed, the record is
     * finished and returned; if it shows anything else the record is not ours and is dropped.
     *
     * The record is consumed either way, so the two endings cannot both fire the same word.
     */
    fun onWordBoundary(minLength: Int, fieldWordBeforeBoundary: String = ""): CompletedWord? {
        if (recorded.isEmpty()) return null
        settlePendingDeletions()
        if (recorded.isEmpty()) return null
        if (!fieldStillShowsPrinted(fieldWordBeforeBoundary)) {
            reset()
            return null
        }
        val word = recorded.toString()
        val touches = recordedTouches.toList()
        val isArabic = sessionIsArabic
        val capitalised = sessionCapitalised
        reset()
        return if (word.length >= minLength) CompletedWord(word, touches, isArabic, capitalised) else null
    }

    private fun fieldStillShowsPrinted(fieldWord: String): Boolean =
        fieldWord.endsWith(printed, ignoreCase = true)

    /**
     * Turns the recorded keys into the word the spectator meant.
     *
     * The record is what their fingers hit, so it is usually the word already; the work is only
     * the one or two keys they genuinely missed. A record that is already a dictionary word is
     * delivered as typed, so the effect never "corrects" a word that was right. Otherwise the
     * keyboard's own typo engine decides first - the SymSpell index with the keyboard spatial
     * distance, using the real touch positions of the recorded keys - and only then the
     * suggestion engine, and only ever with a single word. The missed-space splitter is never
     * allowed to answer here: it is a suggestion-bar feature, and a two-word answer to a
     * one-word record is a fragment, not the word the spectator thought of.
     */
    fun correct(completed: CompletedWord): String {
        val typed = completed.word.trim()
        if (typed.isEmpty()) return typed
        val isArabic = completed.isArabic
        if (Dictionary.isKnownWord(typed, isArabic)) return applyCase(typed, completed)

        val candidates = ArrayList<String>(8)
        candidates.addAll(Dictionary.getTypoCorrections(typed, isArabic, 5, completed.touches))
        if (pickCorrection(typed, candidates, isArabic) == null) {
            Dictionary.getContextualSuggestions(
                currentWord = typed,
                previousWords = emptyList(),
                isArabic = isArabic,
                limit = 6,
                touchPoints = completed.touches
            ).forEach { candidates.add(it.text) }
        }
        return applyCase(pickCorrection(typed, candidates, isArabic) ?: typed, completed)
    }

    /** The best candidate that could really be the word the spectator typed, or null. */
    internal fun pickCorrection(recorded: String, candidates: List<String>, isArabic: Boolean = false): String? =
        candidates.firstOrNull { isPlausibleCorrection(recorded, it, isArabic) }

    /**
     * A correction has to be a single word, about the same length as the record, and only a key or
     * two away from it. Anything with a space in it is a missed-space split, anything far longer
     * or shorter came from a different word, and anything further away than a near miss is a
     * different word entirely - in all three cases the record itself is the better answer.
     */
    internal fun isPlausibleCorrection(recorded: String, candidate: String, isArabic: Boolean = false): Boolean {
        if (candidate.isBlank()) return false
        if (candidate.any { it.isWhitespace() }) return false
        if (!candidate.all { it.isLetter() || it == '\'' || it == '\u2019' || it == '-' }) return false
        val diff = candidate.length - recorded.length
        if (diff !in -MAX_CORRECTION_SHORTER..MAX_CORRECTION_LONGER) return false
        val distance = SpatialDecoder.spatialDistance(recorded.lowercase(), candidate.lowercase(), isArabic)
        return distance <= MAX_CORRECTION_DISTANCE
    }

    private fun applyCase(word: String, completed: CompletedWord): String {
        if (!completed.capitalised || word.isEmpty()) return word
        return word[0].uppercaseChar() + word.substring(1)
    }
}

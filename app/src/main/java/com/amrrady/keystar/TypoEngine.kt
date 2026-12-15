package com.amrrady.keystar

import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Typo - the blind-type peek effect.
 *
 * The spectator is asked to type a word they are thinking of, without looking at the keyboard.
 * Every keystroke is recorded as the key their finger actually landed on, but the field is given
 * a physical neighbour of that key instead: a key one step away, picked by the direction the
 * touch drifted from the key's centre. Aiming at T and drifting up-right prints 5 or 6, drifting
 * down-right prints G. The spectator sees nonsense; the record holds the real word.
 *
 * Backspace removes the printed character and the recorded one in step. The backspace that
 * empties the record is the trigger: [correct] fixes the one or two keys that were genuinely
 * missed, and the caller dispatches the word through the normal delivery paths.
 *
 * The printed character is never the recorded one, so the field cannot leak the word, and the
 * record and the print are only ever changed together here, so they cannot drift apart.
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

    data class CompletedWord(
        val word: String,
        val touches: List<SpatialDecoder.TouchPoint>,
        val isArabic: Boolean,
        val capitalised: Boolean
    )

    // ---- session state: the word being typed right now ----
    private val recorded = StringBuilder()
    private val recordedTouches = ArrayList<SpatialDecoder.TouchPoint>()
    private var deletedChars = 0
    private var sessionIsArabic = false
    private var sessionCapitalised = false

    /** True while a word is being recorded, i.e. the field and the record are mid-word. */
    fun hasWordInProgress(): Boolean = recorded.isNotEmpty()

    /** Drops the current word without dispatching anything. */
    fun reset() {
        recorded.setLength(0)
        recordedTouches.clear()
        deletedChars = 0
        sessionIsArabic = false
        sessionCapitalised = false
    }

    /**
     * Keys of the active layout, with centres in key-grid units: column on x, row on y, and the
     * optional number row one row above the letters at y = -1.
     */
    private fun layoutPositions(isArabic: Boolean, includeDigitRow: Boolean): List<KeyPos> {
        val out = ArrayList<KeyPos>(48)
        if (isArabic) {
            if (includeDigitRow) {
                // Ten digits spread over the eleven-column Arabic letter grid.
                KeyboardLayoutData.arabicNumberRow.forEachIndexed { i, d ->
                    out.add(KeyPos(d[0], 1.1f * i + 0.05f, -1f))
                }
            }
            KeyboardLayoutData.arabicRows.forEachIndexed { row, keys ->
                keys.forEachIndexed { col, k -> out.add(KeyPos(k[0], col.toFloat(), row.toFloat())) }
            }
        } else {
            if (includeDigitRow) {
                KeyboardLayoutData.numberRow.forEachIndexed { i, d ->
                    out.add(KeyPos(d[0], i.toFloat(), -1f))
                }
            }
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
     * Returns null when the character has no key in this layout (a symbol, or a digit typed from
     * the number pad), in which case nothing is recorded and the character is printed as typed.
     */
    fun decoyFor(
        intended: Char,
        driftX: Float,
        driftY: Float,
        isArabic: Boolean,
        includeDigitRow: Boolean,
        angleJitter: Float = 0f
    ): Char? {
        val base = intended.lowercaseChar()
        val positions = layoutPositions(isArabic, includeDigitRow)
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
     * Records the key the spectator actually hit and returns the character to print instead.
     *
     * The record only grows when a decoy is actually printed, so the field and the record stay
     * the same length, and the printed character is never the recorded one.
     */
    fun onKeyHit(
        intended: Char,
        driftX: Float,
        driftY: Float,
        isArabic: Boolean,
        includeDigitRow: Boolean,
        angleJitter: Float = 0f
    ): Char {
        // Only letters take part: a digit or a symbol is not part of a word being typed blind,
        // so it is printed as typed and never recorded.
        if (!intended.isLetter()) return intended
        val positions = layoutPositions(isArabic, includeDigitRow)
        val base = intended.lowercaseChar()
        val origin = positions.firstOrNull { it.ch == base } ?: return intended
        val decoy = decoyFor(intended, driftX, driftY, isArabic, includeDigitRow, angleJitter) ?: return intended

        if (recorded.isEmpty()) {
            sessionIsArabic = isArabic
            sessionCapitalised = intended.isUpperCase()
        }
        recorded.append(base)
        recordedTouches.add(
            SpatialDecoder.TouchPoint(base, origin.x + driftX, origin.y + driftY)
        )
        return decoy
    }

    /**
     * Applies [count] characters being deleted from the field.
     *
     * Returns the finished word when this deletion emptied the record and at least [minLength]
     * characters had been recorded; null when the word is still in progress, when nothing was
     * being recorded, or when the word was too short to be worth dispatching.
     */
    fun onDelete(count: Int, minLength: Int): CompletedWord? {
        if (count <= 0 || recorded.isEmpty()) return null
        // The whole word stays in the record; only the count of deleted characters grows. A
        // deletion that empties the word reports the word in full, not whatever was left of it.
        deletedChars += count
        if (deletedChars < recorded.length) return null
        val word = recorded.toString()
        val touches = recordedTouches.toList()
        val isArabic = sessionIsArabic
        val capitalised = sessionCapitalised
        reset()
        return if (word.length >= minLength) CompletedWord(word, touches, isArabic, capitalised) else null
    }

    /**
     * Turns the recorded keys into the word the spectator meant.
     *
     * The record is what their fingers hit, so it is usually the word already; the work is only
     * the one or two keys they genuinely missed. A record that is already a dictionary word is
     * delivered as typed, so the effect never "corrects" a word that was right. Otherwise the
     * keyboard's own engine decides: the SymSpell index with the keyboard spatial distance, using
     * the real touch positions of the recorded keys (the same path the suggestion bar uses).
     */
    fun correct(completed: CompletedWord): String {
        val typed = completed.word.trim()
        if (typed.isEmpty()) return typed
        val isArabic = completed.isArabic
        var delivered = if (Dictionary.isKnownWord(typed, isArabic)) {
            typed
        } else {
            val suggestions = Dictionary.getContextualSuggestions(
                currentWord = typed,
                previousWords = emptyList(),
                isArabic = isArabic,
                limit = 3,
                touchPoints = completed.touches
            )
            suggestions.firstOrNull { it.text.isNotBlank() }?.text
                ?: Dictionary.getTypoCorrections(typed, isArabic, 1, completed.touches).firstOrNull()
                ?: typed
        }
        if (completed.capitalised && delivered.isNotEmpty()) {
            delivered = delivered[0].uppercaseChar() + delivered.substring(1)
        }
        return delivered
    }
}

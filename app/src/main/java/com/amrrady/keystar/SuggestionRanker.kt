package com.amrrady.keystar

/**
 * Ordering rule for the suggestion bar.
 *
 * The pipeline scores every candidate and sorts by score. When the word already typed is a
 * complete dictionary word, its exact match carries a large fixed bonus plus a much better
 * corpus rank than any longer form of the same word, so it always won the top slot: typing
 * "the exact one" put "one" first and pushed "ones" / "one's" behind it.
 *
 * This rule only reorders one case: a *different form of the same word* that the keyboard has
 * already been taught follows the same previous word goes above the bare echo. The echo is
 * not dropped, it just moves down one place.
 *
 * It deliberately does not touch words that merely share a prefix ("the" -> "them"), so it
 * cannot promote an unrelated word above the one he typed.
 */
object SuggestionRanker {

    /** Endings that turn a base word into another form of the same word. */
    private val INFLECTIONAL_SUFFIXES = listOf("'s", "\u2019s", "s", "es", "ed", "d", "ing", "er", "est", "ly")

    /** True when [candidate] is [base] plus a regular inflectional ending. */
    fun isInflectionalVariant(base: String, candidate: String): Boolean {
        if (base.isEmpty() || candidate.length <= base.length) return false
        if (!candidate.startsWith(base, ignoreCase = true)) return false
        val rest = candidate.substring(base.length).lowercase()
        return INFLECTIONAL_SUFFIXES.contains(rest)
    }

    /**
     * Moves the highest-scoring context-supported inflectional variant of [query] above the
     * bare echo of [query]. Returns a new list; the input order is kept in every other case.
     */
    fun <T> promoteContextVariant(
        items: List<T>,
        query: String,
        key: (T) -> String,
        hasContext: (T) -> Boolean
    ): List<T> {
        if (items.size < 2 || query.isEmpty()) return items
        val top = items.first()
        if (!key(top).equals(query, ignoreCase = true)) return items

        val promoteAt = items.indexOfFirst { item ->
            isInflectionalVariant(query, key(item)) && hasContext(item)
        }
        if (promoteAt <= 0) return items

        val reordered = ArrayList<T>(items.size)
        reordered.add(items[promoteAt])
        items.forEachIndexed { index, item -> if (index != promoteAt) reordered.add(item) }
        return reordered
    }

    /**
     * Puts a spelling correction first when the word actually typed is not a word.
     *
     * SymSpell already finds the correction; the problem was its position. A typo fix is scored
     * with a heavy per-edit penalty, so any prefix completion and the generic fallback words
     * ranked above it. When nothing he typed is a real word, the fix is the only useful first
     * suggestion. A word he really typed, or one from his personal dictionary, is left alone.
     */
    fun <T> promoteCorrection(
        items: List<T>,
        queryIsKnownWord: Boolean,
        isCorrection: (T) -> Boolean
    ): List<T> {
        if (items.size < 2 || queryIsKnownWord) return items
        val correctionAt = items.indexOfFirst { isCorrection(it) }
        if (correctionAt <= 0) return items

        val reordered = ArrayList<T>(items.size)
        reordered.add(items[correctionAt])
        items.forEachIndexed { index, item -> if (index != correctionAt) reordered.add(item) }
        return reordered
    }
}

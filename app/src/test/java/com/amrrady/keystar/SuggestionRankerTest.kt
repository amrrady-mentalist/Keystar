package com.amrrady.keystar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SuggestionRankerTest {

    private data class Cand(val word: String, val context: Boolean)

    private fun order(words: List<Pair<String, Boolean>>, query: String): List<String> =
        SuggestionRanker.promoteContextVariant(
            items = words.map { Cand(it.first, it.second) },
            query = query,
            key = { it.word },
            hasContext = { it.context }
        ).map { it.word }

    @Test
    fun inflectionalVariantsAreRecognised() {
        assertTrue(SuggestionRanker.isInflectionalVariant("one", "ones"))
        assertTrue(SuggestionRanker.isInflectionalVariant("one", "one's"))
        assertTrue(SuggestionRanker.isInflectionalVariant("walk", "walking"))
        assertTrue(SuggestionRanker.isInflectionalVariant("walk", "walked"))
        assertTrue(SuggestionRanker.isInflectionalVariant("quick", "quickly"))
    }

    @Test
    fun unrelatedWordsSharingAPrefixAreNotVariants() {
        assertFalse("'them' is not another form of 'the'", SuggestionRanker.isInflectionalVariant("the", "them"))
        assertFalse(SuggestionRanker.isInflectionalVariant("one", "oneness"))
        assertFalse(SuggestionRanker.isInflectionalVariant("one", "one"))
        assertFalse(SuggestionRanker.isInflectionalVariant("one", "on"))
        assertFalse(SuggestionRanker.isInflectionalVariant("", "one"))
    }

    @Test
    fun contextSupportedVariantGoesAboveTheBareEcho() {
        val ordered = order(listOf("one" to false, "ones" to false, "one's" to true), "one")
        assertEquals(listOf("one's", "one", "ones"), ordered)
    }

    @Test
    fun withoutContextTheEchoStaysFirst() {
        val ordered = order(listOf("one" to false, "ones" to false, "one's" to false), "one")
        assertEquals(listOf("one", "ones", "one's"), ordered)
    }

    @Test
    fun theEchoItselfIsNeverTreatedAsTheVariant() {
        val ordered = order(listOf("one" to true, "ones" to false), "one")
        assertEquals(listOf("one", "ones"), ordered)
    }

    @Test
    fun anUnrelatedPrefixMatchIsNotPromoted() {
        // "them" has context, but it is a different word, not another form of "the".
        val ordered = order(listOf("the" to false, "them" to true, "theme" to false), "the")
        assertEquals(listOf("the", "them", "theme"), ordered)
    }

    @Test
    fun orderingIsLeftAloneWhenTheEchoIsNotFirst() {
        val ordered = order(listOf("ones" to false, "one's" to true, "one" to false), "one")
        assertEquals(listOf("ones", "one's", "one"), ordered)
    }

    @Test
    fun emptyQueryAndSingleItemsAreSafe() {
        assertEquals(listOf("one"), order(listOf("one" to true), "one"))
        assertEquals(listOf("one", "ones"), order(listOf("one" to false, "ones" to true), ""))
    }
}

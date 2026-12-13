package com.amrrady.keystar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SuggestionRankerTest {

    private data class Cand(val word: String, val context: Boolean)

    private data class Sugg(val text: String, val correction: Boolean)

    private fun correctOrder(words: List<Pair<String, Boolean>>, known: Boolean): List<String> =
        SuggestionRanker.promoteCorrection(
            items = words.map { Sugg(it.first, it.second) },
            queryIsKnownWord = known,
            isCorrection = { it.correction }
        ).map { it.text }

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

    @Test
    fun aMisspelledWordLeadsWithItsCorrection() {
        val ordered = correctOrder(listOf("recieveing" to false, "Hello" to false, "receive" to true), known = false)
        assertEquals(listOf("receive", "recieveing", "Hello"), ordered)
    }

    @Test
    fun aRealWordKeepsItsOwnOrder() {
        val ordered = correctOrder(listOf("form" to false, "forms" to false, "from" to true), known = true)
        assertEquals(listOf("form", "forms", "from"), ordered)
    }

    @Test
    fun nothingMovesWhenThereIsNoCorrection() {
        val ordered = correctOrder(listOf("Hello" to false, "OK" to false), known = false)
        assertEquals(listOf("Hello", "OK"), ordered)
    }

    @Test
    fun aCorrectionAlreadyFirstStaysPut() {
        val ordered = correctOrder(listOf("receive" to true, "Hello" to false), known = false)
        assertEquals(listOf("receive", "Hello"), ordered)
    }
}

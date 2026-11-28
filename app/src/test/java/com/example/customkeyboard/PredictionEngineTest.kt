package com.example.customkeyboard

import org.junit.Assert.*
import org.junit.Test

class PredictionEngineTest {

    @Test
    fun testKeyboardDistanceCalculations() {
        // 'g' and 'i' vs 'g' and 'o'
        val distGO = Dictionary.KeyboardDistance.distance("giod", "good", isArabic = false)
        val distGA = Dictionary.KeyboardDistance.distance("giod", "glad", isArabic = false)
        // "giod" to "good": substitute 'i' with 'o' (adjacent on QWERTY: i is row 0 col 7, o is row 0 col 8, dist 1.0)
        assertTrue("giod ($distGO) should be closer to good than to glad ($distGA)", distGO < distGA)
    }

    @Test
    fun testTypoCorrectionsWithoutFullAssets() {
        // Even before asset loading, common typo overrides and keyboard distance fuzzy matching should be available
        val becuaseCorr = Dictionary.getTypoCorrections("becuase", isArabic = false)
        assertTrue("becuase should suggest because", becuaseCorr.contains("because"))

        val tehCorr = Dictionary.getTypoCorrections("teh", isArabic = false)
        assertTrue("teh should suggest the", tehCorr.contains("the"))

        val defCorr = Dictionary.getTypoCorrections("definately", isArabic = false)
        assertTrue("definately should suggest definitely", defCorr.contains("definitely"))

        val recCorr = Dictionary.getTypoCorrections("recieve", isArabic = false)
        assertTrue("recieve should suggest receive", recCorr.contains("receive"))

        val govCorr = Dictionary.getTypoCorrections("goverment", isArabic = false)
        assertTrue("goverment should suggest government", govCorr.contains("government"))
    }

    @Test
    fun testTrigramNextWordPrediction() {
        val nextWords = Dictionary.getNextWords(listOf("going", "am", "I"), isArabic = false)
        assertTrue("Next words for 'I am going' should suggest 'to'", nextWords.contains("to"))
    }

    @Test
    fun testPrefixScoring() {
        val suggestions = Dictionary.getContextualSuggestions("gover", listOf(), isArabic = false, limit = 3).map { it.text.lowercase() }
        assertTrue("Suggestions for 'gover' should include 'government' or 'govern'", suggestions.any { it.startsWith("govern") })
    }

    @Test
    fun testLanguageIsolationEnglishAndArabic() {
        // In English keyboard mode: suggestions must be English only, never Arabic
        val enSuggestions = Dictionary.getContextualSuggestions("", listOf(), isArabic = false, limit = 3)
        assertEquals(3, enSuggestions.size)
        assertTrue(enSuggestions.all { Dictionary.isMatchingLanguage(it.text, isArabic = false) })
        assertFalse(enSuggestions.any { Dictionary.isMatchingLanguage(it.text, isArabic = true) })

        // In Arabic keyboard mode: suggestions must be Arabic only, never English
        val arSuggestions = Dictionary.getContextualSuggestions("", listOf(), isArabic = true, limit = 3)
        assertEquals(3, arSuggestions.size)
        assertTrue(arSuggestions.all { Dictionary.isMatchingLanguage(it.text, isArabic = true) })
        assertFalse(arSuggestions.any { Dictionary.isMatchingLanguage(it.text, isArabic = false) })
    }

    @Test
    fun testSuggestionLimitAndNoHighlighting() {
        val suggestions = Dictionary.getContextualSuggestions("th", listOf(), isArabic = false, limit = 3)
        assertTrue("Suggestions count must be at most 3", suggestions.size <= 3)
        // No highlighting on any suggested words
        for (item in suggestions) {
            assertFalse("Suggested word '${item.text}' should not have isPrimary highlight", item.isPrimary)
            assertFalse("Suggested word '${item.text}' should not have isCorrection highlight", item.isCorrection)
        }
    }

    @Test
    fun testSymSpellFirstLetterTypoCorrection() {
        val qordCorr = Dictionary.getTypoCorrections("qord", isArabic = false, limit = 5)
        assertTrue("'qord' should recover 'word' even with mistyped first letter: $qordCorr", qordCorr.contains("word"))

        val hsndCorr = Dictionary.getTypoCorrections("hsnd", isArabic = false, limit = 5)
        assertTrue("'hsnd' should recover 'hand': $hsndCorr", hsndCorr.contains("hand"))
    }

    @Test
    fun testSpatialTouchCoordinateBias() {
        // Typing "fot" where 'f' is tapped near 'f', 'o' near 'o', 't' drifted strongly toward 'r' (index 3, y=0)
        val fotPointsTowardFor = listOf(
            SpatialDecoder.TouchPoint('f', 3.5f, 1.0f),
            SpatialDecoder.TouchPoint('o', 8.0f, 0.0f),
            SpatialDecoder.TouchPoint('t', 3.45f, 0.0f) // right next to 'r' at (3.0, 0.0)
        )
        val distToFor = SpatialDecoder.spatialDistance("fot", "for", isArabic = false, touchPoints = fotPointsTowardFor)
        val distToFit = SpatialDecoder.spatialDistance("fot", "fit", isArabic = false, touchPoints = fotPointsTowardFor)
        assertTrue("Tap drifting from 't' to 'r' ($distToFor) should favor 'for' over 'fit' ($distToFit)", distToFor < distToFit)

        // Tap drifting on 'giod' where 'i' was tapped on its right edge (7.48f, closer to 'o'=8.0f than center 'i'=7.0f)
        val giodPointsNearO = listOf(
            SpatialDecoder.TouchPoint('g', 4.5f, 1.0f),
            SpatialDecoder.TouchPoint('i', 7.48f, 0.0f),
            SpatialDecoder.TouchPoint('o', 8.0f, 0.0f),
            SpatialDecoder.TouchPoint('d', 2.5f, 1.0f)
        )
        val suggestions = Dictionary.getContextualSuggestions("giod", emptyList(), isArabic = false, limit = 3, touchPoints = giodPointsNearO)
            .map { it.text.lowercase() }
        assertTrue("Spatial touch bias on 'giod' should suggest 'good': $suggestions", suggestions.contains("good"))
    }

    @Test
    fun testMissedSpaceCompoundWordSplitting() {
        val iamSuggestions = Dictionary.getContextualSuggestions("iam", emptyList(), isArabic = false, limit = 5)
            .map { it.text }
        assertTrue("'iam' should suggest 'I am': $iamSuggestions", iamSuggestions.contains("I am"))

        val goodMorningSuggestions = Dictionary.getContextualSuggestions("goodmorning", emptyList(), isArabic = false, limit = 5)
            .map { it.text.lowercase() }
        assertTrue("'goodmorning' should suggest 'good morning': $goodMorningSuggestions", goodMorningSuggestions.contains("good morning"))

        val thankYouSuggestions = Dictionary.getContextualSuggestions("thankyou", emptyList(), isArabic = false, limit = 5)
            .map { it.text.lowercase() }
        assertTrue("'thankyou' should suggest 'thank you': $thankYouSuggestions", thankYouSuggestions.contains("thank you"))

        val arSplitSuggestions = Dictionary.getContextualSuggestions("\u0627\u0644\u062d\u0645\u062f\u0644\u0644\u0647", emptyList(), isArabic = true, limit = 5)
            .map { it.text }
        assertTrue("'الحمدلله' should suggest 'الحمد لله': $arSplitSuggestions", arSplitSuggestions.contains("\u0627\u0644\u062d\u0645\u062f \u0644\u0644\u0647"))
    }

    @Test
    fun testContractionAndArabicNextWordPredictions() {
        val imNext = Dictionary.getNextWords(listOf("I'm"), isArabic = false, limit = 5)
        assertTrue("Next word after I'm should include 'sorry' or 'good': $imNext", imNext.contains("sorry") || imNext.contains("good"))

        val arNext = Dictionary.getNextWords(listOf("\u0627\u0644\u062e\u064a\u0631", "\u0635\u0628\u0627\u062d"), isArabic = true, limit = 5)
        assertTrue("Next word after 'صباح الخير' should include 'يا': $arNext", arNext.contains("\u064a\u0627"))
    }
}

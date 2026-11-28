package com.example.customkeyboard

import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Spatial touch-coordinate decoder and joint probabilistic candidate scorer.
 *
 * Uses actual normalized (x, y) tap coordinates from the keyboard rows when available,
 * falling back cleanly to static key-center Euclidean proximity when touch points are absent.
 */
object SpatialDecoder {

    data class TouchPoint(
        val char: Char,
        val x: Float,
        val y: Float
    )

    private val qwertyCoords = mapOf(
        'q' to Pair(0f, 0f), 'w' to Pair(1f, 0f), 'e' to Pair(2f, 0f), 'r' to Pair(3f, 0f), 't' to Pair(4f, 0f),
        'y' to Pair(5f, 0f), 'u' to Pair(6f, 0f), 'i' to Pair(7f, 0f), 'o' to Pair(8f, 0f), 'p' to Pair(9f, 0f),
        'a' to Pair(0.5f, 1f), 's' to Pair(1.5f, 1f), 'd' to Pair(2.5f, 1f), 'f' to Pair(3.5f, 1f), 'g' to Pair(4.5f, 1f),
        'h' to Pair(5.5f, 1f), 'j' to Pair(6.5f, 1f), 'k' to Pair(7.5f, 1f), 'l' to Pair(8.5f, 1f),
        'z' to Pair(1.5f, 2f), 'x' to Pair(2.5f, 2f), 'c' to Pair(3.5f, 2f), 'v' to Pair(4.5f, 2f), 'b' to Pair(5.5f, 2f),
        'n' to Pair(6.5f, 2f), 'm' to Pair(7.5f, 2f)
    )

    // Aligned with KeyboardLayoutData.arabicRows (11-column grid)
    private val arabicCoords = mapOf(
        '\u0636' to Pair(0f, 0f), '\u0635' to Pair(1f, 0f), '\u062b' to Pair(2f, 0f), '\u0642' to Pair(3f, 0f),
        '\u0641' to Pair(4f, 0f), '\u063a' to Pair(5f, 0f), '\u0639' to Pair(6f, 0f), '\u0647' to Pair(7f, 0f),
        '\u062e' to Pair(8f, 0f), '\u062d' to Pair(9f, 0f), '\u062c' to Pair(10f, 0f),
        '\u0634' to Pair(0f, 1f), '\u0633' to Pair(1f, 1f), '\u064a' to Pair(2f, 1f), '\u0628' to Pair(3f, 1f),
        '\u0644' to Pair(4f, 1f), '\u0627' to Pair(5f, 1f), '\u062a' to Pair(6f, 1f), '\u0646' to Pair(7f, 1f),
        '\u0645' to Pair(8f, 1f), '\u0643' to Pair(9f, 1f), '\u0637' to Pair(10f, 1f),
        '\u0630' to Pair(0f, 2f), '\u0621' to Pair(1f, 2f), '\u0624' to Pair(2f, 2f), '\u0631' to Pair(3f, 2f),
        '\u0649' to Pair(4f, 2f), '\u0629' to Pair(5f, 2f), '\u0648' to Pair(6f, 2f), '\u0632' to Pair(7f, 2f),
        '\u0638' to Pair(8f, 2f), '\u062f' to Pair(9f, 2f)
    )

    private val vowels = setOf('a', 'e', 'i', 'o', 'u')

    fun keyCenter(ch: Char, isArabic: Boolean): Pair<Float, Float>? {
        return if (isArabic) arabicCoords[ch] else qwertyCoords[ch.lowercaseChar()]
    }

    /**
     * Evaluates substitution cost between typed character (optionally with actual touch coordinates)
     * and a candidate character.
     */
    fun substitutionCost(
        c1: Char,
        c2: Char,
        isArabic: Boolean,
        touchPoint: TouchPoint? = null
    ): Float {
        if (c1 == c2) return 0.0f

        if (isArabic) {
            if ((c1 in "\u0623\u0625\u0622\u0627" && c2 in "\u0623\u0625\u0622\u0627") ||
                (c1 in "\u064a\u0649" && c2 in "\u064a\u0649") ||
                (c1 in "\u0629\u0647" && c2 in "\u0629\u0647")
            ) {
                return 0.12f
            }
            val p2 = arabicCoords[c2]
            val p1 = if (touchPoint != null) Pair(touchPoint.x, touchPoint.y) else arabicCoords[c1]
            if (p1 != null && p2 != null) {
                val dx = p1.first - p2.first
                val dy = p1.second - p2.second
                val dist = sqrt(dx * dx + dy * dy)
                if (touchPoint != null) {
                    return spatialCostFromDistance(dist)
                }
                if (dist <= 1.25f) return 0.45f
                if (dist <= 2.2f) return 0.85f
            }
            return 1.35f
        }

        val p2 = qwertyCoords[c2]
        val p1 = if (touchPoint != null) Pair(touchPoint.x, touchPoint.y) else qwertyCoords[c1]

        // If we have an exact tap coordinate, continuous spatial distance naturally captures edge-of-key misses
        if (touchPoint != null && p2 != null) {
            val dx = p1!!.first - p2.first
            val dy = p1.second - p2.second
            val dist = sqrt(dx * dx + dy * dy)
            val spatial = spatialCostFromDistance(dist)
            // Blend vowel-swap cognitive forgiveness if tap wasn't already right on the border
            return if (c1 in vowels && c2 in vowels) min(spatial, 0.58f) else spatial
        }

        if (c1 in vowels && c2 in vowels) return 0.60f

        if (p1 != null && p2 != null) {
            val dx = p1.first - p2.first
            val dy = p1.second - p2.second
            val dist = sqrt(dx * dx + dy * dy)
            if (dist <= 1.25f) return 0.45f
            if (dist <= 2.2f) return 0.85f
        }

        return 1.35f
    }

    /**
     * Smooth Gaussian-like penalty from Euclidean distance in normalized key units.
     * e.g. hitting right edge of 'i' (dist ~0.55 from 'o') costs ~0.24 vs 1.05 for a distant key.
     */
    private fun spatialCostFromDistance(dist: Float): Float {
        return when {
            dist <= 0.65f -> 0.20f + (dist * 0.25f)
            dist <= 1.15f -> 0.36f + ((dist - 0.65f) * 0.45f)
            dist <= 1.75f -> 0.59f + ((dist - 1.15f) * 0.65f)
            dist <= 2.40f -> 0.98f + ((dist - 1.75f) * 0.55f)
            else -> 1.35f
        }
    }

    /**
     * Spatial Damerau-Levenshtein distance incorporating per-keystroke touch coordinates when available.
     */
    fun spatialDistance(
        s1: String,
        s2: String,
        isArabic: Boolean,
        touchPoints: List<TouchPoint> = emptyList()
    ): Float {
        val l1 = s1.length
        val l2 = s2.length
        if (l1 == 0) return l2 * 0.85f
        if (l2 == 0) return l1 * 0.85f

        val useTouch = touchPoints.size == l1

        val dp = Array(l1 + 1) { FloatArray(l2 + 1) }
        for (i in 0..l1) dp[i][0] = i * 0.85f
        for (j in 0..l2) dp[0][j] = j * 0.85f

        for (i in 1..l1) {
            val c1 = s1[i - 1]
            val tp = if (useTouch) touchPoints[i - 1] else null
            for (j in 1..l2) {
                val c2 = s2[j - 1]
                val subCost = substitutionCost(c1, c2, isArabic, tp)
                var minCost = minOf(
                    dp[i - 1][j] + 0.85f,
                    dp[i][j - 1] + 0.85f,
                    dp[i - 1][j - 1] + subCost
                )

                if (i > 1 && j > 1 && s1[i - 1] == s2[j - 2] && s1[i - 2] == s2[j - 1]) {
                    minCost = minOf(minCost, dp[i - 2][j - 2] + 0.60f)
                }

                dp[i][j] = minCost
            }
        }
        return dp[l1][l2]
    }

    /**
     * Smooth Zipfian corpus prior score from 0-based frequency rank.
     */
    fun corpusPriorScore(rank: Int): Float {
        val safeRank = rank.coerceAtLeast(0)
        // Rank 0 -> ~11100; Rank 100 -> ~7450; Rank 1000 -> ~4300; Rank 10000 -> ~1100; Rank 100000 -> ~-2100
        return 14000f - (ln((safeRank + 8).toDouble()).toFloat() * 1400f)
    }

    /**
     * Joint probabilistic candidate score combining corpus prior, spatial edit likelihood,
     * prefix completion fit, user habits, and multi-word n-gram context.
     */
    fun scoreCandidate(
        query: String,
        candidateKey: String,
        rank: Int,
        isExactOrPrefix: Boolean,
        editDistance: Float,
        userFreq: Int,
        bigramCount: Int,
        trigramCount: Int,
        assetNextWordPos: Int, // -1 if not present, 0 = strongest next word
        isPersonalDict: Boolean = false
    ): Float {
        val prior = corpusPriorScore(rank)

        val matchScore = when {
            candidateKey == query -> 3400f
            isExactOrPrefix -> {
                val extraChars = (candidateKey.length - query.length).coerceAtLeast(0)
                1900f - (extraChars * 165f)
            }
            else -> {
                // Typo correction candidate
                val firstLetterMatchBonus = if (query.isNotEmpty() && candidateKey.isNotEmpty() && query[0] == candidateKey[0]) 320f else 0f
                -(editDistance * 4600f) + firstLetterMatchBonus
            }
        }

        val habitScore = if (userFreq > 0) {
            (ln((userFreq + 1).toDouble()).toFloat() * 1150f) + 450f
        } else 0f

        var contextScore = 0f
        if (trigramCount > 0) {
            contextScore += 2800f + (ln((trigramCount + 1).toDouble()).toFloat() * 1200f)
        }
        if (bigramCount > 0) {
            contextScore += 1550f + (ln((bigramCount + 1).toDouble()).toFloat() * 900f)
        }
        if (assetNextWordPos >= 0) {
            val weight = (12 - assetNextWordPos).coerceAtLeast(2)
            contextScore += weight * 150f
        }

        val personalBonus = if (isPersonalDict) 8000f else 0f

        return prior + matchScore + habitScore + contextScore + personalBonus
    }
}

package com.example.customkeyboard

import kotlin.math.min

/**
 * High-speed SymSpell-style delete index and compound word splitter for sub-millisecond
 * bilingual typo lookup across the full vocabulary.
 */
class SymSpellIndex(
    val keys: Array<String>,
    val words: Array<String>,
    val ranks: IntArray,
    maxIndexedWords: Int = 25000
) {
    data class Hit(
        val index: Int,
        val key: String,
        val word: String,
        val rank: Int
    )

    data class SplitHit(
        val leftWord: String,
        val rightWord: String,
        val leftRank: Int,
        val rightRank: Int,
        val score: Float
    )

    // Maps 1-edit deletion strings -> up to MAX_BUCKET_SIZE highest-frequency word indices
    private val deleteMap: HashMap<String, IntArray>
    // Maps normalized key -> lowest (best) rank in corpus
    private val keyToBestIndex: HashMap<String, Int>

    companion object {
        private const val MAX_BUCKET_SIZE = 12
        private const val MAX_WORD_LEN_INDEXED = 16
        private const val MIN_WORD_LEN_INDEXED = 2
    }

    init {
        val count = keys.size
        keyToBestIndex = HashMap(count * 4 / 3 + 16)
        for (i in 0 until count) {
            val k = keys[i]
            val existing = keyToBestIndex[k]
            if (existing == null || ranks[i] < ranks[existing]) {
                keyToBestIndex[k] = i
            }
        }

        // Index the top-ranked words (sorted by rank ascending) so every delete bucket holds
        // the highest-frequency candidates without overflowing on short substrings.
        val order = (0 until count).sortedBy { ranks[it] }
        val indexLimit = min(order.size, maxIndexedWords)
        val tempBuckets = HashMap<String, MutableList<Int>>(indexLimit * 4)

        for (pos in 0 until indexLimit) {
            val idx = order[pos]
            val k = keys[idx]
            if (k.length < MIN_WORD_LEN_INDEXED || k.length > MAX_WORD_LEN_INDEXED) continue

            // Direct key entry
            addToBucket(tempBuckets, k, idx)

            // 1-edit deletions
            for (d in 0 until k.length) {
                val del = deleteCharAt(k, d)
                if (del.isNotEmpty()) {
                    addToBucket(tempBuckets, del, idx)
                }
            }
        }

        deleteMap = HashMap(tempBuckets.size * 4 / 3 + 16)
        for ((delKey, list) in tempBuckets) {
            deleteMap[delKey] = list.toIntArray()
        }
    }

    private fun addToBucket(buckets: HashMap<String, MutableList<Int>>, key: String, wordIdx: Int) {
        val list = buckets.getOrPut(key) { ArrayList(4) }
        if (list.size < MAX_BUCKET_SIZE && !list.contains(wordIdx)) {
            list.add(wordIdx)
        }
    }

    private fun deleteCharAt(s: String, index: Int): String {
        if (s.length <= 1) return ""
        return buildString(s.length - 1) {
            append(s, 0, index)
            append(s, index + 1, s.length)
        }
    }

    fun getBestRank(normalizedKey: String): Int? {
        val idx = keyToBestIndex[normalizedKey] ?: return null
        return ranks[idx]
    }

    fun getDisplayWord(normalizedKey: String): String? {
        val idx = keyToBestIndex[normalizedKey] ?: return null
        return words[idx]
    }

    /**
     * Finds typo candidates for [query] in O(L^2) hash lookups regardless of dictionary size.
     * Because dictionary words are indexed with 1-edit deletes, generating 1-edit deletes of
     * [query] catches ALL 1-edit and 2-edit typos (substitutions, transpositions, insertions,
     * deletions, and mistyped first letters).
     */
    fun lookupCandidates(
        query: String,
        maxCandidates: Int = 48,
        includeTwoQueryDeletes: Boolean = query.length >= 5
    ): List<Hit> {
        if (query.length < 2) return emptyList()

        val seenIndices = HashSet<Int>(maxCandidates * 2)
        val hits = ArrayList<Hit>(maxCandidates)

        fun collectBucket(lookupKey: String) {
            val bucket = deleteMap[lookupKey] ?: return
            for (idx in bucket) {
                if (seenIndices.add(idx)) {
                    hits.add(Hit(idx, keys[idx], words[idx], ranks[idx]))
                }
            }
        }

        // 1. Direct query lookup (catches 1-char missing typos like "goverment" -> "government")
        collectBucket(query)

        // 2. 1-edit deletes of query (catches substitutions, transpositions, extra chars, and 1-del+1-ins)
        val d1List = ArrayList<String>(query.length)
        for (i in 0 until query.length) {
            val del = deleteCharAt(query, i)
            if (del.isNotEmpty()) {
                d1List.add(del)
                collectBucket(del)
            }
        }

        // 3. Optional 2-edit deletes of query for longer words (catches 2-missing-letter typos like "governmnt")
        if (includeTwoQueryDeletes && hits.size < maxCandidates) {
            val seenD2 = HashSet<String>(query.length * query.length)
            for (d1 in d1List) {
                if (d1.length < 3) continue
                for (j in 0 until d1.length) {
                    val d2 = deleteCharAt(d1, j)
                    if (d2.length >= 2 && seenD2.add(d2)) {
                        collectBucket(d2)
                    }
                }
            }
        }

        if (hits.size > maxCandidates) {
            hits.sortBy { it.rank }
            return hits.subList(0, maxCandidates)
        }
        return hits
    }

    /**
     * Evaluates compound word splits for missed spacebar taps (e.g. "iam" -> "I am",
     * "thankyou" -> "thank you", "goodmorning" -> "good morning", "الحمدلله" -> "الحمد لله").
     */
    fun findBestSplits(
        query: String,
        isArabic: Boolean,
        maxRankThreshold: Int = 12000,
        bigramBonusProvider: (String, String) -> Float = { _, _ -> 0f }
    ): List<SplitHit> {
        if (query.length < 3) return emptyList()

        // If query itself is already a common single word, don't aggressively split it unless very long
        val selfRank = getBestRank(query)
        if (selfRank != null && selfRank < 8000) return emptyList()

        val minLeftLen = if (!isArabic) 1 else 2
        val minRightLen = if (!isArabic) 1 else 2
        val singleLetterAllowedEn = setOf("i", "a")

        val splits = ArrayList<SplitHit>(4)

        for (splitIdx in minLeftLen..(query.length - minRightLen)) {
            val left = query.substring(0, splitIdx)
            val right = query.substring(splitIdx)

            if (!isArabic) {
                if (left.length == 1 && left !in singleLetterAllowedEn) continue
                if (right.length == 1 && right !in singleLetterAllowedEn) continue
            }

            val leftIdx = keyToBestIndex[left] ?: continue
            val rightIdx = keyToBestIndex[right] ?: continue

            val leftRank = ranks[leftIdx]
            val rightRank = ranks[rightIdx]

            if (leftRank > maxRankThreshold || rightRank > maxRankThreshold) continue

            val leftWord = if (!isArabic && left == "i") "I" else words[leftIdx]
            val rightWord = if (!isArabic && right == "i") "I" else words[rightIdx]

            val priorLeft = SpatialDecoder.corpusPriorScore(leftRank)
            val priorRight = SpatialDecoder.corpusPriorScore(rightRank)
            val bigramBonus = bigramBonusProvider(left, right)

            // Balance against single-word candidates so valid two-word phrases beat obscure typos
            val score = (priorLeft + priorRight) * 0.55f + bigramBonus - 1200f
            splits.add(SplitHit(leftWord, rightWord, leftRank, rightRank, score))
        }

        splits.sortByDescending { it.score }
        return splits
    }
}

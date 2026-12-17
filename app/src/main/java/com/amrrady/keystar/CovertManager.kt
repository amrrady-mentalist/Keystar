package com.amrrady.keystar

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import android.util.Log
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

class CovertManager private constructor(private val context: Context) {

    companion object {
        @Volatile
        private var sharedInstance: CovertManager? = null

        /**
         * The single CovertManager for the whole process.
         *
         * CustomKeyboardService and MainActivity each used to construct their own instance, and
         * TriggerManager keeps a weak reference to whichever one registered last. Opening Settings
         * therefore re-pointed the trigger dispatcher at the Activity's instance, so a trigger
         * fired afterwards ran against a manager with empty live session state (revealIndex,
         * hasFinalizedRevealPeriod, isRevealCompleted, consecutiveSpaceCount, hasFinalizedPeriod,
         * lastFetchedApiValue). Settings themselves live in SharedPreferences, but the in-flight
         * covert session has to be shared, so every caller now asks for this instance.
         */
        fun getInstance(context: Context): CovertManager {
            return sharedInstance ?: synchronized(this) {
                sharedInstance ?: CovertManager(context.applicationContext).also { sharedInstance = it }
            }
        }
    }

    private val prefs: SharedPreferences = context.getSharedPreferences("covert_engine_prefs", Context.MODE_PRIVATE)

    data class CovertPreset(
        val id: String,
        val category: String,
        val label: String,
        val text: String
    )

    // Check whether ANY of the magic effects using triggers is active
    fun isAnyMagicEffectActive(): Boolean {
        return isCovertActive || isMathEnabled || isDeletePeekEnabled || isTextPeekEnabled || isTextReplaceEnabled
    }

    // Master armed state
    var isCovertActive: Boolean
        get() = prefs.getBoolean("key_covert_active", false)
        set(value) {
            prefs.edit().putBoolean("key_covert_active", value).apply()
        }

    // Pre-saved cover sentence displayed on line 1
    var coverSentence: String
        get() = prefs.getString("key_cover_sentence", "Today we need to review all the project requirements.") ?: "Today we need to review all the project requirements."
        set(value) {
            prefs.edit().putString("key_cover_sentence", value).apply()
        }

    // Position of cover sentence character
    var coverSentenceIndex: Int
        get() = prefs.getInt("key_cover_sentence_index", 0)
        set(value) {
            prefs.edit().putInt("key_cover_sentence_index", value).apply()
        }

    // Captured secret word from double-space gesture (e.g., "elephant" or "Sam")
    var capturedSecretWord: String
        get() = prefs.getString("key_captured_secret_word", "Sam") ?: "Sam"
        set(value) {
            prefs.edit().putString("key_captured_secret_word", value).apply()
        }

    // Has the secret word been captured during this active covert session?
    var isSecretWordCaptured: Boolean
        get() = prefs.getBoolean("key_is_secret_captured", false)
        set(value) {
            prefs.edit().putBoolean("key_is_secret_captured", value).apply()
        }

    // Reveal position on spectator lines: 0 = 1st letter, 1 = 2nd letter, 2 = 3rd letter, -1 = Last letter
    var revealLetterPosition: Int
        get() = prefs.getInt("key_reveal_letter_pos", 0)
        set(value) {
            prefs.edit().putInt("key_reveal_letter_pos", value).apply()
        }

    // Covert Typing Mode: "standard" (Cover sentence + spectator reveal) vs "reveal" (Covert Reveal: API info live typing, ends with .)
    var covertMode: String
        get() = prefs.getString("key_covert_mode", "standard") ?: "standard"
        set(value) {
            prefs.edit().putString("key_covert_mode", value).apply()
        }

    // Live state tracking for Covert Reveal
    var revealIndex: Int = 0
    var hasFinalizedRevealPeriod: Boolean = false
    var isRevealCompleted: Boolean = false

    // Inject API settings
    var isInjectApiEnabled: Boolean
        get() = prefs.getBoolean("key_inject_api_enabled", false)
        set(value) {
            prefs.edit().putBoolean("key_inject_api_enabled", value).apply()
        }

    var injectApiUrl: String
        get() = prefs.getString("key_inject_api_url", "https://api.inject.app/v1/event") ?: "https://api.inject.app/v1/event"
        set(value) {
            prefs.edit().putString("key_inject_api_url", value).apply()
        }

    var injectApiKey: String
        get() = prefs.getString("key_inject_api_key", "") ?: ""
        set(value) {
            prefs.edit().putString("key_inject_api_key", value).apply()
        }

    // Stealth mechanics
    /**
     * Retired. The space-bar hold now belongs to the Typo effect and arms/disarms it, so covert
     * typing no longer reads this flag. The key is kept so an existing setting is not lost, but
     * nothing acts on it today; covert is armed from the 123 key's own long press or the effects
     * panel.
     */
    var stealthSpacebarTrigger: Boolean
        get() = prefs.getBoolean("key_spacebar_trigger", true)
        set(value) {
            prefs.edit().putBoolean("key_spacebar_trigger", value).apply()
        }

    var stealthHapticFeedback: Boolean
        get() = prefs.getBoolean("key_haptic_feedback", true)
        set(value) {
            prefs.edit().putBoolean("key_haptic_feedback", value).apply()
        }

    // Covert typing secret word transmission toggles
    var covertSendToInject: Boolean
        get() = prefs.getBoolean("key_covert_send_inject", true)
        set(value) {
            prefs.edit().putBoolean("key_covert_send_inject", value).apply()
        }

    var covertLocalNotification: Boolean
        get() = prefs.getBoolean("key_covert_local_notification", true)
        set(value) {
            prefs.edit().putBoolean("key_covert_local_notification", value).apply()
        }

    // Dispatch secret word immediately after double space (no trigger needed)
    var covertSendImmediately: Boolean
        get() = prefs.getBoolean("key_covert_send_immediately", true)
        set(value) {
            prefs.edit().putBoolean("key_covert_send_immediately", value).apply()
        }

    // ---------- Math Magic Effect (N.list) ----------
    var isMathEnabled: Boolean
        get() = prefs.getBoolean("key_math_enabled", false)
        set(value) {
            prefs.edit().putBoolean("key_math_enabled", value).apply()
        }

    var mathEquation: String
        get() = prefs.getString("key_math_equation", "") ?: ""
        set(value) {
            prefs.edit().putString("key_math_equation", value).apply()
        }

    // Mode: "total" (Formula Total) or "line" (Specific Line Content)
    var mathTargetMode: String
        get() = prefs.getString("key_math_target_mode", "total") ?: "total"
        set(value) {
            prefs.edit().putString("key_math_target_mode", value).apply()
        }

    // 1-indexed target line number (e.g. 1, 2, 3, 4, 5...)
    var mathTargetLine: Int
        get() = prefs.getInt("key_math_target_line", 3)
        set(value) {
            prefs.edit().putInt("key_math_target_line", value).apply()
        }

    var mathSendToInject: Boolean
        get() = prefs.getBoolean("key_math_send_inject", true)
        set(value) {
            prefs.edit().putBoolean("key_math_send_inject", value).apply()
        }

    var mathLocalNotification: Boolean
        get() = prefs.getBoolean("key_math_local_notification", false)
        set(value) {
            prefs.edit().putBoolean("key_math_local_notification", value).apply()
        }

    fun evaluateMathFromText(text: String): Long? {
        val values = MathEquationEngine.lineValues(text)
        if (values.isEmpty()) return null
        return MathEquationEngine.evaluate(mathEquation, values)
    }

    /**
     * Extracts either the calculated formula total or a specific line's number/content based on configured mode.
     */
    fun extractMathPayload(text: String): String? {
        if (text.isBlank()) return null
        if (mathTargetMode == "line") {
            // First check numeric values per line
            val numValues = MathEquationEngine.lineValues(text)
            val targetIdx = mathTargetLine - 1
            if (targetIdx in numValues.indices) {
                return numValues[targetIdx].toString()
            }
            // Fallback to raw lines of text
            val rawLines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (targetIdx in rawLines.indices) {
                val line = rawLines[targetIdx]
                val match = Regex("""-?\d+""").find(line)?.value
                return match ?: line
            }
            return null
        } else {
            val total = evaluateMathFromText(text) ?: return null
            return total.toString()
        }
    }

    // ---------- Delete Peek Magic Effect (N.list) ----------
    var isDeletePeekEnabled: Boolean
        get() = prefs.getBoolean("key_delete_peek_enabled", false)
        set(value) {
            prefs.edit().putBoolean("key_delete_peek_enabled", value).apply()
        }

    var deletePeekSendToInject: Boolean
        get() = prefs.getBoolean("key_delete_peek_send_inject", true)
        set(value) {
            prefs.edit().putBoolean("key_delete_peek_send_inject", value).apply()
        }

    var deletePeekLocalNotification: Boolean
        get() = prefs.getBoolean("key_delete_peek_local_notification", true)
        set(value) {
            prefs.edit().putBoolean("key_delete_peek_local_notification", value).apply()
        }

    // ---------- Any Word / Line Peek Magic Effect ----------
    var isTextPeekEnabled: Boolean
        get() = prefs.getBoolean("key_text_peek_enabled", false)
        set(value) {
            prefs.edit().putBoolean("key_text_peek_enabled", value).apply()
        }

    // Mode: "all" (All text written in area), "cursor_line" / "last_word" (Whole line content cursor is on), "line" (Preselected line)
    var textPeekMode: String
        get() = prefs.getString("key_text_peek_mode", "all") ?: "all"
        set(value) {
            prefs.edit().putString("key_text_peek_mode", value).apply()
        }

    // 1-indexed target line number for line peek mode
    var textPeekTargetLine: Int
        get() = prefs.getInt("key_text_peek_target_line", 1)
        set(value) {
            prefs.edit().putInt("key_text_peek_target_line", value).apply()
        }

    var textPeekSendToInject: Boolean
        get() = prefs.getBoolean("key_text_peek_send_inject", true)
        set(value) {
            prefs.edit().putBoolean("key_text_peek_send_inject", value).apply()
        }

    var textPeekLocalNotification: Boolean
        get() = prefs.getBoolean("key_text_peek_local_notification", true)
        set(value) {
            prefs.edit().putBoolean("key_text_peek_local_notification", value).apply()
        }

    // ---------- Typo (blind-type peek) Magic Effect ----------
    // Records the key the spectator really hits and prints a physical neighbour of it instead.
    var isTypoEnabled: Boolean
        get() = prefs.getBoolean("key_typo_enabled", false)
        set(value) {
            prefs.edit().putBoolean("key_typo_enabled", value).apply()
        }

    // Shortest recorded word that may fire the effect, so a stray backspace can never dispatch.
    var typoMinLength: Int
        get() = prefs.getInt("key_typo_min_length", 2).coerceIn(2, 5)
        set(value) {
            prefs.edit().putInt("key_typo_min_length", value.coerceIn(2, 5)).apply()
        }

    // How many characters at the start of the word print as typed, so a blind typist is not
    // wrong from the first key. The decoy starts after them.
    var typoCorrectPrefix: Int
        get() = prefs.getInt("key_typo_correct_prefix", 2).coerceIn(0, 3)
        set(value) {
            prefs.edit().putInt("key_typo_correct_prefix", value.coerceIn(0, 3)).apply()
        }

    var typoSendToInject: Boolean
        get() = prefs.getBoolean("key_typo_send_inject", true)
        set(value) {
            prefs.edit().putBoolean("key_typo_send_inject", value).apply()
        }

    var typoLocalNotification: Boolean
        get() = prefs.getBoolean("key_typo_local_notification", true)
        set(value) {
            prefs.edit().putBoolean("key_typo_local_notification", value).apply()
        }

    /**
     * Extracts payload for Universal Text Peek based on current mode and text around cursor in writing area.
     * In "cursor_line" (or "last_word") mode, extracts the entire content of the line the cursor is currently on.
     */
    fun extractTextPeekPayload(textBefore: String, textAfter: String = ""): String? {
        if (textBefore.isEmpty() && textAfter.isEmpty()) return null

        return when (textPeekMode) {
            "cursor_line", "last_word" -> {
                // Beginning of current line: after the last '\n' before cursor
                val lastNewline = textBefore.lastIndexOf('\n')
                val lineBefore = if (lastNewline >= 0) textBefore.substring(lastNewline + 1) else textBefore

                // End of current line: before the first '\n' after cursor
                val firstNewline = textAfter.indexOf('\n')
                val lineAfter = if (firstNewline >= 0) textAfter.substring(0, firstNewline) else textAfter

                val cursorLine = (lineBefore + lineAfter).trim()
                if (cursorLine.isNotEmpty()) {
                    cursorLine
                } else {
                    // Fallback: If cursor is on a blank line, pick the most recent non-blank line in textBefore
                    val nonBlankLines = textBefore.lines().map { it.trim() }.filter { it.isNotEmpty() }
                    nonBlankLines.lastOrNull()
                }
            }
            "line" -> {
                val fullText = textBefore + textAfter
                val lines = fullText.lines().map { it.trim() }.filter { it.isNotEmpty() }
                val targetIdx = textPeekTargetLine - 1
                if (targetIdx in lines.indices) {
                    lines[targetIdx]
                } else if (lines.isNotEmpty()) {
                    lines.last()
                } else null
            }
            else -> { // "all"
                val fullText = (textBefore + textAfter).trim()
                fullText.ifEmpty { null }
            }
        }
    }

    // ---------- API Text Replace (Remote Variable Replacement) ----------
    var isTextReplaceEnabled: Boolean
        get() = prefs.getBoolean("key_text_replace_enabled", false)
        set(value) {
            prefs.edit().putBoolean("key_text_replace_enabled", value).apply()
        }

    // Placeholder in writing area (e.g. "--value--" or "{{value}}", or empty to replace entire text)
    var replacePlaceholder: String
        get() = prefs.getString("key_replace_placeholder", "--value--") ?: ""
        set(value) {
            prefs.edit().putString("key_replace_placeholder", value).apply()
        }

    // Custom API URL to fetch / poll the replacement value from (defaults to inject URL if blank)
    var replaceApiUrl: String
        get() = prefs.getString("key_replace_api_url", "") ?: ""
        set(value) {
            prefs.edit().putString("key_replace_api_url", value).apply()
        }

    var replaceApiKey: String
        get() = prefs.getString("key_replace_api_key", "") ?: ""
        set(value) {
            prefs.edit().putString("key_replace_api_key", value).apply()
        }

    // Cached last received replacement value from API (e.g. "Tom Hanks")
    var lastFetchedApiValue: String
        get() = prefs.getString("key_last_fetched_api_value", "Tom Hanks") ?: "Tom Hanks"
        set(value) {
            prefs.edit().putString("key_last_fetched_api_value", value).apply()
        }

    // Specific Pre-saved Custom Text / Fallback value (e.g. "time time time" or "Tom Hanks")
    var replaceFallbackValue: String
        get() = prefs.getString("key_replace_fallback_value", "Tom Hanks") ?: "Tom Hanks"
        set(value) {
            prefs.edit().putString("key_replace_fallback_value", value).apply()
        }

    // Replacement value source mode: "api" (Received information from API) or "custom" (Specific pre-saved text)
    var replaceSourceMode: String
        get() = prefs.getString("key_replace_source_mode", "api") ?: "api"
        set(value) {
            prefs.edit().putString("key_replace_source_mode", value).apply()
        }

    // Replacement Target Mode: "tag" (default, placeholder tag or all text if empty) vs "cursor_line" (replaces the line cursor is on)
    var replaceTargetMode: String
        get() = prefs.getString("key_replace_target_mode", "tag") ?: "tag"
        set(value) {
            prefs.edit().putString("key_replace_target_mode", value).apply()
        }

    // Option to replace current cursor line: replaces full line cursor is on after any trigger
    var replaceCurrentLine: Boolean
        get() = replaceTargetMode == "cursor_line" || prefs.getBoolean("key_replace_current_line", false)
        set(value) {
            prefs.edit().putBoolean("key_replace_current_line", value).apply()
            replaceTargetMode = if (value) "cursor_line" else "tag"
        }

    /**
     * Resolves the string to be revealed in Covert Reveal mode from the API or fallback.
     */
    fun getEffectiveApiRevealValue(): String {
        val apiVal = lastFetchedApiValue.trim()
        if (apiVal.isNotEmpty()) return apiVal
        val fallback = replaceFallbackValue.trim()
        if (fallback.isNotEmpty()) return fallback
        return "Tom Hanks"
    }

    /**
     * Resets the typing state for Covert Reveal so typing begins anew.
     */
    fun resetRevealSession() {
        revealIndex = 0
        hasFinalizedRevealPeriod = false
        isRevealCompleted = false
    }

    /**
     * Enter Key behavior setting:
     * - "auto_effect": Based on active effect (multi-line effects like Math/TextPeek/Covert act as newline; non-multi-line or API text replace performs search action after info is received)
     * - "auto_field": Based on the writing area (single-line field performs editor action like Search/Done; multi-line field performs newline)
     * - "newline_only": Enter key always acts as enter to go to the next line only
     * - "search_only": Enter key always clicks search / sends editor action only
     */
    var enterKeyBehavior: String
        get() = prefs.getString("key_enter_behavior", "auto_field") ?: "auto_field"
        set(value) {
            prefs.edit().putString("key_enter_behavior", value).apply()
        }

    /**
     * Resolves the effective replacement string based on the chosen source mode.
     */
     fun getEffectiveReplacementValue(): String {
         return if (replaceSourceMode == "custom") {
             replaceFallbackValue.ifEmpty { "Tom Hanks" }
         } else {
             lastFetchedApiValue.ifEmpty { replaceFallbackValue.ifEmpty { "Tom Hanks" } }
         }
     }

    /**
     * Synchronously fetches the latest replacement value from the configured API / Webhook.
     * Always checks the API for the latest information with cache disabled.
     */
    fun fetchLatestApiValueSync(): String {
        var endpoint = replaceApiUrl.trim()
        if (endpoint.isEmpty()) {
            endpoint = injectApiUrl.trim()
        }
        if (endpoint.isEmpty()) {
            val fallback = replaceFallbackValue
            lastFetchedApiValue = fallback
            return fallback
        }

        if (!endpoint.startsWith("http://") && !endpoint.startsWith("https://")) {
            endpoint = "https://$endpoint"
        }

        try {
            val url = URL(endpoint)
            val connection = url.openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.connectTimeout = 4000
            connection.readTimeout = 4000
            connection.useCaches = false
            connection.setRequestProperty("Cache-Control", "no-cache, no-store, must-revalidate")
            connection.setRequestProperty("Pragma", "no-cache")
            connection.setRequestProperty("Accept", "application/json, text/plain, */*")
            val key = if (replaceApiKey.isNotBlank()) replaceApiKey.trim() else injectApiKey.trim()
            if (key.isNotBlank()) {
                connection.setRequestProperty("Authorization", "Bearer $key")
            }

            val code = connection.responseCode
            val isSuccess = code in 200..299
            val responseBody = if (isSuccess) {
                connection.inputStream.bufferedReader().use { it.readText() }
            } else {
                connection.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
            }

            if (isSuccess && responseBody.isNotBlank()) {
                val extracted = extractCleanApiValue(responseBody)
                if (extracted.isNotBlank()) {
                    lastFetchedApiValue = extracted
                    return extracted
                }
            }
        } catch (e: Exception) {
            Log.e("CovertManager", "Error fetching latest API value: ${e.message}")
        }

        return lastFetchedApiValue.ifEmpty { replaceFallbackValue.ifEmpty { "Tom Hanks" } }
    }

    /**
     * Extracts clean information from an API response (JSON or plain text) without any "1." or "1: " or key "1" artifacts.
     */
    fun extractCleanApiValue(rawResponse: String): String {
        val trimmed = rawResponse.trim()
        if (trimmed.isEmpty()) return ""

        var extracted = ""

        // 1. Try parsing as JSONObject
        if (trimmed.startsWith("{") && trimmed.endsWith("}")) {
            try {
                val json = JSONObject(trimmed)
                extracted = extractFromJsonObject(json)
            } catch (_: Exception) {
                extracted = trimmed
            }
        }
        // 2. Try parsing as JSONArray
        else if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            try {
                val array = JSONArray(trimmed)
                if (array.length() > 0) {
                    val firstItem = array.get(0)
                    extracted = when (firstItem) {
                        is JSONObject -> extractFromJsonObject(firstItem)
                        is String -> firstItem
                        else -> firstItem.toString()
                    }
                }
            } catch (_: Exception) {
                extracted = trimmed
            }
        } else {
            extracted = trimmed
        }

        if (extracted.isBlank()) {
            extracted = trimmed
        }

        return cleanItemArtifacts(extracted)
    }

    private fun extractFromJsonObject(json: JSONObject): String {
        // Priority 1: Common specific keys used in mentalism & webhooks (including "1", "selection", "selection1")
        val priorityKeys = listOf(
            "1", "selection", "selection1", "selection_1",
            "value", "text", "result", "payload", "data",
            "name", "info", "item", "item1", "answer",
            "word", "title", "output", "message", "response",
            "content", "query", "search", "choice", "0"
        )

        for (key in priorityKeys) {
            if (json.has(key) && !json.isNull(key)) {
                val obj = json.get(key)
                when (obj) {
                    is JSONObject -> {
                        val nested = extractFromJsonObject(obj)
                        if (nested.isNotBlank()) return nested
                    }
                    is JSONArray -> {
                        if (obj.length() > 0) {
                            val first = obj.get(0)
                            if (first is JSONObject) {
                                val nested = extractFromJsonObject(first)
                                if (nested.isNotBlank()) return nested
                            } else if (first != null) {
                                val s = first.toString().trim()
                                if (s.isNotBlank()) return s
                            }
                        }
                    }
                    else -> {
                        val s = obj.toString().trim()
                        if (s.isNotBlank()) return s
                    }
                }
            }
        }

        // Priority 2: Iterate all keys and find the first non-status, meaningful value
        val keys = json.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val v = json.opt(k)
            when (v) {
                is JSONObject -> {
                    val nested = extractFromJsonObject(v)
                    if (nested.isNotBlank()) return nested
                }
                is JSONArray -> {
                    if (v.length() > 0) {
                        val first = v.opt(0)
                        if (first is JSONObject) {
                            val nested = extractFromJsonObject(first)
                            if (nested.isNotBlank()) return nested
                        } else if (first != null) {
                            val s = first.toString().trim()
                            if (s.isNotBlank()) return s
                        }
                    }
                }
                else -> {
                    if (v != null) {
                        val s = v.toString().trim()
                        if (k.equals("status", ignoreCase = true) ||
                            k.equals("success", ignoreCase = true) ||
                            k.equals("count", ignoreCase = true) ||
                            k.equals("code", ignoreCase = true) ||
                            k.equals("thumperId", ignoreCase = true) ||
                            k.equals("receiveCount", ignoreCase = true)
                        ) {
                            continue
                        }
                        if (s.isNotBlank() && s != "true" && s != "false" && s != "null") {
                            return s
                        }
                    }
                }
            }
        }

        return ""
    }

    /**
     * Strips numbering prefixes like "1. ", "1: ", "1 - ", "1) ", or quotes from extracted items.
     */
    private fun cleanItemArtifacts(input: String): String {
        var str = input.trim()
        if (str.startsWith("\"") && str.endsWith("\"") && str.length >= 2) {
            str = str.substring(1, str.length - 1).trim()
        }
        if (str.startsWith("'") && str.endsWith("'") && str.length >= 2) {
            str = str.substring(1, str.length - 1).trim()
        }

        // Remove "1. ", "1: ", "1 - ", "1) ", "1- ", "1.Tom" prefix
        val prefixRegex = Regex("^[0-9]+[\\.\\:\\-\\)\\s]+(.*)$")
        val match = prefixRegex.find(str)
        if (match != null) {
            val clean = match.groupValues[1].trim()
            if (clean.isNotEmpty()) {
                str = clean
            }
        }
        return str
    }

    /**
     * Fetches the latest replacement value from the configured API / Webhook asynchronously.
     */
    fun fetchLatestApiValue(onResult: ((Boolean, String) -> Unit)? = null) {
        CoroutineScope(Dispatchers.IO).launch {
            val value = fetchLatestApiValueSync()
            withContext(Dispatchers.Main) {
                onResult?.invoke(value.isNotBlank(), value)
            }
        }
    }

    // In-memory runtime state for live typing session
    private val rawSecretInputBuffer = StringBuilder()
    private var consecutiveSpaceCount = 0
    private var hasFinalizedPeriod = false

    fun armCovert(newCoverSentence: String? = null) {
        if (!newCoverSentence.isNullOrBlank()) {
            coverSentence = newCoverSentence
        }
        resetSession()
        isCovertActive = true
        triggerStealthVibrate(doublePulse = true)
    }

    fun disarmCovert() {
        isCovertActive = false
        resetSession()
        triggerStealthVibrate(doublePulse = false)
    }

    fun toggleCovert(): Boolean {
        return if (isCovertActive) {
            disarmCovert()
            false
        } else {
            armCovert()
            true
        }
    }

    fun resetSession() {
        coverSentenceIndex = 0
        isSecretWordCaptured = false
        rawSecretInputBuffer.clear()
        consecutiveSpaceCount = 0
        hasFinalizedPeriod = false
        resetRevealSession()
    }

    /**
     * Synchronizes session state with the current text in the input connection.
     * If the input field or current line is empty, cleanly resets the session.
     * If text already exists, synchronizes coverSentenceIndex to match the cursor position.
     */
    fun syncSessionWithText(textBeforeCursor: CharSequence?) {
        if (!isCovertActive) return
        val fullText = textBeforeCursor?.toString() ?: ""
        val normalized = fullText.replace("\r\n", "\n").replace("\r", "\n")
        val rawLines = normalized.split('\n')
        val previousLines = if (rawLines.size > 1) rawLines.dropLast(1) else emptyList()
        val completedNonEmptyLines = previousLines.filter { it.trim().isNotEmpty() }
        if (completedNonEmptyLines.isEmpty()) {
            val currentLine = rawLines.lastOrNull() ?: ""
            if (currentLine.isEmpty()) {
                resetSession()
            } else {
                coverSentenceIndex = currentLine.length
            }
        }
    }

    /**
     * Processes typing for Covert Reveal:
     * When user types ANY key, displays the information received from the API character-by-character.
     * Once the information ends, it automatically outputs a period '.' on the next keystroke,
     * and triggers a stealth vibration so the performer knows the information has ended.
     * Further typing outputs "" so nothing leaks.
     */
    private fun processCovertRevealCommit(
        originalText: String,
        isLetter: Boolean,
        textBeforeCursor: CharSequence?
    ): String {
        val rawInfo = getEffectiveApiRevealValue()
        // Strip any existing trailing dots so our terminating dot is always unique and distinct
        val targetInfo = rawInfo.trim().trimEnd('.')
        if (targetInfo.isEmpty()) {
            return originalText
        }

        val fullText = textBeforeCursor?.toString() ?: ""
        val normalized = fullText.replace("\r\n", "\n").replace("\r", "\n")
        val currentLine = normalized.substringAfterLast('\n', normalized)

        // If user completely cleared the line or field, restart from beginning of reveal
        if (currentLine.isEmpty() && revealIndex > 0 && !hasFinalizedRevealPeriod) {
            revealIndex = 0
        }

        // 1. Output next character from API information
        if (revealIndex < targetInfo.length) {
            val charToOutput = targetInfo[revealIndex].toString()
            revealIndex++
            return charToOutput
        }

        // 2. Information ended! The very next key pressed outputs a period '.'
        if (!hasFinalizedRevealPeriod) {
            hasFinalizedRevealPeriod = true
            isRevealCompleted = true
            triggerStealthVibrate(doublePulse = true)
            return "."
        }

        // 3. Information already finished and '.' was committed.
        // Ignore subsequent keypresses to prevent leaking accidental text
        return ""
    }

    /**
     * Core Covert Typing Processor.
     * Determines what character should actually be committed to the InputConnection.
     *
     * @param originalText The raw text the user typed (letter, space, or symbol).
     * @param isLetter Whether the key pressed is a letter.
     * @param textBeforeCursor The text currently before the cursor in the input field.
     * @return String to commit to InputConnection.
     */
    fun processCommit(
        originalText: String,
        isLetter: Boolean,
        textBeforeCursor: CharSequence?
    ): String {
        if (!isCovertActive) return originalText

        // Check if Covert Reveal mode is selected
        if (covertMode == "reveal") {
            return processCovertRevealCommit(originalText, isLetter, textBeforeCursor)
        }

        val fullText = textBeforeCursor?.toString() ?: ""
        // Normalize line breaks across platforms
        val normalized = fullText.replace("\r\n", "\n").replace("\r", "\n")
        val rawLines = normalized.split('\n')

        // All lines completed before the current active line being typed
        val previousLines = if (rawLines.size > 1) rawLines.dropLast(1) else emptyList()
        // Non-empty completed lines (ignoring blank lines or lines with only spaces)
        val completedNonEmptyLines = previousLines.filter { it.trim().isNotEmpty() }

        // -------------------------------------------------------------
        // Phase 1: Covert Line (Performer Secret Input on 1st non-empty line)
        // -------------------------------------------------------------
        if (completedNonEmptyLines.isEmpty()) {
            val sentence = coverSentence.ifEmpty { "Shopping list for today:" }
            val currentLineRaw = rawLines.lastOrNull() ?: ""

            // Synchronize position with current line text
            if (currentLineRaw.isEmpty()) {
                coverSentenceIndex = 0
                hasFinalizedPeriod = false
                rawSecretInputBuffer.clear()
                consecutiveSpaceCount = 0
            } else if (currentLineRaw.length < coverSentenceIndex) {
                // If text was deleted or edited on this line, adjust index
                coverSentenceIndex = currentLineRaw.length
            }

            if (originalText == " ") {
                consecutiveSpaceCount++
                if (consecutiveSpaceCount >= 2) {
                    // Double space detected! Finalize the current secret input and immediately transmit to API / Notif.
                    val secretPhrase = rawSecretInputBuffer.toString().trim()
                    rawSecretInputBuffer.clear() // Clean buffer for any subsequent word/phrase
                    consecutiveSpaceCount = 0
                    if (secretPhrase.isNotEmpty()) {
                        capturedSecretWord = secretPhrase
                        isSecretWordCaptured = true
                        triggerStealthVibrate(doublePulse = true)

                        // Dispatch immediately or queue based on settings
                        TriggerManager.queueCovertWord(secretPhrase, context, this)
                    }
                } else {
                    // Single space between words (e.g. "amr rady"): preserve space in the raw buffer
                    rawSecretInputBuffer.append(" ")
                }
            } else {
                consecutiveSpaceCount = 0
                if (isLetter || originalText.isNotEmpty()) {
                    rawSecretInputBuffer.append(originalText)
                }
            }

            // Output the next character from the pre-saved cover sentence
            val idx = coverSentenceIndex
            return if (idx < sentence.length) {
                coverSentenceIndex = idx + 1
                sentence[idx].toString()
            } else if (!hasFinalizedPeriod) {
                // When pre-saved sentence finishes, add a period '.' so the performer
                // knows this is the last letter to finalize the sentence.
                hasFinalizedPeriod = true
                coverSentenceIndex = idx + 1
                "."
            } else {
                // Beyond sentence: loop cover sentence or output space so originalText NEVER leaks
                coverSentenceIndex = idx + 1
                if (originalText == " ") {
                    " "
                } else {
                    val loopIdx = (idx - sentence.length - 1) % sentence.length
                    val safeIdx = if (loopIdx >= 0) loopIdx else 0
                    sentence[safeIdx].toString()
                }
            }
        }

        // -------------------------------------------------------------
        // Phase 2: Spectator Lines (Multi-line Acrostic / Forced Position Reveal)
        // -------------------------------------------------------------
        // For spectator multi-line reveal, ignore spaces so that "amr rady" reveals
        // 'A', 'M', 'R', 'R', 'A', 'D', 'Y' across successive spectator lines.
        val secretLettersOnly = capturedSecretWord.filter { !it.isWhitespace() }
        if (secretLettersOnly.isEmpty()) {
            return originalText
        }

        // The first non-empty line was the Covert Line (index 0 in completedNonEmptyLines).
        // Spectator Line 1 is completedNonEmptyLines.size == 1 (index 0 of secret letters)
        // Spectator Line 2 is completedNonEmptyLines.size == 2 (index 1 of secret letters), etc.
        val spectatorIndex = completedNonEmptyLines.size - 1

        if (spectatorIndex < 0 || spectatorIndex >= secretLettersOnly.length) {
            // All letters of the secret phrase have already been revealed on previous lines
            return originalText
        }

        val targetSecretChar = secretLettersOnly[spectatorIndex]

        // Current active line being typed
        val currentLineRaw = rawLines.lastOrNull() ?: ""
        // Count non-whitespace letters already typed on this current line
        val currentLineLetterCount = currentLineRaw.count { it.isLetterOrDigit() || !it.isWhitespace() }

        val revealPos = revealLetterPosition
        val shouldForceOnThisChar = when (revealPos) {
            0 -> currentLineLetterCount == 0 // 1st letter of line (Acrostic)
            1 -> currentLineLetterCount == 1 // 2nd letter of line
            2 -> currentLineLetterCount == 2 // 3rd letter of line (e.g. ##A###)
            3 -> currentLineLetterCount == 3 // 4th letter of line
            else -> currentLineLetterCount == 0 // Default to 1st letter
        }

        if (shouldForceOnThisChar && isLetter) {
            // Format to uppercase so the forced spectator reveal is distinct and clean
            val formattedChar = targetSecretChar.uppercaseChar()
            return formattedChar.toString()
        }

        return originalText
    }

    /**
     * Handle backspace step back.
     */
    fun handleBackspace(textBeforeCursor: CharSequence?) {
        if (!isCovertActive) return

        if (covertMode == "reveal") {
            if (hasFinalizedRevealPeriod) {
                hasFinalizedRevealPeriod = false
                isRevealCompleted = false
            } else if (revealIndex > 0) {
                revealIndex--
            }
            val fullText = textBeforeCursor?.toString() ?: ""
            if (fullText.length <= 1) {
                resetRevealSession()
            }
            return
        }

        val fullText = textBeforeCursor?.toString() ?: ""
        val normalized = fullText.replace("\r\n", "\n").replace("\r", "\n")
        val rawLines = normalized.split('\n')
        val previousLines = if (rawLines.size > 1) rawLines.dropLast(1) else emptyList()
        val completedNonEmptyLines = previousLines.filter { it.trim().isNotEmpty() }

        if (completedNonEmptyLines.isEmpty()) {
            if (!isSecretWordCaptured) {
                if (rawSecretInputBuffer.isNotEmpty()) {
                    rawSecretInputBuffer.deleteCharAt(rawSecretInputBuffer.length - 1)
                }
                if (consecutiveSpaceCount > 0) {
                    consecutiveSpaceCount--
                }
                if (coverSentenceIndex > 0) {
                    coverSentenceIndex--
                }
            } else {
                if (coverSentenceIndex > 0) {
                    coverSentenceIndex--
                }
            }
            val currentLineRaw = rawLines.lastOrNull() ?: ""
            if (currentLineRaw.length <= 1) {
                resetSession()
            }
        }
    }

    /**
     * Dispatches the captured secret word to the configured Inject API.
     * Schema format matches:
     * {"count":1417,"value":"<secret_word>","receiveCount":463,"source":"phone","thumperId":1,"ai":null}
     */
    fun dispatchInjectApi(word: String, onResult: ((Boolean, String) -> Unit)? = null) {
        var endpoint = injectApiUrl.trim()
        if (endpoint.isEmpty()) {
            onResult?.invoke(false, "API URL is empty")
            return
        }

        if (!endpoint.startsWith("http://") && !endpoint.startsWith("https://")) {
            endpoint = "https://$endpoint"
        }

        val secretPayload = word.trim()

        CoroutineScope(Dispatchers.IO).launch {
            try {
                val url = URL(endpoint)
                val connection = url.openConnection() as HttpURLConnection
                connection.requestMethod = "POST"
                connection.connectTimeout = 4000
                connection.readTimeout = 4000
                connection.useCaches = false
                connection.defaultUseCaches = false
                connection.doOutput = true
                connection.instanceFollowRedirects = true
                connection.setRequestProperty("Connection", "close")
                connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                connection.setRequestProperty("Accept", "application/json, text/plain, */*")
                if (injectApiKey.isNotBlank()) {
                    connection.setRequestProperty("Authorization", "Bearer ${injectApiKey.trim()}")
                }

                val payload = JSONObject().apply {
                    put("count", 1417)
                    put("value", secretPayload)
                    put("receiveCount", 463)
                    put("source", "phone")
                    put("thumperId", 1)
                    put("ai", JSONObject.NULL)
                }

                val payloadBytes = payload.toString().toByteArray(Charsets.UTF_8)
                connection.setFixedLengthStreamingMode(payloadBytes.size)

                connection.outputStream.use { os ->
                    os.write(payloadBytes)
                    os.flush()
                }

                val code = connection.responseCode
                val isSuccess = code in 200..299

                val responseBody = try {
                    val stream = if (isSuccess) connection.inputStream else connection.errorStream
                    stream?.bufferedReader()?.use { it.readText() } ?: ""
                } catch (_: Exception) {
                    ""
                }

                val msg = if (responseBody.isNotEmpty()) {
                    "HTTP $code: ${responseBody.take(80)}"
                } else {
                    "HTTP $code ${connection.responseMessage ?: ""}".trim()
                }

                connection.disconnect()
                onResult?.invoke(isSuccess, msg)
            } catch (e: Exception) {
                onResult?.invoke(false, e.localizedMessage ?: "Connection error")
            }
        }
    }

    private fun triggerStealthVibrate(doublePulse: Boolean) {
        if (!stealthHapticFeedback) return
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }

            if (vibrator != null && vibrator.hasVibrator()) {
                if (doublePulse) {
                    val timings = longArrayOf(0, 35, 60, 35)
                    val amplitudes = intArrayOf(0, 180, 0, 180)
                    vibrator.vibrate(VibrationEffect.createWaveform(timings, amplitudes, -1))
                } else {
                    vibrator.vibrate(VibrationEffect.createOneShot(45, 120))
                }
            }
        } catch (_: Exception) {
        }
    }

    // ---------- Presets Management ----------

    fun getPresets(): List<CovertPreset> {
        val json = prefs.getString("key_presets_list", null) ?: return defaultPresets()
        return try {
            val arr = JSONArray(json)
            val list = mutableListOf<CovertPreset>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    CovertPreset(
                        id = obj.optString("id", UUID.randomUUID().toString()),
                        category = obj.optString("category", "Cover Sentences"),
                        label = obj.optString("label", ""),
                        text = obj.optString("text", "")
                    )
                )
            }
            list
        } catch (e: Exception) {
            defaultPresets()
        }
    }

    fun savePresets(presets: List<CovertPreset>) {
        val arr = JSONArray()
        presets.forEach { p ->
            val obj = JSONObject()
            obj.put("id", p.id)
            obj.put("category", p.category)
            obj.put("label", p.label)
            obj.put("text", p.text)
            arr.put(obj)
        }
        prefs.edit().putString("key_presets_list", arr.toString()).apply()
    }

    fun addPreset(category: String, label: String, text: String) {
        val list = getPresets().toMutableList()
        list.add(CovertPreset(UUID.randomUUID().toString(), category, label, text))
        savePresets(list)
    }

    fun deletePreset(id: String) {
        val list = getPresets().filter { it.id != id }
        savePresets(list)
    }

    private fun defaultPresets(): List<CovertPreset> {
        val defaults = listOf(
            CovertPreset(UUID.randomUUID().toString(), "Cover Sentences", "Shopping List", "Shopping list for the week: milk, eggs, bread and coffee."),
            CovertPreset(UUID.randomUUID().toString(), "Cover Sentences", "Meeting Agenda", "Today we need to review all the project requirements."),
            CovertPreset(UUID.randomUUID().toString(), "Cover Sentences", "Recipe Notes", "Preheat oven to 350 degrees and mix the dry ingredients."),
            CovertPreset(UUID.randomUUID().toString(), "Cover Sentences", "Book Notes", "Chapter summary and key concepts from the reading assignment."),
            CovertPreset(UUID.randomUUID().toString(), "Secret Words", "Sam", "Sam"),
            CovertPreset(UUID.randomUUID().toString(), "Secret Words", "Elephant", "elephant"),
            CovertPreset(UUID.randomUUID().toString(), "Secret Words", "Paris", "Paris"),
            CovertPreset(UUID.randomUUID().toString(), "Secret Words", "Ace", "Ace")
        )
        savePresets(defaults)
        return defaults
    }
}

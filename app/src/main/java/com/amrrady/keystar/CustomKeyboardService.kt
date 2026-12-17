package com.amrrady.keystar

import android.Manifest
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.database.ContentObserver
import android.net.Uri
import android.provider.MediaStore
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.StateListDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextPaint
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import kotlin.math.abs

class CustomKeyboardService : InputMethodService() {

    private enum class Lang { EN, AR }
    private enum class Mode { LETTERS, NUMBERS, SYMBOLS, EMOJI, CLIPBOARD, QUICK_MENU }

    private var currentLang = Lang.EN
    private var currentMode = Mode.LETTERS
    private var lastAltMode = Mode.SYMBOLS
    private var shiftOn = false
    private var capsLock = false
    private var lastShiftTapTime = 0L
    private var symbolsPage = 1
    private val wordBuffer = StringBuilder()
    private val touchPointBuffer = mutableListOf<SpatialDecoder.TouchPoint>()
    private var lastCommittedWord = ""
    private var selectedClipboardEffectTab = "covert"

    private fun clearWordBuffers() {
        wordBuffer.clear()
        touchPointBuffer.clear()
    }

    // In-bar voice typing state
    private var isVoiceListening = false
    private var voiceDisplayText = ""
    private var voiceIsStatusPrompt = true
    private var uncommittedVoiceText = ""
    private var speechRecognizer: SpeechRecognizer? = null
    private val voiceHandler = Handler(Looper.getMainLooper())
    private var voiceTimeoutRunnable: Runnable? = null

    private lateinit var rootOverlayContainer: FrameLayout
    private lateinit var rootContainer: LinearLayout
    private lateinit var topBarContainer: ViewGroup
    private var keyPopupManager: KeyPopupPreviewManager? = null
    private lateinit var prefs: SharedPreferences
    private lateinit var clipboardManager: ClipboardManager
    private lateinit var clipHistory: ClipboardHistory
    private lateinit var covertManager: CovertManager

    // Clipboard & Screenshot suggestion state
    /** One-shot lifetime of the copied-text chip: armed by a copy, spent by one showing. */
    private val clipSuggestion = ClipboardSuggestionLifetime()
    private var pendingClipTime: Long = 0L
    private var pendingScreenshotUri: Uri? = null
    private var pendingScreenshotTime: Long = 0L
    private var lastSeenScreenshotUri: Uri? = null
    private var userStartedTyping: Boolean = false
    private var screenshotObserver: ContentObserver? = null

    // Track active selection bounds
    private var currentSelStart = 0
    private var currentSelEnd = 0

    // The InputConnection goes null once the IME window is dismissed or the service is torn
    // down, even while the field still holds focus. Remember the last live one so a trigger
    // fired with the keyboard hidden can still type into the field.
    private var retainedInputConnection: InputConnection? = null

    private fun triggerInputConnection(): InputConnection? {
        val live = currentInputConnection
        if (live != null) {
            retainedInputConnection = live
            return live
        }
        return retainedInputConnection
    }

    /**
     * True while the focused field belongs to Keystar's own UI (cover sentence, API url/key,
     * delay value, math sandbox). Covert typing and covert triggers stay out of our own
     * settings so those fields can be filled in with this keyboard.
     */
    private fun isTypingInOwnApp(): Boolean {
        return currentInputEditorInfo?.packageName == packageName
    }

    // ---------- sizing & layout style helpers (customizable via Settings preferences) ----------
    private fun getKeyShape(): String {
        return prefs.getString("key_shape", KeyboardThemeManager.SHAPE_ROUNDED)
            ?: KeyboardThemeManager.SHAPE_ROUNDED
    }

    private fun getLayoutStyle(): String {
        return prefs.getString("keyboard_layout_style", KeyboardThemeManager.LAYOUT_CLASSIC)
            ?: KeyboardThemeManager.LAYOUT_CLASSIC
    }

    private fun isPixelExpressiveLayout(): Boolean {
        return getLayoutStyle() == KeyboardThemeManager.LAYOUT_PIXEL_EXPRESSIVE
    }

    private fun showNumberRow(): Boolean {
        return prefs.getBoolean("show_number_row", true)
    }

    private fun showKeyBorders(): Boolean {
        return prefs.getBoolean("show_key_borders", true)
    }

    private fun showKeyHints(): Boolean {
        return prefs.getBoolean("show_key_hints", true)
    }

    private fun getKeyRadiusDp(): Int {
        return KeyboardThemeManager.getKeyRadiusDp(getThemeMode(), getKeyShape())
    }

    private val KEY_RADIUS_DP: Int
        get() = getKeyRadiusDp()

    private val SPECIAL_RADIUS_DP: Int
        get() = KeyboardThemeManager.getSpecialKeyRadiusDp(getThemeMode(), getKeyShape())

    private val PILL_RADIUS_DP = 24
    private val ICON_GLYPH_DP = 30
    private val KEY_INSET_V_DP = 4
    private val baselineArabicLetters = setOf("\u0637", "\u0643", "\u0641", "\u062b", "\u0627", "\u0629", "\u0638", "\u062f", "\u0628", "\u062a", "\u0630", "\u0647", "\u0621")
    // Wide/descender Arabic letters whose sweeping tails, deep bowls, or bottom dots require optical proportional sizing
    private val wideArabicLetters = setOf("\u0635", "\u0636", "\u0633", "\u0634", "\u064a", "\u0649", "\u0626")

    private fun getKeyInsetHDp(): Int {
        return when (prefs.getString("button_width", "wide")) {
            "standard" -> 2
            else -> if (isPixelExpressiveLayout()) 2 else 1 // "wide" default: wider buttons; Pixel Expressive adds airy breathing room
        }
    }

    private fun getRowHeightDp(): Int {
        return when (prefs.getString("keyboard_height", "normal")) {
            "compact" -> 44
            "tall" -> 54
            "extra_tall" -> 60
            else -> 48
        }
    }

    private fun getTopBarHeightDp(): Int {
        return when (prefs.getString("keyboard_height", "normal")) {
            "compact" -> 42
            "tall" -> 50
            "extra_tall" -> 54
            else -> 46
        }
    }

    private fun getLetterFontSize(label: String? = null, isArabic: Boolean = (currentLang == Lang.AR)): Float {
        val isSystemFont = prefs.getString("font_style", "bold") == "system"
        val isWide = isArabic && label != null && label in wideArabicLetters
        val baseSize = when (prefs.getString("key_font_size", "normal")) {
            "small" -> if (isWide) 18.5f else 19f
            "large" -> if (isWide) 24.5f else 26.5f
            "extra_large" -> if (isWide) 25.5f else 30.5f
            else -> if (isWide) 22f else 23f
        }
        return if (isSystemFont) baseSize + (if (isWide) 0.5f else 1f) else baseSize
    }

    /**
     * Dynamically verifies that a key's letter fits completely inside the key's printable area
     * across any screen width, font scale, or key-inset setting without clipping any glyph strokes.
     */
    private fun computeEffectiveKeyFontSize(
        label: String,
        baseFontSize: Float,
        isArabic: Boolean,
        weight: Float
    ): Float {
        if (!isArabic || label.isEmpty()) return baseFontSize
        return try {
            val testPaint = TextPaint().apply {
                typeface = getKeyTypeface()
                textSize = TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP,
                    baseFontSize,
                    resources.displayMetrics
                )
            }
            val textWidth = testPaint.measureText(label)
            val metrics = testPaint.fontMetrics
            val textHeight = metrics.descent - metrics.ascent

            val screenWidthPx = resources.displayMetrics.widthPixels
            // In standard Arabic phone layouts, letter rows contain 11 keys across
            val estKeyWidthPx = (screenWidthPx / 11f) * weight
            // Keys no longer apply internal view padding; allow full cell width/height minus a slim margin
            val safeWidthPx = estKeyWidthPx - dpF(2f)
            val safeHeightPx = (dp(getRowHeightDp()) - dp(2)).toFloat()

            var scale = 1f
            if (textWidth > 0f && textWidth > safeWidthPx) {
                scale = minOf(scale, safeWidthPx / textWidth)
            }
            if (textHeight > 0f && textHeight > safeHeightPx) {
                scale = minOf(scale, safeHeightPx / textHeight)
            }
            baseFontSize * scale
        } catch (e: Exception) {
            baseFontSize
        }
    }

    private fun getSuggestionFontSize(): Float {
        val isSystemFont = prefs.getString("font_style", "bold") == "system"
        val baseSize = when (prefs.getString("key_font_size", "normal")) {
            "small" -> 15f
            "large" -> 19.5f
            "extra_large" -> 22f
            else -> 17f
        }
        return if (isSystemFont) baseSize + 1f else baseSize
    }

    private fun getSymbolFontSize(): Float {
        val isSystemFont = prefs.getString("font_style", "bold") == "system"
        val baseSize = when (prefs.getString("key_font_size", "normal")) {
            "small" -> 18f
            "large" -> 26f
            "extra_large" -> 30f
            else -> 22.5f
        }
        return if (isSystemFont) baseSize + 1.5f else baseSize
    }

    private fun getSpecialKeyFontSize(): Float {
        val isSystemFont = prefs.getString("font_style", "bold") == "system"
        val baseSize = when (prefs.getString("key_font_size", "normal")) {
            "small" -> 13.5f
            "large" -> 17.5f
            "extra_large" -> 20f
            else -> 15f
        }
        return if (isSystemFont) baseSize + 1f else baseSize
    }

    private fun getHintFontSize(isArabic: Boolean = (currentLang == Lang.AR)): Float {
        return when (prefs.getString("key_font_size", "normal")) {
            "small" -> if (isArabic) 6.5f else 7.0f
            "large" -> if (isArabic) 8.0f else 8.5f
            "extra_large" -> if (isArabic) 8.5f else 9.5f
            else -> if (isArabic) 7.5f else 8.0f
        }
    }

    private fun getEmojiFontSize(): Float {
        return when (prefs.getString("key_font_size", "normal")) {
            "small" -> 20f
            "large" -> 24f
            "extra_large" -> 27f
            else -> 22f
        }
    }

    private val commonEmojis = listOf("\uD83D\uDE00", "\uD83D\uDE02", "\u2764\ufe0f", "\uD83D\uDC4D", "\uD83D\uDE4F", "\uD83D\uDD25", "\uD83D\uDE0A", "\uD83C\uDF89", "\uD83D\uDC40", "\u2705", "\uD83D\uDE09", "\uD83D\uDCAF")
    private var currentEmojiCategory: String = "Smileys"

    private val systemClipListener = ClipboardManager.OnPrimaryClipChangedListener {
        val clip = clipboardManager.primaryClip
        if (clip != null && clip.itemCount > 0) {
            val item = clip.getItemAt(0)
            val uri = item.uri
            if (uri != null && (clip.description?.hasMimeType("image/*") == true || uri.toString().contains("image", ignoreCase = true))) {
                pendingScreenshotUri = uri
                pendingScreenshotTime = System.currentTimeMillis()
                lastSeenScreenshotUri = null
                if (!userStartedTyping) {
                    refreshTopBar()
                }
            } else {
                val text = item.coerceToText(this).toString()
                if (text.isNotBlank()) {
                    clipHistory.add(text)
                    // A fresh copy always re-arms the chip, even in the middle of a session.
                    clipSuggestion.onCopied(text)
                    pendingClipTime = System.currentTimeMillis()
                    if (!userStartedTyping) {
                        refreshTopBar()
                    }
                }
            }
        }
    }

    private fun registerScreenshotObserver() {
        try {
            screenshotObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean, uri: Uri?) {
                    super.onChange(selfChange, uri)
                    checkRecentScreenshot()
                }
            }
            contentResolver.registerContentObserver(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                true,
                screenshotObserver!!
            )
        } catch (e: Exception) {
            // Ignore observer failure
        }
    }

    private fun checkRecentScreenshot() {
        try {
            val projection = arrayOf(
                MediaStore.Images.Media._ID,
                MediaStore.Images.Media.DATE_ADDED,
                MediaStore.Images.Media.DISPLAY_NAME
            )
            val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"
            val cursor = contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                sortOrder
            )
            cursor?.use {
                if (it.moveToFirst()) {
                    val idCol = it.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                    val dateCol = it.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
                    val nameCol = it.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)

                    val id = it.getLong(idCol)
                    val dateAddedSec = it.getLong(dateCol)
                    val name = it.getString(nameCol) ?: ""
                    val nowSec = System.currentTimeMillis() / 1000

                    if ((nowSec - dateAddedSec) in 0..300) {
                        val isScreenshot = name.contains("screenshot", ignoreCase = true) ||
                                           name.contains("capture", ignoreCase = true) ||
                                           name.startsWith("Screenshot", ignoreCase = true)
                        if (isScreenshot) {
                            val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)
                            if (uri != pendingScreenshotUri && uri != lastSeenScreenshotUri) {
                                pendingScreenshotUri = uri
                                pendingScreenshotTime = dateAddedSec * 1000
                                if (!userStartedTyping) {
                                    refreshTopBar()
                                }
                            }
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            // Permission not granted or query error
        }
    }

    private fun checkPrimaryClipOnInputStart() {
        try {
            val clip = clipboardManager.primaryClip
            if (clip != null && clip.itemCount > 0) {
                val item = clip.getItemAt(0)
                val uri = item.uri
                if (uri != null && (clip.description?.hasMimeType("image/*") == true || uri.toString().contains("image", ignoreCase = true))) {
                    if (uri != lastSeenScreenshotUri) {
                        pendingScreenshotUri = uri
                        pendingScreenshotTime = System.currentTimeMillis()
                    }
                }
                // Copied text is deliberately NOT re-read into the chip here. Re-arming from
                // the system clipboard on every keyboard show is what made the chip come back
                // forever; its lifetime now lives in ClipboardSuggestionLifetime.
            }
        } catch (e: Exception) {
            // ignore
        }
    }

    private fun notifyUserTypingAction() {
        if (!userStartedTyping) {
            userStartedTyping = true
            val hadPending = clipSuggestion.isOfferable || pendingScreenshotUri != null
            clipSuggestion.onTypedKey()
            pendingScreenshotUri?.let { lastSeenScreenshotUri = it }
            pendingScreenshotUri = null
            if (hadPending) {
                scheduleTopBarRefresh()
            }
        }
    }

    private var lastReplacedValue: String = ""
    private var activeEnterKeyIcon: GlyphIconView? = null
    /** What the enter key decided for the last field, and the rule that decided it. */
    private var lastEnterKeyDiagnostic: String = ""
    private var lastLoggedEnterKeyDiagnostic: String = ""
    private var currentActiveEditorInfo: EditorInfo? = null

    companion object {
        var activeInstance: CustomKeyboardService? = null

        /** How many characters of a copied snippet the clipboard suggestion shows. */
        const val CLIPBOARD_PREVIEW_CHARS = 18

        /**
         * How far the Typo effect may rotate a touch's drift direction, in radians (+/- half of
         * this). Without it the same tap on the same key would print the same neighbour every
         * time, which a spectator repeating a letter would spot.
         */
        const val TYPO_ANGLE_JITTER = 0.5f

        // Numbers page proportions, measured off the reference pad Amr sent (rail width = 1.0):
        // a narrow operator rail, three equal digit columns, a narrower action column, and the
        // bottom row's seven slots.
        private const val NUM_RAIL_WEIGHT = 1.0f
        private const val NUM_DIGIT_WEIGHT = 1.57f
        private const val NUM_ACTION_WEIGHT = 1.06f
        private const val NUM_BOTTOM_ABC_WEIGHT = 1.49f
        private const val NUM_BOTTOM_COMMA_WEIGHT = 0.81f
        private const val NUM_BOTTOM_SYMBOLS_WEIGHT = 1.08f
        private const val NUM_BOTTOM_EQUALS_WEIGHT = 1.13f
        private const val NUM_BOTTOM_DOT_WEIGHT = 0.67f

        fun formatCopiedTextPreview(text: String): String {
            val clean = text.replace(Regex("\\s+"), " ").trim()
            return if (clean.length <= CLIPBOARD_PREVIEW_CHARS) {
                clean
            } else {
                clean.take(CLIPBOARD_PREVIEW_CHARS) + "..."
            }
        }
    }

    fun refreshKeyboardSettings() {
        if (::rootContainer.isInitialized) {
            render()
        }
    }

    private val prefChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            "key_font_size", "font_style", "keyboard_height", "theme_override", "button_width", "key_popup_preview" -> {
                if (::rootContainer.isInitialized) {
                    render()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        prefs = getSharedPreferences("keyboard_prefs", Context.MODE_PRIVATE)
        prefs.registerOnSharedPreferenceChangeListener(prefChangeListener)
        val savedAltMode = prefs.getString("last_alt_mode", Mode.SYMBOLS.name)
        lastAltMode = try {
            val m = Mode.valueOf(savedAltMode ?: Mode.SYMBOLS.name)
            if (m == Mode.NUMBERS || m == Mode.SYMBOLS) m else Mode.SYMBOLS
        } catch (e: Exception) {
            Mode.SYMBOLS
        }
        clipboardManager = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipHistory = ClipboardHistory(this)
        clipboardManager.addPrimaryClipChangedListener(systemClipListener)
        covertManager = CovertManager.getInstance(this)
        TriggerManager.init(this, covertManager)
        TriggerManager.onCaptureLiveCursorContext = {
            val ic = triggerInputConnection()
            if (ic != null) {
                val before = ic.getTextBeforeCursor(4000, 0)?.toString() ?: ""
                val after = ic.getTextAfterCursor(1000, 0)?.toString() ?: ""
                Pair(before, after)
            } else {
                // IME session already torn down: read the focused field through accessibility.
                Pair(CovertAccessibilityService.getActiveInputText() ?: "", "")
            }
        }
        TriggerManager.onCaptureLiveText = {
            triggerInputConnection()?.getTextBeforeCursor(4000, 0)?.toString()
                ?: CovertAccessibilityService.getActiveInputText()
                ?: ""
        }
        TriggerManager.onExecuteTextReplacement = { _, cm ->
            val success = executeRemoteTextReplacement(cm)
            if (success) {
                // If enter behavior is set to auto_effect or search_only, automatically click search / confirm
                if (cm.enterKeyBehavior == "auto_effect" || cm.enterKeyBehavior == "search_only") {
                    val editorInfo = currentInputEditorInfo
                    val pkg = editorInfo?.packageName ?: ""
                    val isCalc = isCalculatorPackage(pkg)
                    if (!isCalc) {
                        // The accessibility clicker only acts in allowlisted messengers; anywhere
                        // else fall through to the in-app search/confirm path as before.
                        val canUseAccessibilityClicker =
                            CovertAccessibilityService.isAllowedPackage(pkg) &&
                                CovertAccessibilityService.isAccessibilityServiceEnabled(this)
                        if (canUseAccessibilityClicker) {
                            CovertAccessibilityService.scheduleConfirmationClicks()
                        } else {
                            Handler(Looper.getMainLooper()).postDelayed({
                                triggerSearchAfterReplacement()
                            }, 120L)
                        }
                    }
                }
            }
            success
        }
        Dictionary.init(this)
        registerScreenshotObserver()
        checkRecentScreenshot()
    }

    override fun onDestroy() {
        stopVoiceTyping(cancel = true)
        if (activeInstance == this) activeInstance = null
        if (::prefs.isInitialized) {
            prefs.unregisterOnSharedPreferenceChangeListener(prefChangeListener)
        }
        clipboardManager.removePrimaryClipChangedListener(systemClipListener)
        screenshotObserver?.let {
            try {
                contentResolver.unregisterContentObserver(it)
            } catch (e: Exception) {}
        }
        TriggerManager.setInputFieldFocused(this, false)
        TriggerManager.setImeWindowVisible(this, false)
        retainedInputConnection = null
        TriggerManager.stopActiveSession(this)
        TriggerManager.onCaptureLiveCursorContext = null
        TriggerManager.onCaptureLiveText = null
        TriggerManager.onExecuteTextReplacement = null
        super.onDestroy()
    }

    override fun onEvaluateFullscreenMode(): Boolean {
        // Disallow extracted fullscreen mode to ensure smooth insets animations and prevent CUJ timeouts
        return false
    }

    override fun onComputeInsets(outInsets: Insets) {
        super.onComputeInsets(outInsets)
        if (!isFullscreenMode) {
            outInsets.contentTopInsets = outInsets.visibleTopInsets
        }
    }

    override fun onWindowShown() {
        super.onWindowShown()
        TriggerManager.startActiveSession(this)
        TriggerManager.setImeWindowVisible(this, true)
        if (covertManager.isTextReplaceEnabled || (covertManager.isCovertActive && covertManager.covertMode == "reveal")) {
            covertManager.fetchLatestApiValue()
        }
        // Avoid calling render() here; view hierarchy is already ready and rebuilding here drops animation frames
    }

    override fun onWindowHidden() {
        super.onWindowHidden()
        stopVoiceTyping(cancel = false)
        keyPopupManager?.hidePopup(immediate = true)
        // If the copied-text chip already had its showing, that showing is spent: it must not
        // come back the next time the keyboard is brought up. A fresh copy re-arms it.
        clipSuggestion.onKeyboardHidden()
        // The window is gone but the field may still hold focus. Re-evaluate instead of
        // tearing anything down: the volume observer and proximity sensor stay registered
        // so triggers keep firing after a spectator swipes the keyboard away.
        TriggerManager.setImeWindowVisible(this, false)
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        stopVoiceTyping(cancel = false)
        keyPopupManager?.hidePopup(immediate = true)
        clearWordBuffers()
        // The field keeps focus here, so the trigger listeners stay registered.
    }

    override fun onFinishInput() {
        super.onFinishInput()
        // The editor released the input session, so there is no field left to type into.
        // The trigger gate still keeps listeners up while an effect is armed.
        TriggerManager.setInputFieldFocused(this, false)
        retainedInputConnection = null
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        currentActiveEditorInfo = attribute
        TriggerManager.setInputFieldFocused(this, true)
        if (isInputViewShown) {
            refreshEnterKey(attribute)
        }
        // Avoid redundant render() during input initialization
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        currentActiveEditorInfo = info
        TriggerManager.setInputFieldFocused(this, true)
        if (!restarting) {
            userStartedTyping = false
            checkPrimaryClipOnInputStart()
            checkRecentScreenshot()
        }
        lastReplacedValue = ""
        TriggerManager.startActiveSession(this)
        if (covertManager.isTextReplaceEnabled || (covertManager.isCovertActive && covertManager.covertMode == "reveal")) {
            covertManager.fetchLatestApiValue()
        }
        if (TriggerManager.isDelayTriggerEnabled(this) && (TriggerManager.hasPendingPayload() || covertManager.isTextReplaceEnabled)) {
            TriggerManager.scheduleDelayTrigger(this, "Input View Started")
        }
        // Automatically open the keyboard to the numbers page when the field only accepts numbers
        val inputType = info?.inputType ?: 0
        val inputClass = inputType and InputType.TYPE_MASK_CLASS
        val isNumericField = inputClass == InputType.TYPE_CLASS_NUMBER ||
                inputClass == InputType.TYPE_CLASS_PHONE ||
                inputClass == InputType.TYPE_CLASS_DATETIME

        val targetMode = if (isNumericField) Mode.NUMBERS else Mode.LETTERS
        val modeChanged = currentMode != targetMode
        currentMode = targetMode
        shiftOn = false
        capsLock = false
        symbolsPage = 1
        clearWordBuffers()
        val textBeforeRaw = currentInputConnection?.getTextBeforeCursor(200, 0)?.toString() ?: ""
        if (textBeforeRaw.isEmpty()) {
            covertManager.resetSession()
        } else if (covertManager.isCovertActive) {
            covertManager.syncSessionWithText(textBeforeRaw)
        }
        val textBefore = textBeforeRaw.trim()
        lastCommittedWord = textBefore.split(Regex("\\s+")).lastOrNull { it.isNotEmpty() } ?: ""

        if (!::rootContainer.isInitialized || rootContainer.childCount == 0 || modeChanged) {
            render()
        } else {
            refreshTopBar()
            refreshEnterKey(info)
        }
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        currentSelStart = newSelStart
        currentSelEnd = newSelEnd
        if (oldSelStart != newSelStart || oldSelEnd != newSelEnd) {
            val (currentWord, prevWord) = getActiveTypingContext()
            val prevBuffered = wordBuffer.toString()
            wordBuffer.clear()
            if (currentWord.isNotEmpty()) {
                wordBuffer.append(currentWord)
                if (!currentWord.equals(prevBuffered, ignoreCase = true) || touchPointBuffer.size != currentWord.length) {
                    touchPointBuffer.clear()
                }
            } else {
                touchPointBuffer.clear()
            }
            if (prevWord.isNotEmpty()) {
                lastCommittedWord = prevWord
            }
            scheduleTopBarRefresh()
        }
    }

    // ---------- theming ----------

    private var activePalette: KeyboardThemeManager.ThemePalette? = null
    private var pixelSansTypeface: Typeface? = null

    private fun getThemeMode(): String {
        return prefs.getString("theme_override", "dark") ?: "dark"
    }

    private fun refreshActivePalette(): KeyboardThemeManager.ThemePalette {
        return KeyboardThemeManager.resolvePalette(this, getThemeMode()).also {
            activePalette = it
        }
    }

    private fun currentPalette(): KeyboardThemeManager.ThemePalette {
        return activePalette ?: refreshActivePalette()
    }

    private fun isDarkMode(): Boolean = currentPalette().isDark

    private fun bgColor(): Int = currentPalette().keyboardBg

    private fun textColor(): Int = currentPalette().textPrimary

    private fun textSecondaryColor(): Int = currentPalette().textSecondary

    // Individual key "box" colors - distinct from the keyboard background when key borders are enabled,
    // or transparent when borderless minimal mode is selected.
    private fun keyColor(): Int {
        return if (showKeyBorders()) currentPalette().keyBg else Color.TRANSPARENT
    }

    private fun specialKeyColor(): Int = currentPalette().specialKeyBg

    private fun spacebarColor(): Int = currentPalette().spacebarBg

    private fun pressHighlightColor(): Int = currentPalette().pressBg

    private fun accentColor(): Int = currentPalette().accentBg

    private fun enterIconColor(): Int = currentPalette().accentText

    /** A translucent or tonal wash of the accent color, used as the shift key's background while active. */
    private fun accentTintColor(): Int = currentPalette().shiftActiveBg

    private fun shiftActiveIconColor(): Int = currentPalette().shiftActiveIcon

    private fun getOrLoadPixelSansTypeface(): Typeface {
        pixelSansTypeface?.let { return it }
        val loaded = try {
            ResourcesCompat.getFont(this, R.font.plus_jakarta_sans)
        } catch (_: Exception) {
            null
        } ?: Typeface.SANS_SERIF
        pixelSansTypeface = loaded
        return loaded
    }

    private fun getKeyTypeface(): Typeface {
        return when (prefs.getString("font_style", "bold")) {
            "system" -> Typeface.DEFAULT
            "pixel_sans" -> getOrLoadPixelSansTypeface()
            else -> Typeface.DEFAULT_BOLD
        }
    }

    private fun toggleFontStyle() {
        val current = prefs.getString("font_style", "bold") ?: "bold"
        val newStyle = when (current) {
            "bold" -> "pixel_sans"
            "pixel_sans" -> "system"
            else -> "bold"
        }
        prefs.edit().putString("font_style", newStyle).apply()
        val label = when (newStyle) {
            "pixel_sans" -> getString(R.string.font_switched_pixel_sans)
            "system" -> getString(R.string.font_switched_system)
            else -> getString(R.string.font_switched_bold)
        }
        Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
        render()
    }

    private fun toggleKeyHints() {
        val newVal = !showKeyHints()
        prefs.edit().putBoolean("show_key_hints", newVal).apply()
        val msg = if (newVal) getString(R.string.key_hints_shown) else getString(R.string.key_hints_hidden)
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        render()
    }

    private fun applyWindowChrome() {
        val win = window?.window
        win?.navigationBarColor = bgColor()
        win?.decorView?.setBackgroundColor(bgColor())
    }

    // ---------- view construction ----------

    override fun onCreateInputView(): View {
        rootOverlayContainer = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            clipChildren = false
            clipToPadding = false
        }
        rootContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            clipChildren = false
            clipToPadding = false
        }
        rootOverlayContainer.addView(rootContainer)

        keyPopupManager = KeyPopupPreviewManager(
            this,
            rootOverlayContainer,
            { getThemeMode() },
            { getKeyTypeface() }
        ).apply {
            isEnabled = prefs.getBoolean("key_popup_preview", true)
        }

        render()
        return rootOverlayContainer
    }

    private fun render() {
        // The whole keyboard is rebuilt here, so a queued partial refresh is redundant.
        topBarRefreshHandler.removeCallbacks(topBarRefreshRunnable)
        topBarRefreshPending = false
        refreshActivePalette()
        applyWindowChrome()
        keyPopupManager?.applyTheme()
        keyPopupManager?.isEnabled = prefs.getBoolean("key_popup_preview", true)
        rootContainer.removeAllViews()
        rootContainer.setBackgroundColor(bgColor())
        val sidePadDp = if (isPixelExpressiveLayout()) 3 else 1
        rootContainer.setPadding(dp(sidePadDp), dp(3), dp(sidePadDp), dp(4))

        topBarContainer = buildTopBar()
        rootContainer.addView(topBarContainer)

        when (currentMode) {
            Mode.CLIPBOARD -> rootContainer.addView(buildClipboardPanel())
            Mode.QUICK_MENU -> rootContainer.addView(buildQuickMenuPanel())
            Mode.EMOJI -> {
                rootContainer.addView(buildEmojiPanel())
            }
            Mode.NUMBERS -> {
                rootContainer.addView(buildNumbersView())
            }
            Mode.SYMBOLS -> {
                rootContainer.addView(buildSymbolsRow0())
                rootContainer.addView(buildSymbolsRow1())
                rootContainer.addView(buildSymbolsRow2())
                rootContainer.addView(buildSymbolsBottomRow())
            }
            Mode.LETTERS -> {
                if (currentLang == Lang.AR) {
                    if (showNumberRow()) {
                        rootContainer.addView(buildArabicNumberRow())
                    }
                    rootContainer.addView(buildArabicLetterRow(0))
                    rootContainer.addView(buildArabicLetterRow(1))
                    rootContainer.addView(buildArabicLetterRow2WithBackspace())
                } else {
                    if (showNumberRow()) {
                        rootContainer.addView(buildRow(KeyboardLayoutData.numberRow, isLetterRow = true))
                    }
                    rootContainer.addView(buildEnglishLetterRow0())
                    rootContainer.addView(buildEnglishLetterRow1())
                    rootContainer.addView(buildEnglishLetterRow2WithShiftAndBackspace())
                }
            }
        }

        if (currentMode != Mode.CLIPBOARD && currentMode != Mode.QUICK_MENU && currentMode != Mode.NUMBERS && currentMode != Mode.SYMBOLS) {
            rootContainer.addView(buildBottomRow())
        }
    }

    private val topBarRefreshHandler = Handler(Looper.getMainLooper())
    private var topBarRefreshPending = false
    private val topBarRefreshRunnable = Runnable {
        topBarRefreshPending = false
        refreshTopBar()
    }

    /**
     * Rebuilds the top bar at most once per frame, off the touch and commit path.
     *
     * Every key press used to rebuild it twice: once from handleKeyCommit, and again from
     * onUpdateSelection, which the target app fires as soon as the committed text moves the
     * cursor. Each rebuild is an InputConnection round trip, a full suggestion pass and a
     * fresh view hierarchy, all on the main thread while the next touch event waits.
     * Coalescing them halves that work and lets the touch stream finish first.
     */
    private fun scheduleTopBarRefresh() {
        if (topBarRefreshPending) return
        topBarRefreshPending = true
        topBarRefreshHandler.post(topBarRefreshRunnable)
    }

    private fun refreshTopBar() {
        if (!::topBarContainer.isInitialized || !::rootContainer.isInitialized) return
        val index = rootContainer.indexOfChild(topBarContainer)
        if (index < 0) return
        val newBar = buildTopBar()
        rootContainer.removeViewAt(index)
        rootContainer.addView(newBar, index)
        topBarContainer = newBar
    }

    // Rebuilds only the suggestion bar and the letter/number rows (for shift-state
    // re-casing), leaving the bottom row, window chrome, and popup theme untouched.
    // A full render() tears down and reinflates the *entire* keyboard \u2014 every key,
    // every listener, every background \u2014 which was firing on every single letter
    // typed right after auto-capitalization (i.e. the start of nearly every
    // sentence). That was a major source of visible lag, and the resulting dropped
    // frames were also why key-preview popups sometimes read a not-yet-laid-out
    // key position and rendered bunched up at the top instead of above the key.
    private fun refreshAfterShiftAutoOff() {
        refreshTopBar()
        if (currentMode != Mode.LETTERS) return
        if (!::topBarContainer.isInitialized || !::rootContainer.isInitialized) return
        val topBarIndex = rootContainer.indexOfChild(topBarContainer)
        if (topBarIndex < 0) return
        val bottomRowIndex = rootContainer.childCount - 1
        if (bottomRowIndex <= topBarIndex) return
        for (i in bottomRowIndex - 1 downTo topBarIndex + 1) {
            rootContainer.removeViewAt(i)
        }
        var insertAt = topBarIndex + 1
        if (currentLang == Lang.AR) {
            if (showNumberRow()) {
                rootContainer.addView(buildArabicNumberRow(), insertAt++)
            }
            rootContainer.addView(buildArabicLetterRow(0), insertAt++)
            rootContainer.addView(buildArabicLetterRow(1), insertAt++)
            rootContainer.addView(buildArabicLetterRow2WithBackspace(), insertAt++)
        } else {
            if (showNumberRow()) {
                rootContainer.addView(buildRow(KeyboardLayoutData.numberRow, isLetterRow = true), insertAt++)
            }
            rootContainer.addView(buildEnglishLetterRow0(), insertAt++)
            rootContainer.addView(buildEnglishLetterRow1(), insertAt++)
            rootContainer.addView(buildEnglishLetterRow2WithShiftAndBackspace(), insertAt++)
        }
    }

    private fun switchMode(mode: Mode) {
        if (mode == Mode.NUMBERS || mode == Mode.SYMBOLS) {
            lastAltMode = mode
            try {
                prefs.edit().putString("last_alt_mode", mode.name).apply()
            } catch (e: Exception) {
                // Ignore
            }
        }
        currentMode = mode
        if (mode != Mode.LETTERS) clearWordBuffers()
        if (mode == Mode.SYMBOLS) symbolsPage = 1
        render()
    }

    private fun toggleSymbolsPage() {
        symbolsPage = if (symbolsPage == 1) 2 else 1
        render()
    }

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
    private fun dpF(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    private fun isWordCharacter(c: Char): Boolean {
        if (c == '\u061f' || c == '\u060c' || c == '\u061b') return false
        return c.isLetterOrDigit() || c == '\'' || c == '\u2019' || c == '-' || (c in '\u0600'..'\u06FF' && Character.isLetter(c))
    }

    class TypingContext(
        val currentWord: String,
        val previousWords: List<String>
    ) {
        operator fun component1(): String = currentWord
        operator fun component2(): String = previousWords.firstOrNull() ?: ""
        val prev1: String get() = previousWords.getOrNull(0) ?: ""
        val prev2: String get() = previousWords.getOrNull(1) ?: ""
        val prev3: String get() = previousWords.getOrNull(2) ?: ""
    }

    private fun extractWordsForContext(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        return text.trim()
            .split(Regex("[\\s!\"#\$%&()*+,\\-./:;<=>?@\\[\\\\\\]^_`{|}~\\u061f\\u060c\\u061b]+"))
            .map { it.trim('\'', '\u2019') }
            .filter { it.isNotEmpty() }
    }

    private fun getActiveTypingContext(): TypingContext {
        val textBefore = currentInputConnection?.getTextBeforeCursor(120, 0)?.toString() ?: ""
        if (textBefore.isEmpty()) {
            val prevs = if (lastCommittedWord.isNotEmpty()) listOf(lastCommittedWord) else emptyList()
            return TypingContext(wordBuffer.toString(), prevs)
        }
        val lastChar = textBefore.last()
        if (lastChar.isWhitespace() || !isWordCharacter(lastChar)) {
            // Space or punctuation -> current word is empty, extract previous 2-3 words
            val words = extractWordsForContext(textBefore)
            val prevs = words.takeLast(3).reversed().toMutableList()
            if (prevs.isEmpty() && lastCommittedWord.isNotEmpty()) {
                prevs.add(lastCommittedWord)
            }
            return TypingContext("", prevs)
        } else {
            // Typing in-progress word -> extract active word prefix and preceding 2-3 words
            var i = textBefore.length - 1
            while (i >= 0 && isWordCharacter(textBefore[i])) {
                i--
            }
            val activeWord = textBefore.substring(i + 1)
            val beforeActive = textBefore.substring(0, i + 1).trim()
            val words = extractWordsForContext(beforeActive)
            val prevs = words.takeLast(3).reversed().toMutableList()
            if (prevs.isEmpty() && lastCommittedWord.isNotEmpty()) {
                prevs.add(lastCommittedWord)
            }
            return TypingContext(activeWord, prevs)
        }
    }

    // ---------- top bar: suggestions / common emojis / clipboard / settings ----------

    private fun buildTopBar(): ViewGroup {
        val isArabic = currentLang == Lang.AR
        val typingContext = getActiveTypingContext()
        val activeTouchPoints = if (touchPointBuffer.size == typingContext.currentWord.length) {
            touchPointBuffer.toList()
        } else {
            emptyList()
        }
        val contextualSuggestions = if (currentMode == Mode.LETTERS) {
            Dictionary.getContextualSuggestions(
                currentWord = typingContext.currentWord,
                previousWords = typingContext.previousWords,
                isArabic = isArabic,
                limit = 6,
                touchPoints = activeTouchPoints
            )
        } else emptyList()

        val hasPendingMedia = !userStartedTyping && wordBuffer.isEmpty() && (clipSuggestion.isOfferable || pendingScreenshotUri != null)

        return when {
            isVoiceListening -> {
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getTopBarHeightDp()))
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(6), 0, dp(6), dp(2))
                    addView(buildVoiceTypingBar())
                }
            }
            currentMode == Mode.CLIPBOARD -> {
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getTopBarHeightDp()))
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(6), 0, dp(6), dp(2))
                    addView(iconButton(R.drawable.ic_arrow_back, "Back") { switchMode(Mode.LETTERS) })
                    addView(TextView(this@CustomKeyboardService).apply {
                        text = "Clipboard History"
                        setTextColor(textColor())
                        setTypeface(Typeface.DEFAULT_BOLD)
                        textSize = 14f
                        setPadding(dp(8), 0, dp(8), 0)
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    addView(iconButtonText("\u232b") { deleteChar() })
                }
            }
            currentMode == Mode.QUICK_MENU -> {
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getTopBarHeightDp()))
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(6), 0, dp(6), dp(2))
                    addView(iconButton(R.drawable.ic_arrow_back, "Back") { switchMode(Mode.LETTERS) })
                    addView(TextView(this@CustomKeyboardService).apply {
                        text = "Keyboard Options"
                        setTextColor(textColor())
                        setTypeface(Typeface.DEFAULT_BOLD)
                        textSize = 14f
                        setPadding(dp(8), 0, dp(8), 0)
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    })
                }
            }
            contextualSuggestions.isNotEmpty() || hasPendingMedia -> {
                buildSuggestionsTopBar(contextualSuggestions)
            }
            else -> {
                LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getTopBarHeightDp()))
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(6), 0, dp(6), dp(2))
                    addView(buildStandardToolbar())
                }
            }
        }
    }

    private fun buildSuggestionsTopBar(items: List<Dictionary.SuggestionItem>): FrameLayout {
        val root = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getTopBarHeightDp()))
            setPadding(0, 0, 0, dp(2))
            clipChildren = true
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }

        // 1. Full-width scrollable suggestions bar (with left & right padding for mic and settings gear)
        val suggestionsView = buildSuggestionsScroll(items)
        root.addView(suggestionsView)

        val bg = bgColor()

        // 2. Top-left corner: Mic button + smooth left-edge fade
        val leftGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER_VERTICAL or Gravity.LEFT
            )
        }
        val leftIconContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(bg)
            setPadding(dp(6), 0, dp(2), 0)
        }
        leftIconContainer.addView(iconButton(R.drawable.ic_mic, "Voice Typing") { triggerVoiceInput() })
        leftGroup.addView(leftIconContainer)

        val leftFadeView = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(20), ViewGroup.LayoutParams.MATCH_PARENT)
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(bg, Color.TRANSPARENT)
            )
        }
        leftGroup.addView(leftFadeView)
        root.addView(leftGroup)

        // 3. Top-right corner: Smooth right-edge fade + Settings gear button
        val rightGroup = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER_VERTICAL or Gravity.RIGHT
            )
        }
        val rightFadeView = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(20), ViewGroup.LayoutParams.MATCH_PARENT)
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.TRANSPARENT, bg)
            )
        }
        rightGroup.addView(rightFadeView)

        val rightIconContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(bg)
            setPadding(dp(2), 0, dp(6), 0)
        }
        rightIconContainer.addView(iconButton(R.drawable.ic_settings, "Keyboard Options") {
            switchMode(Mode.QUICK_MENU)
        })
        rightGroup.addView(rightIconContainer)
        root.addView(rightGroup)

        return root
    }

    private fun buildStandardToolbar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            gravity = Gravity.CENTER_VERTICAL
        }

        bar.addView(toolbarIconButton(R.drawable.ic_mic, "Voice") {
            triggerVoiceInput()
        })
        bar.addView(toolbarIconButton(R.drawable.ic_translate, "Language") {
            switchLanguage()
        })
        bar.addView(toolbarIconButton(R.drawable.ic_font_switch, "Toggle Font Style") {
            toggleFontStyle()
        })
        bar.addView(toolbarIconButton(R.drawable.ic_settings, "Settings") {
            val intent = android.content.Intent(this, MainActivity::class.java).apply {
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        })
        bar.addView(toolbarIconButton(R.drawable.ic_emoji_toolbar, "Emojis") {
            switchMode(if (currentMode == Mode.EMOJI) Mode.LETTERS else Mode.EMOJI)
        })
        bar.addView(toolbarIconButton(R.drawable.ic_clipboard, "Clipboard") {
            switchMode(Mode.CLIPBOARD)
        })
        val hintsVisible = showKeyHints()
        bar.addView(
            toolbarIconButton(
                drawableResId = if (hintsVisible) R.drawable.ic_key_hints else R.drawable.ic_key_hints_off,
                contentDesc = if (hintsVisible) "Hide Key Characters" else "Show Key Characters",
                tintColor = if (hintsVisible) accentColor() else textSecondaryColor()
            ) {
                toggleKeyHints()
            }
        )

        return bar
    }

    private fun toolbarIconButton(
        drawableResId: Int,
        contentDesc: String,
        tintColor: Int = textColor(),
        onClick: () -> Unit
    ): View {
        val size = dp(32)
        val pad = dp(5)
        return FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            val iv = ImageView(this@CustomKeyboardService).apply {
                setImageResource(drawableResId)
                setColorFilter(tintColor)
                contentDescription = contentDesc
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(pad, pad, pad, pad)
                layoutParams = FrameLayout.LayoutParams(size, size, Gravity.CENTER)
            }
            addView(iv)
            applyKeyTouchBehavior(this, pressHighlightColor(), null, KEY_RADIUS_DP) { onClick() }
        }
    }

    private fun buildVoiceTypingBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), 0, dp(4), 0)
        }

        // Animated red/accent pulsing mic icon
        val micContainer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            background = keyBackground(Color.parseColor("#33EA4335"), 18)
            isClickable = true
        }
        val micIcon = ImageView(this).apply {
            setImageResource(R.drawable.ic_mic)
            setColorFilter(Color.parseColor("#EA4335"))
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(dp(6), dp(6), dp(6), dp(6))
            layoutParams = FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER)
        }
        micContainer.addView(micIcon)
        micContainer.setOnClickListener {
            if (isVoiceListening) {
                restartListeningIfActive()
            } else {
                startVoiceTyping()
            }
        }
        bar.addView(micContainer)

        // Live text preview before committing to the typing field
        val previewTextView = TextView(this).apply {
            text = if (voiceDisplayText.isNotEmpty()) {
                voiceDisplayText
            } else {
                if (currentLang == Lang.AR) "\u062c\u0627\u0631\u064d \u0627\u0644\u0627\u0633\u062a\u0645\u0627\u0639... \u062a\u0643\u0644\u0651\u0645 \u0627\u0644\u0622\u0646" else "Listening... Speak now"
            }
            setTextColor(if (!voiceIsStatusPrompt && voiceDisplayText.isNotEmpty()) textColor() else textSecondaryColor())
            textSize = 14f
            setTypeface(Typeface.DEFAULT, if (!voiceIsStatusPrompt && voiceDisplayText.isNotEmpty()) Typeface.BOLD else Typeface.ITALIC)
            setPadding(dp(10), 0, dp(10), 0)
            isSingleLine = true
            ellipsize = android.text.TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        bar.addView(previewTextView)

        // Language toggle pill (EN / AR) so user can switch voice typing language on the fly
        val langBtn = TextView(this).apply {
            text = if (currentLang == Lang.AR) "AR" else "EN"
            setTextColor(accentColor())
            textSize = 12f
            setTypeface(Typeface.DEFAULT_BOLD)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = keyBackground(specialKeyColor(), 12)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                switchLanguage()
                // Restart listening with the new language
                startVoiceTyping()
            }
        }
        bar.addView(langBtn)

        // Commit button (send preview words to input connection)
        val sendBtn = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            background = keyBackground(accentColor(), 18)
            val sendIcon = ImageView(this@CustomKeyboardService).apply {
                setImageResource(R.drawable.ic_check)
                setColorFilter(Color.WHITE)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(8), dp(8), dp(8), dp(8))
                layoutParams = FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER)
            }
            addView(sendIcon)
            setOnClickListener {
                stopVoiceTyping(cancel = false)
            }
        }
        bar.addView(sendBtn)

        // Close / cancel button
        val closeBtn = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                marginStart = dp(4)
            }
            val closeIcon = ImageView(this@CustomKeyboardService).apply {
                setImageResource(R.drawable.ic_close)
                setColorFilter(textColor())
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(8), dp(8), dp(8), dp(8))
                layoutParams = FrameLayout.LayoutParams(dp(32), dp(32), Gravity.CENTER)
            }
            addView(closeIcon)
            setOnClickListener {
                stopVoiceTyping(cancel = true)
            }
        }
        bar.addView(closeBtn)

        return bar
    }

    fun isArabicLanguage(): Boolean = currentLang == Lang.AR

    fun commitVoiceText(text: String) {
        if (text.isNotBlank()) {
            val textToInsert = "${text.trim()} "
            currentInputConnection?.commitText(textToInsert, 1)
            clearWordBuffers()
            TypoEngine.reset()
            voiceIsStatusPrompt = false
            voiceDisplayText = text.trim()
            uncommittedVoiceText = ""
            refreshTopBar()
        }
    }

    private fun triggerVoiceInput() {
        if (isVoiceListening) {
            stopVoiceTyping(cancel = false)
            return
        }

        // 1. Check microphone runtime permission
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            val intent = Intent(this, VoicePermissionActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            startActivity(intent)
            Toast.makeText(this, "Microphone permission required for voice typing", Toast.LENGTH_SHORT).show()
            return
        }

        // 2. Check if SpeechRecognizer service is available
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            val intent = Intent(this, VoicePermissionActivity::class.java).apply {
                putExtra(VoicePermissionActivity.EXTRA_START_SPEECH_INTENT, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            startActivity(intent)
            return
        }

        startVoiceTyping()
    }

    fun startVoiceTyping() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            val intent = Intent(this, VoicePermissionActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            startActivity(intent)
            return
        }

        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            val intent = Intent(this, VoicePermissionActivity::class.java).apply {
                putExtra(VoicePermissionActivity.EXTRA_START_SPEECH_INTENT, true)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            startActivity(intent)
            return
        }

        isVoiceListening = true
        voiceDisplayText = ""
        voiceIsStatusPrompt = true
        uncommittedVoiceText = ""
        resetVoiceTimeout()
        refreshTopBar()
        startListeningInternal()
    }

    private fun startListeningInternal() {
        if (!isVoiceListening) return
        try {
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (ignored: Exception) {}
        speechRecognizer = null

        try {
            speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
                setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        resetVoiceTimeout()
                    }

                    override fun onBeginningOfSpeech() {
                        resetVoiceTimeout()
                    }

                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {
                        // User paused speaking. Keep listening session alive.
                    }

                    override fun onError(error: Int) {
                        if (!isVoiceListening) return
                        when (error) {
                            SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> {
                                stopVoiceTyping(cancel = true)
                                val intent = Intent(this@CustomKeyboardService, VoicePermissionActivity::class.java).apply {
                                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                                }
                                startActivity(intent)
                            }
                            else -> {
                                // Every other error (no match, speech timeout, client, busy,
                                // network, audio, server, disconnected, unsupported/unavailable
                                // language, etc.) is treated as transient \u2014 e.g. someone nearby
                                // spoke in a language the recognizer doesn't understand, so that
                                // bit just gets dismissed and listening keeps going, still only
                                // ever committing what it can recognize in the supported
                                // language. Keep the mic session alive for the full configured
                                // time frame by retrying instead of silently giving up and
                                // requiring a manual tap.
                                voiceIsStatusPrompt = true
                                voiceDisplayText = if (currentLang == Lang.AR) "\u062a\u0643\u0644\u0651\u0645 \u0627\u0644\u0622\u0646..." else "Listening..."
                                uncommittedVoiceText = ""
                                refreshTopBar()
                                voiceHandler.postDelayed({
                                    if (isVoiceListening) {
                                        restartListeningIfActive()
                                    }
                                }, 350)
                            }
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        if (!matches.isNullOrEmpty()) {
                            val recognized = matches[0].trim()
                            if (recognized.isNotEmpty()) {
                                val ic = currentInputConnection
                                if (ic != null) {
                                    ic.commitText("$recognized ", 1)
                                }
                                voiceIsStatusPrompt = false
                                voiceDisplayText = recognized
                                uncommittedVoiceText = ""
                                refreshTopBar()
                            }
                        }
                        if (isVoiceListening) {
                            voiceHandler.postDelayed({ restartListeningIfActive() }, 400)
                        }
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val matches = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        if (!matches.isNullOrEmpty()) {
                            val partial = matches[0].trim()
                            if (partial.isNotEmpty()) {
                                voiceIsStatusPrompt = false
                                voiceDisplayText = partial
                                uncommittedVoiceText = partial
                                refreshTopBar()
                            }
                        }
                        resetVoiceTimeout()
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
            }

            val targetLangCode = if (currentLang == Lang.AR) "ar-SA" else "en-US"
            val recognizerIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, targetLangCode)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, targetLangCode)
                putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, targetLangCode)
                putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 2000L)
                putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            }

            speechRecognizer?.startListening(recognizerIntent)
        } catch (e: Exception) {
            voiceIsStatusPrompt = true
            voiceDisplayText = if (currentLang == Lang.AR) "\u0627\u0636\u063a\u0637 \u0639\u0644\u0649 \u0627\u0644\u0645\u064a\u0643\u0631\u0648\u0641\u0648\u0646 \u0644\u0644\u062a\u062d\u062f\u062b" else "Tap mic to speak"
            uncommittedVoiceText = ""
            refreshTopBar()
        }
    }

    private fun restartListeningIfActive() {
        if (!isVoiceListening) return
        startListeningInternal()
    }

    private fun resetVoiceTimeout() {
        voiceTimeoutRunnable?.let { voiceHandler.removeCallbacks(it) }
        val timeoutSeconds = prefs.getInt("voice_typing_timeout_sec", 180)
        val runnable = Runnable {
            if (isVoiceListening) {
                stopVoiceTyping(cancel = false)
            }
        }
        voiceTimeoutRunnable = runnable
        voiceHandler.postDelayed(runnable, timeoutSeconds * 1000L)
    }

    private fun commitVoicePreview() {
        if (!voiceIsStatusPrompt && uncommittedVoiceText.isNotBlank()) {
            val textToInsert = "${uncommittedVoiceText.trim()} "
            currentInputConnection?.commitText(textToInsert, 1)
            uncommittedVoiceText = ""
        }
    }

    private fun stopVoiceTyping(cancel: Boolean = false) {
        voiceTimeoutRunnable?.let { voiceHandler.removeCallbacks(it) }
        voiceTimeoutRunnable = null
        if (!cancel) {
            commitVoicePreview()
        }
        try {
            speechRecognizer?.stopListening()
            speechRecognizer?.cancel()
            speechRecognizer?.destroy()
        } catch (ignored: Exception) {}
        speechRecognizer = null
        isVoiceListening = false
        voiceDisplayText = ""
        voiceIsStatusPrompt = true
        uncommittedVoiceText = ""
        refreshTopBar()
    }

    private fun buildSuggestionsScroll(items: List<Dictionary.SuggestionItem>): View {
        val scroll = HorizontalScrollView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isHorizontalScrollBarEnabled = false
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            clipToPadding = false
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            // Start and end padding (52dp each) so the first and last suggestions stay clear
            // of the left mic button and right settings gear button!
            setPadding(dp(52), 0, dp(52), 0)
            clipToPadding = false
        }

        val expressive = isPixelExpressiveLayout()
        var hasLeadingChip = false

        // 1. Show copied text or screenshot 1st if user hasn't started typing yet
        if (!userStartedTyping && wordBuffer.isEmpty()) {
            val clipText = if (clipSuggestion.isOfferable) clipSuggestion.text else null
            val shotUri = pendingScreenshotUri

            if (shotUri != null && pendingScreenshotTime > pendingClipTime) {
                container.addView(buildScreenshotChip(shotUri))
                hasLeadingChip = true
                if (!clipText.isNullOrBlank()) {
                    if (!expressive) container.addView(createSuggestionDivider())
                    container.addView(buildCopiedTextChip(clipText))
                    clipSuggestion.onChipRendered()
                }
            } else if (!clipText.isNullOrBlank()) {
                container.addView(buildCopiedTextChip(clipText))
                clipSuggestion.onChipRendered()
                hasLeadingChip = true
                if (shotUri != null) {
                    if (!expressive) container.addView(createSuggestionDivider())
                    container.addView(buildScreenshotChip(shotUri))
                }
            }
        }

        // 2. Regular contextual suggestions
        val topWords = items.filter { !it.isEmoji }.take(6)
        topWords.forEachIndexed { index, item ->
            if (!expressive && (index > 0 || hasLeadingChip)) {
                container.addView(createSuggestionDivider())
            }
            container.addView(suggestionChip(item, isPrimarySlot = (index == 0)))
        }
        scroll.addView(container)
        return scroll
    }

    private fun buildCopiedTextChip(text: String): View {
        val expressive = isPixelExpressiveLayout()
        val palette = currentPalette()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(14), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply {
                if (expressive) setMargins(dp(3), dp(5), dp(3), dp(5))
            }
            val normalBg: Drawable = if (expressive) {
                roundedDrawable(palette.suggestionChipBg, PILL_RADIUS_DP)
            } else {
                ColorDrawable(Color.TRANSPARENT)
            }
            val pressedBg = roundedDrawable(pressHighlightColor(), if (expressive) PILL_RADIUS_DP else KEY_RADIUS_DP)
            val sld = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), pressedBg)
                addState(intArrayOf(), normalBg)
            }
            background = sld
            isClickable = true
            isFocusable = true
        }

        val icon = ImageView(this).apply {
            setImageResource(R.drawable.ic_clipboard)
            setColorFilter(textColor())
            val iconSize = dp(16)
            layoutParams = LinearLayout.LayoutParams(iconSize, iconSize).apply {
                marginEnd = dp(6)
            }
        }
        container.addView(icon)

        val display = formatCopiedTextPreview(text)
        val tv = TextView(this).apply {
            this.text = display
            setTextColor(textColor())
            setTypeface(getKeyTypeface())
            // Match the normal suggestion chips instead of the old 13sp, and give the copied
            // snippet room to show instead of a handful of letters.
            textSize = getSuggestionFontSize()
            isSingleLine = true
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxWidth = dp(200)
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
        }
        container.addView(tv)

        container.setOnClickListener {
            container.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
            currentInputConnection?.commitText(text, 1)
            // Tapping it spends this copy for good.
            clipSuggestion.onChipUsed()
            userStartedTyping = true
            scheduleTopBarRefresh()
        }

        return container
    }

    private fun buildScreenshotChip(uri: Uri): View {
        val expressive = isPixelExpressiveLayout()
        val palette = currentPalette()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, dp(10), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply {
                if (expressive) setMargins(dp(3), dp(5), dp(3), dp(5))
            }
            val normalBg: Drawable = if (expressive) {
                roundedDrawable(palette.suggestionChipBg, PILL_RADIUS_DP)
            } else {
                ColorDrawable(Color.TRANSPARENT)
            }
            val pressedBg = roundedDrawable(pressHighlightColor(), if (expressive) PILL_RADIUS_DP else KEY_RADIUS_DP)
            val sld = StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_pressed), pressedBg)
                addState(intArrayOf(), normalBg)
            }
            background = sld
            isClickable = true
            isFocusable = true
        }

        var thumbnailLoaded = false
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val thumb = contentResolver.loadThumbnail(uri, android.util.Size(dp(26), dp(26)), null)
                if (thumb != null) {
                    val iv = ImageView(this).apply {
                        setImageBitmap(thumb)
                        scaleType = ImageView.ScaleType.CENTER_CROP
                        layoutParams = LinearLayout.LayoutParams(dp(22), dp(22)).apply {
                            marginEnd = dp(6)
                        }
                        background = roundedDrawable(Color.TRANSPARENT, dp(4))
                        clipToOutline = true
                    }
                    container.addView(iv)
                    thumbnailLoaded = true
                }
            }
        } catch (e: Throwable) {
            // fallback
        }

        if (!thumbnailLoaded) {
            val iv = ImageView(this).apply {
                setImageResource(R.drawable.ic_grid)
                setColorFilter(textColor())
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                    marginEnd = dp(6)
                }
            }
            container.addView(iv)
        }

        val tv = TextView(this).apply {
            this.text = if (currentLang == Lang.AR) "\u0644\u0642\u0637\u0629 \u0634\u0627\u0634\u0629" else "Screenshot"
            setTextColor(textColor())
            setTypeface(getKeyTypeface())
            textSize = 13f
            isSingleLine = true
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
        }
        container.addView(tv)

        container.setOnClickListener {
            container.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
            sendScreenshotToChat(uri)
            lastSeenScreenshotUri = uri
            pendingScreenshotUri = null
            userStartedTyping = true
            refreshTopBar()
        }

        return container
    }

    private fun sendScreenshotToChat(uri: Uri): Boolean {
        val ic = currentInputConnection
        val info = currentInputEditorInfo
        if (ic != null && info != null) {
            try {
                val mimeType = contentResolver.getType(uri) ?: "image/png"
                val description = ClipDescription("Screenshot", arrayOf(mimeType, "image/png", "image/jpeg"))
                val contentInfo = InputContentInfoCompat(uri, description, null)
                val flags = InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION

                val success = InputConnectionCompat.commitContent(ic, info, contentInfo, flags, null)
                if (success) {
                    return true
                }
            } catch (e: Exception) {
                android.util.Log.w("CustomKeyboard", "Direct commitContent error", e)
            }
        }

        // Fallback: copy to clipboard so user can paste immediately
        try {
            val clipData = ClipData.newUri(contentResolver, "Screenshot", uri)
            clipboardManager.setPrimaryClip(clipData)
            Toast.makeText(this, "Screenshot copied to clipboard. Paste to send.", Toast.LENGTH_SHORT).show()
            return true
        } catch (e: Exception) {
            android.util.Log.e("CustomKeyboard", "Clipboard copy error", e)
        }
        return false
    }

    private fun createSuggestionDivider(): View {
        return View(this).apply {
            setBackgroundColor(currentPalette().dividerColor)
            val w = dp(1)
            val h = dp(18)
            layoutParams = LinearLayout.LayoutParams(w, h).apply {
                gravity = Gravity.CENTER_VERTICAL
                marginStart = dp(1)
                marginEnd = dp(1)
            }
        }
    }

    private fun emojiChip(emoji: String, isFewItems: Boolean = false): TextView {
        val resting = keyBackground(specialKeyColor(), KEY_RADIUS_DP)
        return TextView(this).apply {
            text = emoji
            textSize = 17f
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(dp(8), 0, dp(8), 0)
            layoutParams = if (isFewItems) {
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 0.75f).apply {
                    setMargins(dp(2), dp(4), dp(2), dp(4))
                }
            } else {
                LinearLayout.LayoutParams(dp(44), ViewGroup.LayoutParams.MATCH_PARENT).apply {
                    setMargins(dp(2), dp(4), dp(2), dp(4))
                }
            }
            background = resting
            applyKeyTouchBehavior(this, pressHighlightColor(), resting, KEY_RADIUS_DP) {
                currentInputConnection?.commitText("$emoji ", 1)
                clearWordBuffers()
                refreshTopBar()
            }
        }
    }

    private fun buildCommonEmojiScroll(): HorizontalScrollView {
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        commonEmojis.forEachIndexed { index, emoji ->
            if (index > 0) {
                inner.addView(createSuggestionDivider())
            }
            inner.addView(TextView(this).apply {
                text = emoji
                textSize = 18f
                includeFontPadding = false
                gravity = Gravity.CENTER
                setPadding(dp(10), 0, dp(10), 0)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT)
                applyKeyTouchBehavior(this, pressHighlightColor(), null, KEY_RADIUS_DP) {
                    currentInputConnection?.commitText(emoji, 1)
                }
            })
        }
        return HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            addView(inner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }

    private fun suggestionChip(item: Dictionary.SuggestionItem, isPrimarySlot: Boolean = false): View {
        val expressive = isPixelExpressiveLayout()
        val palette = currentPalette()
        val usePrimaryHighlight = expressive && isPrimarySlot
        val tv = TextView(this).apply {
            text = item.text
            setTextColor(if (usePrimaryHighlight) palette.suggestionPrimaryText else textColor())
            setTypeface(getKeyTypeface(), if (usePrimaryHighlight) Typeface.BOLD else Typeface.NORMAL)
            textSize = getSuggestionFontSize()
            includeFontPadding = false
            isSingleLine = true
            maxLines = 1
            ellipsize = null // Show the full word, never truncate!
            gravity = Gravity.CENTER
            setPadding(dp(14), 0, dp(14), 0)
            minimumWidth = dp(48)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply {
                if (expressive) {
                    setMargins(dp(3), dp(5), dp(3), dp(5))
                }
            }
        }

        // Use StateListDrawable for press highlight without blocking HorizontalScrollView scroll gestures
        val normal: Drawable = if (expressive) {
            roundedDrawable(
                if (usePrimaryHighlight) palette.suggestionPrimaryBg else palette.suggestionChipBg,
                PILL_RADIUS_DP
            )
        } else {
            ColorDrawable(Color.TRANSPARENT)
        }
        val pressed = roundedDrawable(pressHighlightColor(), if (expressive) PILL_RADIUS_DP else KEY_RADIUS_DP)
        val sld = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), normal)
        }
        tv.background = sld
        tv.isClickable = true
        tv.isFocusable = true

        tv.setOnClickListener {
            tv.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
            val ctx = getActiveTypingContext()
            Dictionary.recordUsedWord(item.text, ctx.prev1, ctx.prev2)
            lastCommittedWord = item.text
            val lengthToDelete = if (ctx.currentWord.isNotEmpty()) ctx.currentWord.length else wordBuffer.length
            if (lengthToDelete > 0) {
                currentInputConnection?.deleteSurroundingText(lengthToDelete, 0)
            }
            // A tapped suggestion replaces the printed word, so a Typo record taken against those
            // characters no longer matches the field: drop it instead of firing half a word.
            TypoEngine.reset()
            clearWordBuffers()
            currentInputConnection?.commitText("${item.text} ", 1)
            scheduleTopBarRefresh()
        }
        return tv
    }

    private fun iconButton(drawableResId: Int, contentDesc: String, onClick: () -> Unit): View {
        val size = dp(32)
        val pad = dp(5)
        return ImageView(this).apply {
            setImageResource(drawableResId)
            setColorFilter(textColor())
            contentDescription = contentDesc
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                marginStart = dp(3)
                marginEnd = dp(2)
            }
            applyKeyTouchBehavior(this, pressHighlightColor(), null, KEY_RADIUS_DP) { onClick() }
        }
    }

    private fun iconButtonText(symbol: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = symbol
            setTextColor(textColor())
            textSize = 16f
            gravity = Gravity.CENTER
            val size = dp(28)
            layoutParams = LinearLayout.LayoutParams(size, size).apply { marginStart = dp(3) }
            applyKeyTouchBehavior(this, pressHighlightColor(), null, KEY_RADIUS_DP) { onClick() }
        }
    }

    // ---------- quick menu page (Settings + Clipboard/Effects shortcut) ----------

    private fun buildQuickMenuPanel(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(235))
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val buttonsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        fun makeQuickMenuTile(
            iconRes: Int,
            label: String,
            contentDesc: String,
            onClick: () -> Unit
        ): View {
            val resting = keyBackground(keyColor(), KEY_RADIUS_DP, insetHDp = 4, insetVDp = 4, showStroke = true)
            return LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, dp(132), 1f).apply {
                    setMargins(dp(8), 0, dp(8), 0)
                }
                background = resting
                setPadding(dp(12), dp(16), dp(12), dp(16))

                val iv = ImageView(this@CustomKeyboardService).apply {
                    setImageResource(iconRes)
                    setColorFilter(textColor())
                    this.contentDescription = contentDesc
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                        bottomMargin = dp(10)
                    }
                }
                addView(iv)

                val tv = TextView(this@CustomKeyboardService).apply {
                    text = label
                    setTextColor(textColor())
                    setTypeface(getKeyTypeface())
                    textSize = 14f
                    gravity = Gravity.CENTER
                }
                addView(tv)

                applyKeyTouchBehavior(this, pressHighlightColor(), resting, KEY_RADIUS_DP) {
                    onClick()
                }
            }
        }

        // 1. Gear icon -> opens actual keyboard settings (MainActivity)
        buttonsRow.addView(
            makeQuickMenuTile(
                iconRes = R.drawable.ic_settings,
                label = "Settings",
                contentDesc = "Keyboard Settings"
            ) {
                val intent = Intent(this@CustomKeyboardService, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(intent)
            }
        )

        // 2. Clipboard icon -> opens effects shortcut & clipboard panel on the keyboard
        buttonsRow.addView(
            makeQuickMenuTile(
                iconRes = R.drawable.ic_clipboard,
                label = "Clipboard",
                contentDesc = "Effects & Clipboard"
            ) {
                switchMode(Mode.CLIPBOARD)
            }
        )

        root.addView(buttonsRow)
        return root
    }

    // ---------- clipboard panel with hidden covert effect toggles ----------

    private fun buildClipboardPanel(): ScrollView {
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(235))
            isFillViewport = true
        }
        val mainLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(8))
        }

        // 1. Covert Effect Quick-Toggle Bar (Discreet flat white icons with indicator lights)
        val effectBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
            val barBg = GradientDrawable().apply {
                setColor(specialKeyColor())
                cornerRadius = dp(8).toFloat()
            }
            background = barBg
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        }

        // Effect 1: Covert Typing (Google Incognito Fedora & Glasses)
        effectBar.addView(createEffectIconButton(
            iconRes = R.drawable.ic_effect_covert,
            title = "Covert Typing",
            isActive = covertManager.isCovertActive,
            isSelectedTab = selectedClipboardEffectTab == "covert"
        ) {
            if (selectedClipboardEffectTab != "covert") {
                selectedClipboardEffectTab = "covert"
            } else {
                covertManager.toggleCovert()
            }
            render()
        })

        // Effect 2: Math Magic Equation (Google Material Calculator)
        effectBar.addView(createEffectIconButton(
            iconRes = R.drawable.ic_effect_math,
            title = "Math Equation",
            isActive = covertManager.isMathEnabled,
            isSelectedTab = selectedClipboardEffectTab == "math"
        ) {
            if (selectedClipboardEffectTab != "math") {
                selectedClipboardEffectTab = "math"
            } else {
                covertManager.isMathEnabled = !covertManager.isMathEnabled
            }
            render()
        })

        // Effect 3: Delete Peek (Material Trash Bin + Peek Eye)
        effectBar.addView(createEffectIconButton(
            iconRes = R.drawable.ic_effect_delete_peek,
            title = "Delete Peek",
            isActive = covertManager.isDeletePeekEnabled,
            isSelectedTab = selectedClipboardEffectTab == "delete_peek"
        ) {
            if (selectedClipboardEffectTab != "delete_peek") {
                selectedClipboardEffectTab = "delete_peek"
            } else {
                covertManager.isDeletePeekEnabled = !covertManager.isDeletePeekEnabled
            }
            render()
        })

        // Effect 4: Any Word / Line Text Peek (Material Visibility Eye)
        effectBar.addView(createEffectIconButton(
            iconRes = R.drawable.ic_effect_text_peek,
            title = "Text Peek",
            isActive = covertManager.isTextPeekEnabled,
            isSelectedTab = selectedClipboardEffectTab == "text_peek"
        ) {
            if (selectedClipboardEffectTab != "text_peek") {
                selectedClipboardEffectTab = "text_peek"
            } else {
                covertManager.isTextPeekEnabled = !covertManager.isTextPeekEnabled
            }
            render()
        })

        // Effect 5: API Text Replace (Material Swap Arrows)
        effectBar.addView(createEffectIconButton(
            iconRes = R.drawable.ic_effect_replace,
            title = "Text Replace",
            isActive = covertManager.isTextReplaceEnabled,
            isSelectedTab = selectedClipboardEffectTab == "replace"
        ) {
            if (selectedClipboardEffectTab != "replace") {
                selectedClipboardEffectTab = "replace"
            } else {
                covertManager.isTextReplaceEnabled = !covertManager.isTextReplaceEnabled
            }
            render()
        })

        // Effect 6: Typo (blind-type peek): records the key really hit, prints a neighbour
        effectBar.addView(createEffectIconButton(
            iconRes = R.drawable.ic_effect_typo,
            title = "Typo",
            isActive = covertManager.isTypoEnabled,
            isSelectedTab = selectedClipboardEffectTab == "typo"
        ) {
            if (selectedClipboardEffectTab != "typo") {
                selectedClipboardEffectTab = "typo"
            } else {
                covertManager.isTypoEnabled = !covertManager.isTypoEnabled
                TypoEngine.reset()
            }
            render()
        })

        mainLayout.addView(effectBar)

        // 2. Active Effect Sub-Effects & Line Selector Inspector Card
        mainLayout.addView(buildSubEffectsPanel(selectedClipboardEffectTab))

        // 3. Enter Button Behavior Toggle Chip Row
        val enterToggleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(2), dp(6), dp(6))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(4)
            }
        }

        val enterModes = listOf(
            Triple("auto_field", "Based on Field", "\uD83D\uDCDD Field"),
            Triple("auto_effect", "Based on Effect", "\u26a1 Effect"),
            Triple("newline_only", "Next Line Only", "\u21b5 Next Line"),
            Triple("search_only", "Search Action Only", "\uD83D\uDD0D Search")
        )

        val currentEnterMode = covertManager.enterKeyBehavior
        enterModes.forEach { (modeKey, fullDesc, chipLabel) ->
            val isSelected = currentEnterMode == modeKey
            val chip = TextView(this).apply {
                text = chipLabel
                textSize = 11f
                setTypeface(if (isSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT)
                gravity = Gravity.CENTER
                includeFontPadding = false
                setTextColor(if (isSelected) enterIconColor() else textColor())
                setPadding(dp(4), dp(4), dp(4), dp(4))
                val bg = GradientDrawable().apply {
                    setColor(if (isSelected) accentColor() else specialKeyColor())
                    cornerRadius = dp(6).toFloat()
                    if (!isSelected) {
                        setStroke(dp(1), if (isDarkMode()) Color.parseColor("#3C4043") else Color.parseColor("#DADCE0"))
                    }
                }
                background = bg
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(2), 0, dp(2), 0)
                }
                setOnClickListener {
                    covertManager.enterKeyBehavior = modeKey
                    Toast.makeText(this@CustomKeyboardService, "Enter key: $fullDesc", Toast.LENGTH_SHORT).show()
                    render()
                }
            }
            enterToggleRow.addView(chip)
        }
        mainLayout.addView(enterToggleRow)

        // 3.5 Universal Trigger Status and Quick Toggles
        val triggerHeader = TextView(this).apply {
            text = "\u26a1 Universal Triggers"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setTextColor(if (isDarkMode()) Color.parseColor("#8AB4F8") else Color.parseColor("#1A73E8"))
            setPadding(dp(12), dp(8), dp(12), dp(2))
        }
        mainLayout.addView(triggerHeader)

        val triggerChipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(10), dp(2), dp(10), dp(6))
        }

        val volOn = TriggerManager.isVolumeTriggerEnabled(this)
        val proxOn = TriggerManager.isProximityTriggerEnabled(this)
        val enterOn = TriggerManager.isEnterTriggerEnabled(this)
        val delayOn = TriggerManager.isDelayTriggerEnabled(this)
        val delayStr = TriggerManager.getDelayFormatted(this)

        val triggerItems = listOf(
            Triple("Vol Up/Dn", volOn) {
                TriggerManager.setVolumeTriggerEnabled(this@CustomKeyboardService, !volOn)
                Toast.makeText(this@CustomKeyboardService, "Volume Trigger: ${if (!volOn) "ON" else "OFF"}", Toast.LENGTH_SHORT).show()
                render()
            },
            Triple("Proximity", proxOn) {
                TriggerManager.setProximityTriggerEnabled(this@CustomKeyboardService, !proxOn)
                Toast.makeText(this@CustomKeyboardService, "Proximity Trigger: ${if (!proxOn) "ON" else "OFF"}", Toast.LENGTH_SHORT).show()
                render()
            },
            Triple("Enter/Search", enterOn) {
                TriggerManager.setEnterTriggerEnabled(this@CustomKeyboardService, !enterOn)
                Toast.makeText(this@CustomKeyboardService, "Enter/Search Trigger: ${if (!enterOn) "ON" else "OFF"}", Toast.LENGTH_SHORT).show()
                render()
            },
            Triple("Timer ($delayStr)", delayOn) {
                TriggerManager.setDelayTriggerEnabled(this@CustomKeyboardService, !delayOn)
                Toast.makeText(this@CustomKeyboardService, "Time Delay Trigger: ${if (!delayOn) "ON ($delayStr)" else "OFF"}", Toast.LENGTH_SHORT).show()
                render()
            }
        )

        for ((label, isEnabled, onClick) in triggerItems) {
            val chip = TextView(this).apply {
                text = "${if (isEnabled) "\u2713 " else ""}$label"
                textSize = 10.5f
                gravity = Gravity.CENTER
                setPadding(dp(4), dp(5), dp(4), dp(5))
                setTextColor(if (isEnabled) Color.WHITE else (if (isDarkMode()) Color.parseColor("#9AA0A6") else Color.parseColor("#5F6368")))
                val bg = GradientDrawable().apply {
                    cornerRadius = dp(6).toFloat()
                    setColor(if (isEnabled) (if (isDarkMode()) Color.parseColor("#1A73E8") else Color.parseColor("#185ABC"))
                             else (if (isDarkMode()) Color.parseColor("#292A2D") else Color.parseColor("#F1F3F4")))
                    if (!isEnabled) {
                        setStroke(dp(1), if (isDarkMode()) Color.parseColor("#3C4043") else Color.parseColor("#DADCE0"))
                    }
                }
                background = bg
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(2), 0, dp(2), 0)
                }
                setOnClickListener { onClick() }
            }
            triggerChipsRow.addView(chip)
        }
        mainLayout.addView(triggerChipsRow)

        // 4. Regular Clipboard Item List
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val items = clipHistory.getAll()

        if (items.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "No clipboard items yet"
                setTextColor(textColor())
                alpha = 0.6f
                setPadding(dp(12), dp(12), dp(12), dp(12))
            })
        } else {
            items.forEach { item ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    setOnClickListener {
                        currentInputConnection?.commitText(item, 1)
                        switchMode(Mode.LETTERS)
                    }
                }
                val itemLabel = TextView(this).apply {
                    text = if (item.length > 60) item.substring(0, 60) + "\u2026" else item
                    setTextColor(textColor())
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                }
                val delete = TextView(this).apply {
                    text = "\u2715"
                    setTextColor(textColor())
                    alpha = 0.6f
                    setPadding(dp(10), 0, dp(4), 0)
                    setOnClickListener {
                        clipHistory.remove(item)
                        render()
                    }
                }
                row.addView(itemLabel)
                row.addView(delete)
                list.addView(row)
            }
            list.addView(TextView(this).apply {
                text = "Clear all"
                setTextColor(accentColor())
                setPadding(dp(12), dp(8), dp(12), dp(8))
                setOnClickListener {
                    clipHistory.clear()
                    render()
                }
            })
        }
        mainLayout.addView(list)
        scroll.addView(mainLayout)
        return scroll
    }

    /**
     * Dedicated Sub-Effects inspector card that dynamically adapts to whichever magic effect is selected.
     * Includes interactive line selectors, stepper wheels, sub-effect toggle switches, and mode chips.
     */
    private fun buildSubEffectsPanel(effectKey: String): View {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val bg = GradientDrawable().apply {
                setColor(if (isDarkMode()) Color.parseColor("#1F2225") else Color.parseColor("#F8F9FA"))
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), if (isDarkMode()) Color.parseColor("#34383C") else Color.parseColor("#E0E0E0"))
            }
            background = bg
            setPadding(dp(10), dp(8), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        }

        // Header: Icon + Title + Master Armed/Standby Switch
        val isMasterActive = when (effectKey) {
            "covert" -> covertManager.isCovertActive
            "math" -> covertManager.isMathEnabled
            "delete_peek" -> covertManager.isDeletePeekEnabled
            "text_peek" -> covertManager.isTextPeekEnabled
            "replace" -> covertManager.isTextReplaceEnabled
            "typo" -> covertManager.isTypoEnabled
            else -> false
        }
        val effectTitle = when (effectKey) {
            "covert" -> "Covert Typing Engine"
            "math" -> "Math Magic Equation"
            "delete_peek" -> "Delete Peek Magic"
            "text_peek" -> "Universal Text Peek"
            "replace" -> "API Text Replace"
            "typo" -> "Typo Blind-Type"
            else -> "Magic Effect"
        }
        val effectIconRes = when (effectKey) {
            "covert" -> R.drawable.ic_effect_covert
            "math" -> R.drawable.ic_effect_math
            "delete_peek" -> R.drawable.ic_effect_delete_peek
            "text_peek" -> R.drawable.ic_effect_text_peek
            "replace" -> R.drawable.ic_effect_replace
            "typo" -> R.drawable.ic_effect_typo
            else -> R.drawable.ic_clipboard
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(6))
        }

        val headerIcon = ImageView(this).apply {
            setImageResource(effectIconRes)
            setColorFilter(if (isMasterActive) (if (isDarkMode()) Color.parseColor("#00E676") else Color.parseColor("#2E7D32")) else textColor())
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply { marginEnd = dp(8) }
        }
        val headerTitle = TextView(this).apply {
            text = effectTitle
            setTextColor(textColor())
            setTypeface(Typeface.DEFAULT_BOLD)
            textSize = 13.5f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val masterSwitch = createCustomSwitchView(isMasterActive) { newChecked ->
            when (effectKey) {
                "covert" -> covertManager.isCovertActive = newChecked
                "math" -> covertManager.isMathEnabled = newChecked
                "delete_peek" -> covertManager.isDeletePeekEnabled = newChecked
                "text_peek" -> covertManager.isTextPeekEnabled = newChecked
                "replace" -> covertManager.isTextReplaceEnabled = newChecked
                "typo" -> {
                    covertManager.isTypoEnabled = newChecked
                    TypoEngine.reset()
                }
            }
            val status = if (newChecked) "ARMED" else "OFF"
            Toast.makeText(this@CustomKeyboardService, "$effectTitle: $status", Toast.LENGTH_SHORT).show()
            render()
        }

        headerRow.addView(headerIcon)
        headerRow.addView(headerTitle)
        headerRow.addView(masterSwitch)
        panel.addView(headerRow)

        // Subtle divider
        val div = View(this).apply {
            setBackgroundColor(if (isDarkMode()) Color.parseColor("#34383C") else Color.parseColor("#E0E0E0"))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                bottomMargin = dp(6)
            }
        }
        panel.addView(div)

        // Sub-Effects based on effectKey
        when (effectKey) {
            "math" -> {
                // Target Mode Chips (Formula Total vs Specific Line)
                panel.addView(buildOptionChipsRow(
                    label = "Target Calculation Mode",
                    options = listOf("total" to "\u2211 Total Formula", "line" to "\uD83C\uDFAF Specific Line"),
                    selectedKey = covertManager.mathTargetMode
                ) { newMode ->
                    covertManager.mathTargetMode = newMode
                    render()
                })

                // Line Number Selector & Wheel
                panel.addView(buildLineSelectorWheel(
                    currentLine = covertManager.mathTargetLine,
                    maxLines = 10,
                    label = "Target Line Number (N.list)",
                    subtitle = if (covertManager.mathTargetMode == "line") "Extracts spectator's number from line #" else "Can also reference line # in formula"
                ) { newLine ->
                    covertManager.mathTargetLine = newLine
                    render()
                })

                // Sub-effect toggles
                panel.addView(buildSubEffectToggleRow(
                    title = "Send to Inject API",
                    subtitle = "Webhook POST result to spectator remote server",
                    isChecked = covertManager.mathSendToInject
                ) {
                    covertManager.mathSendToInject = it
                    render()
                })

                panel.addView(buildSubEffectToggleRow(
                    title = "Local Push Notification",
                    subtitle = "Preview result in system notification shade",
                    isChecked = covertManager.mathLocalNotification
                ) {
                    covertManager.mathLocalNotification = it
                    render()
                })

                // Formula Presets quick row
                panel.addView(buildOptionChipsRow(
                    label = "Formula Equation",
                    options = listOf(
                        "L1+L2" to "L1 + L2",
                        "L1-L2" to "L1 - L2",
                        "L1*L2" to "L1 \u00d7 L2",
                        "L1+L2+L3" to "L1+L2+L3"
                    ),
                    selectedKey = covertManager.mathEquation
                ) { eq ->
                    covertManager.mathEquation = eq
                    Toast.makeText(this, "Formula set: $eq", Toast.LENGTH_SHORT).show()
                    render()
                })
            }

            "text_peek" -> {
                // Peek Scope Chips
                panel.addView(buildOptionChipsRow(
                    label = "Peek Target Scope",
                    options = listOf(
                        "all" to "All Text",
                        "cursor_line" to "Cursor Line",
                        "line" to "\uD83C\uDFAF Line Number"
                    ),
                    selectedKey = covertManager.textPeekMode
                ) { newScope ->
                    covertManager.textPeekMode = newScope
                    render()
                })

                // Line Number Selector & Wheel
                panel.addView(buildLineSelectorWheel(
                    currentLine = covertManager.textPeekTargetLine,
                    maxLines = 10,
                    label = "Target Line Number",
                    subtitle = "Reads spectator text on this specific line"
                ) { newLine ->
                    covertManager.textPeekTargetLine = newLine
                    render()
                })

                // Sub-effect toggles
                panel.addView(buildSubEffectToggleRow(
                    title = "Send to Inject API",
                    subtitle = "Webhook POST text peek payload remotely",
                    isChecked = covertManager.textPeekSendToInject
                ) {
                    covertManager.textPeekSendToInject = it
                    render()
                })

                panel.addView(buildSubEffectToggleRow(
                    title = "Local Push Notification",
                    subtitle = "Show peeked text in system notifications",
                    isChecked = covertManager.textPeekLocalNotification
                ) {
                    covertManager.textPeekLocalNotification = it
                    render()
                })
            }

            "covert" -> {
                // Covert Mode Selection (Standard Covert Typing vs Covert Reveal API typing)
                panel.addView(buildOptionChipsRow(
                    label = "Covert Typing Effect Mode",
                    options = listOf(
                        "standard" to "\uD83C\uDFAD Standard Covert",
                        "reveal" to "\u2728 Covert Reveal"
                    ),
                    selectedKey = covertManager.covertMode
                ) { newMode ->
                    covertManager.covertMode = newMode
                    if (newMode == "reveal") {
                        covertManager.resetRevealSession()
                        covertManager.fetchLatestApiValue()
                    }
                    render()
                })

                if (covertManager.covertMode == "reveal") {
                    val apiInfo = covertManager.getEffectiveApiRevealValue()
                    val isDone = covertManager.isRevealCompleted
                    val prog = if (isDone) "Finished (appended .)" else "${covertManager.revealIndex}/${apiInfo.length} chars typed"

                    panel.addView(TextView(this).apply {
                        text = "API Info: \"$apiInfo\"\nProgress: $prog\n\u2022 Type ANY key to reveal API data character-by-character.\n\u2022 Automatically adds (.) and stealth vibrates when done."
                        setTextColor(textColor())
                        textSize = 11.5f
                        setPadding(0, dp(2), 0, dp(4))
                    })

                    // Quick action buttons for Covert Reveal: Fetch API Now & Reset
                    val revealButtonsRow = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(0, dp(4), 0, dp(4))
                    }
                    val actionBtnBg = {
                        GradientDrawable().apply {
                            setColor(specialKeyColor())
                            cornerRadius = dp(8).toFloat()
                            setStroke(dp(1), if (isDarkMode()) Color.parseColor("#3C4043") else Color.parseColor("#DADCE0"))
                        }
                    }
                    val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

                    revealButtonsRow.addView(TextView(this).apply {
                        text = "\uD83D\uDD04 Fetch API Now"
                        textSize = 11f
                        setTextColor(textColor())
                        background = actionBtnBg()
                        gravity = Gravity.CENTER
                        layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginEnd = dp(4) }
                        setOnClickListener {
                            Toast.makeText(this@CustomKeyboardService, "Fetching latest API info...", Toast.LENGTH_SHORT).show()
                            covertManager.fetchLatestApiValue { success, result ->
                                mainHandler.post {
                                    Toast.makeText(this@CustomKeyboardService, if (success) "Fetched: \"$result\"" else "API: $result", Toast.LENGTH_SHORT).show()
                                    render()
                                }
                            }
                        }
                    })
                    revealButtonsRow.addView(TextView(this).apply {
                        text = "\u21ba Reset Reveal"
                        textSize = 11f
                        setTextColor(textColor())
                        background = actionBtnBg()
                        gravity = Gravity.CENTER
                        layoutParams = LinearLayout.LayoutParams(0, dp(36), 1f)
                        setOnClickListener {
                            covertManager.resetRevealSession()
                            Toast.makeText(this@CustomKeyboardService, "Covert Reveal reset! Ready to type.", Toast.LENGTH_SHORT).show()
                            render()
                        }
                    })
                    panel.addView(revealButtonsRow)
                } else {
                    // Letter Reveal Position Wheel / Stepper
                    val posLabels = listOf(
                        0 to "1st Letter",
                        1 to "2nd Letter",
                        2 to "3rd Letter",
                        -1 to "Last Letter"
                    )
                    panel.addView(buildPositionSelectorWheel(
                        currentPos = covertManager.revealLetterPosition,
                        options = posLabels,
                        label = "Secret Reveal Letter Position",
                        subtitle = "Which character embeds the secret word on line 2"
                    ) { newPos ->
                        covertManager.revealLetterPosition = newPos
                        render()
                    })

                    panel.addView(buildSubEffectToggleRow(
                        title = "Send to Inject API",
                        subtitle = "Transmit secret word upon capture to webhook",
                        isChecked = covertManager.covertSendToInject
                    ) {
                        covertManager.covertSendToInject = it
                        render()
                    })

                    panel.addView(buildSubEffectToggleRow(
                        title = "Local Push Notification",
                        subtitle = "Show captured secret word in status bar",
                        isChecked = covertManager.covertLocalNotification
                    ) {
                        covertManager.covertLocalNotification = it
                        render()
                    })

                    panel.addView(buildSubEffectToggleRow(
                        title = "Stealth Haptic Feedback",
                        subtitle = "Subtle vibration confirmation on secret capture",
                        isChecked = covertManager.stealthHapticFeedback
                    ) {
                        covertManager.stealthHapticFeedback = it
                        render()
                    })
                }
            }

            "typo" -> {
                panel.addView(TextView(this).apply {
                    text = "The spectator types a word blind. Every keystroke records the key their " +
                        "finger really hit and prints a neighbour of it instead, so the field shows " +
                        "nonsense while the real word is kept. Backspacing the word away is the " +
                        "trigger: the recorded word is corrected for the keys they genuinely " +
                        "missed, then sent out."
                    setTextColor(textColor())
                    alpha = 0.75f
                    textSize = 11.5f
                    setPadding(0, 0, 0, dp(6))
                })

                panel.addView(buildOptionChipsRow(
                    label = "Shortest Word That Fires",
                    options = listOf("2" to "2+ chars", "3" to "3+", "4" to "4+", "5" to "5+"),
                    selectedKey = covertManager.typoMinLength.toString()
                ) { newMin ->
                    covertManager.typoMinLength = newMin.toIntOrNull() ?: 2
                    render()
                })

                panel.addView(buildOptionChipsRow(
                    label = "Characters Left Correct",
                    options = listOf("0" to "None", "1" to "1", "2" to "2", "3" to "3"),
                    selectedKey = covertManager.typoCorrectPrefix.toString()
                ) { newPrefix ->
                    covertManager.typoCorrectPrefix = newPrefix.toIntOrNull() ?: 2
                    render()
                })

                panel.addView(buildSubEffectToggleRow(
                    title = "Send to Inject API",
                    subtitle = "Post the corrected word to the webhook",
                    isChecked = covertManager.typoSendToInject
                ) {
                    covertManager.typoSendToInject = it
                    render()
                })

                panel.addView(buildSubEffectToggleRow(
                    title = "Local Push Notification",
                    subtitle = "Show the corrected word in a notification",
                    isChecked = covertManager.typoLocalNotification
                ) {
                    covertManager.typoLocalNotification = it
                    render()
                })
            }

            "delete_peek" -> {
                panel.addView(TextView(this).apply {
                    text = "Captures and exposes text deleted by the spectator using backspace."
                    setTextColor(textColor())
                    alpha = 0.75f
                    textSize = 11.5f
                    setPadding(0, 0, 0, dp(6))
                })

                panel.addView(buildSubEffectToggleRow(
                    title = "Send to Inject API",
                    subtitle = "Forward deleted characters/words to webhook",
                    isChecked = covertManager.deletePeekSendToInject
                ) {
                    covertManager.deletePeekSendToInject = it
                    render()
                })

                panel.addView(buildSubEffectToggleRow(
                    title = "Local Push Notification",
                    subtitle = "Display deleted text peek in notification",
                    isChecked = covertManager.deletePeekLocalNotification
                ) {
                    covertManager.deletePeekLocalNotification = it
                    render()
                })
            }

            "replace" -> {
                // Replacement Target Scope Chips (Placeholder Tag vs Current Line)
                panel.addView(buildOptionChipsRow(
                    label = "Replacement Target Scope",
                    options = listOf(
                        "tag" to "\uD83C\uDFF7\ufe0f Placeholder / All",
                        "cursor_line" to "\uD83C\uDFAF Current Line"
                    ),
                    selectedKey = if (covertManager.replaceCurrentLine) "cursor_line" else "tag"
                ) { newScope ->
                    covertManager.replaceCurrentLine = (newScope == "cursor_line")
                    render()
                })

                panel.addView(buildOptionChipsRow(
                    label = "Value Source",
                    options = listOf("api" to "\uD83C\uDF10 Remote API", "custom" to "\u270d\ufe0f Custom Text"),
                    selectedKey = covertManager.replaceSourceMode
                ) { newSrc ->
                    covertManager.replaceSourceMode = newSrc
                    render()
                })

                panel.addView(TextView(this).apply {
                    val preview = covertManager.getEffectiveReplacementValue()
                    val targetDesc = if (covertManager.replaceCurrentLine) "Target: Full Current Cursor Line" else "Placeholder: ${covertManager.replacePlaceholder}"
                    text = "$targetDesc\nEffective Value: \"$preview\""
                    setTextColor(textColor())
                    textSize = 11.5f
                    setPadding(0, dp(2), 0, dp(4))
                })
            }
        }

        return panel
    }

    /**
     * Interactive Line Number Selector and Wheel Stepper with quick selection chips.
     */
    private fun buildLineSelectorWheel(
        currentLine: Int,
        maxLines: Int = 10,
        label: String,
        subtitle: String,
        onLineSelected: (Int) -> Unit
    ): View {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(6))
        }

        val titleView = TextView(this).apply {
            text = label
            setTextColor(textColor())
            setTypeface(Typeface.DEFAULT_BOLD)
            textSize = 12f
        }
        val subView = TextView(this).apply {
            text = subtitle
            setTextColor(textColor())
            alpha = 0.65f
            textSize = 10.5f
            setPadding(0, 0, 0, dp(4))
        }
        container.addView(titleView)
        container.addView(subView)

        // Wheel Stepper Row: [ \u25c0 ]  [ Line 3 ]  [ \u25b6 ]
        val stepperRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(2), 0, dp(4))
        }

        // Decrement button
        val decBtn = TextView(this).apply {
            text = "\u25c0"
            textSize = 13f
            setTextColor(if (currentLine > 1) textColor() else Color.GRAY)
            gravity = Gravity.CENTER
            val size = dp(34)
            layoutParams = LinearLayout.LayoutParams(size, size)
            val btnBg = GradientDrawable().apply {
                setColor(specialKeyColor())
                cornerRadius = dp(17).toFloat()
                setStroke(dp(1), if (isDarkMode()) Color.parseColor("#3C4043") else Color.parseColor("#DADCE0"))
            }
            background = btnBg
            if (currentLine > 1) {
                applyKeyTouchBehavior(this, pressHighlightColor(), null, 17) {
                    onLineSelected(currentLine - 1)
                }
            }
        }

        // Center wheel indicator
        val centerBadge = TextView(this).apply {
            text = "Line $currentLine"
            textSize = 14f
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            val bg = GradientDrawable().apply {
                setColor(accentColor())
                cornerRadius = dp(17).toFloat()
            }
            background = bg
            layoutParams = LinearLayout.LayoutParams(0, dp(34), 1f).apply {
                setMargins(dp(8), 0, dp(8), 0)
            }
        }

        // Increment button
        val incBtn = TextView(this).apply {
            text = "\u25b6"
            textSize = 13f
            setTextColor(if (currentLine < maxLines) textColor() else Color.GRAY)
            gravity = Gravity.CENTER
            val size = dp(34)
            layoutParams = LinearLayout.LayoutParams(size, size)
            val btnBg = GradientDrawable().apply {
                setColor(specialKeyColor())
                cornerRadius = dp(17).toFloat()
                setStroke(dp(1), if (isDarkMode()) Color.parseColor("#3C4043") else Color.parseColor("#DADCE0"))
            }
            background = btnBg
            if (currentLine < maxLines) {
                applyKeyTouchBehavior(this, pressHighlightColor(), null, 17) {
                    onLineSelected(currentLine + 1)
                }
            }
        }

        stepperRow.addView(decBtn)
        stepperRow.addView(centerBadge)
        stepperRow.addView(incBtn)
        container.addView(stepperRow)

        // Quick line selector horizontal scroll chips: [Line 1] [Line 2] [Line 3] ...
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(2))
        }

        for (i in 1..maxLines) {
            val isSelected = i == currentLine
            val chip = TextView(this).apply {
                text = "Line $i"
                textSize = 11f
                setTypeface(if (isSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT)
                setTextColor(if (isSelected) Color.WHITE else textColor())
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(4), dp(8), dp(4))
                val chipBg = GradientDrawable().apply {
                    setColor(if (isSelected) accentColor() else specialKeyColor())
                    cornerRadius = dp(12).toFloat()
                    if (!isSelected) {
                        setStroke(dp(1), if (isDarkMode()) Color.parseColor("#3C4043") else Color.parseColor("#DADCE0"))
                    }
                }
                background = chipBg
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(dp(2), 0, dp(2), 0)
                }
                setOnClickListener {
                    onLineSelected(i)
                }
            }
            chipRow.addView(chip)
        }
        scroll.addView(chipRow)
        container.addView(scroll)

        return container
    }

    /**
     * Stepper wheel for reveal character positions (0, 1, 2, -1).
     */
    private fun buildPositionSelectorWheel(
        currentPos: Int,
        options: List<Pair<Int, String>>,
        label: String,
        subtitle: String,
        onSelect: (Int) -> Unit
    ): View {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(6))
        }

        val titleView = TextView(this).apply {
            text = label
            setTextColor(textColor())
            setTypeface(Typeface.DEFAULT_BOLD)
            textSize = 12f
        }
        val subView = TextView(this).apply {
            text = subtitle
            setTextColor(textColor())
            alpha = 0.65f
            textSize = 10.5f
            setPadding(0, 0, 0, dp(4))
        }
        container.addView(titleView)
        container.addView(subView)

        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(2), 0, dp(2))
        }

        options.forEach { (posValue, posLabel) ->
            val isSelected = currentPos == posValue
            val chip = TextView(this).apply {
                text = posLabel
                textSize = 11f
                setTypeface(if (isSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT)
                setTextColor(if (isSelected) Color.WHITE else textColor())
                gravity = Gravity.CENTER
                setPadding(dp(6), dp(4), dp(6), dp(4))
                val chipBg = GradientDrawable().apply {
                    setColor(if (isSelected) accentColor() else specialKeyColor())
                    cornerRadius = dp(12).toFloat()
                    if (!isSelected) {
                        setStroke(dp(1), if (isDarkMode()) Color.parseColor("#3C4043") else Color.parseColor("#DADCE0"))
                    }
                }
                background = chipBg
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(2), 0, dp(2), 0)
                }
                setOnClickListener {
                    onSelect(posValue)
                }
            }
            chipRow.addView(chip)
        }
        container.addView(chipRow)

        return container
    }

    /**
     * Reusable toggle row with title, description, and interactive switch.
     */
    private fun buildSubEffectToggleRow(
        title: String,
        subtitle: String,
        isChecked: Boolean,
        onToggle: (Boolean) -> Unit
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5), 0, dp(5))
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val tvTitle = TextView(this).apply {
            text = title
            setTextColor(textColor())
            setTypeface(Typeface.DEFAULT_BOLD)
            textSize = 12.5f
        }
        val tvSub = TextView(this).apply {
            text = subtitle
            setTextColor(textColor())
            alpha = 0.65f
            textSize = 10.5f
        }
        textCol.addView(tvTitle)
        textCol.addView(tvSub)

        val switchView = createCustomSwitchView(isChecked) {
            onToggle(!isChecked)
        }

        row.addView(textCol)
        row.addView(switchView)

        row.setOnClickListener {
            onToggle(!isChecked)
        }

        return row
    }

    /**
     * Custom styled pill toggle switch with smooth active indicator.
     */
    private fun createCustomSwitchView(isChecked: Boolean, onClick: (Boolean) -> Unit): View {
        val track = FrameLayout(this).apply {
            val w = dp(42)
            val h = dp(24)
            layoutParams = LinearLayout.LayoutParams(w, h).apply {
                marginStart = dp(6)
            }
            val bg = GradientDrawable().apply {
                if (isChecked) {
                    setColor(Color.parseColor("#00E676")) // Neon emerald active
                } else {
                    setColor(if (isDarkMode()) Color.parseColor("#455A64") else Color.parseColor("#B0BEC5"))
                }
                cornerRadius = dp(12).toFloat()
            }
            background = bg
        }

        val thumb = View(this).apply {
            val thumbSize = dp(18)
            val bg = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
            background = bg
            val params = FrameLayout.LayoutParams(thumbSize, thumbSize).apply {
                gravity = if (isChecked) (Gravity.END or Gravity.CENTER_VERTICAL) else (Gravity.START or Gravity.CENTER_VERTICAL)
                if (isChecked) marginEnd = dp(3) else marginStart = dp(3)
            }
            layoutParams = params
        }

        track.addView(thumb)
        track.setOnClickListener {
            onClick(!isChecked)
        }
        return track
    }

    /**
     * Segmented option chips row.
     */
    private fun buildOptionChipsRow(
        label: String,
        options: List<Pair<String, String>>,
        selectedKey: String,
        onSelect: (String) -> Unit
    ): View {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }

        val titleView = TextView(this).apply {
            text = label
            setTextColor(textColor())
            setTypeface(Typeface.DEFAULT_BOLD)
            textSize = 12f
            setPadding(0, 0, 0, dp(3))
        }
        container.addView(titleView)

        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        options.forEach { (key, optTitle) ->
            val isSelected = key == selectedKey
            val chip = TextView(this).apply {
                text = optTitle
                textSize = 11f
                setTypeface(if (isSelected) Typeface.DEFAULT_BOLD else Typeface.DEFAULT)
                setTextColor(if (isSelected) Color.WHITE else textColor())
                gravity = Gravity.CENTER
                setPadding(dp(8), dp(4), dp(8), dp(4))
                val chipBg = GradientDrawable().apply {
                    setColor(if (isSelected) accentColor() else specialKeyColor())
                    cornerRadius = dp(12).toFloat()
                    if (!isSelected) {
                        setStroke(dp(1), if (isDarkMode()) Color.parseColor("#3C4043") else Color.parseColor("#DADCE0"))
                    }
                }
                background = chipBg
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(2), 0, dp(2), 0)
                }
                setOnClickListener {
                    onSelect(key)
                }
            }
            chipRow.addView(chip)
        }
        container.addView(chipRow)

        return container
    }

    /**
     * Helper to construct a toggle button with sharper icon and a vivid active/inactive indicator light for the clipboard bar.
     */
    private fun createEffectIconButton(
        iconRes: Int,
        title: String,
        isActive: Boolean,
        isSelectedTab: Boolean,
        onToggle: () -> Unit
    ): View {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, dp(50), 1f).apply {
                setMargins(dp(2), dp(1), dp(2), dp(1))
            }
            val bg = GradientDrawable().apply {
                if (isActive) {
                    setColor(if (isDarkMode()) Color.parseColor("#1B382B") else Color.parseColor("#E8F5E9"))
                    val strokeColor = if (isSelectedTab) accentColor() else (if (isDarkMode()) Color.parseColor("#00E676") else Color.parseColor("#2E7D32"))
                    setStroke(dp(2), strokeColor)
                } else {
                    setColor(if (isSelectedTab) (if (isDarkMode()) Color.parseColor("#32363A") else Color.parseColor("#E8EAED")) else (if (isDarkMode()) Color.parseColor("#25282B") else Color.parseColor("#F1F3F4")))
                    val strokeColor = if (isSelectedTab) accentColor() else (if (isDarkMode()) Color.parseColor("#3C4043") else Color.parseColor("#DADCE0"))
                    setStroke(if (isSelectedTab) dp(2) else dp(1), strokeColor)
                }
                cornerRadius = dp(8).toFloat()
            }
            background = bg
        }

        val icon = ImageView(this).apply {
            setImageResource(iconRes)
            setColorFilter(if (isActive) (if (isDarkMode()) Color.WHITE else Color.parseColor("#1B5E20")) else (if (isDarkMode()) Color.parseColor("#90A4AE") else Color.parseColor("#5F6368")))
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
        }

        val indicator = View(this).apply {
            val dot = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                if (isActive) {
                    setColor(Color.parseColor("#00E676")) // Vivid neon emerald green
                    setStroke(dp(2), Color.parseColor("#B9F6CA")) // Bright luminous glow ring
                } else {
                    setColor(if (isDarkMode()) Color.parseColor("#455A64") else Color.parseColor("#B0BEC5")) // Clear visible standby
                    setStroke(dp(1), if (isDarkMode()) Color.parseColor("#607D8B") else Color.parseColor("#90A4AE"))
                }
            }
            background = dot
            val dotSize = dp(8)
            layoutParams = LinearLayout.LayoutParams(dotSize, dotSize).apply {
                topMargin = dp(4)
            }
        }

        container.addView(icon)
        container.addView(indicator)

        applyKeyTouchBehavior(container, pressHighlightColor(), null, KEY_RADIUS_DP) {
            onToggle()
        }

        return container
    }

    // ---------- key rows ----------

    private fun buildRow(keys: List<String>, applyShift: Boolean = false, isEmoji: Boolean = false, isLetterRow: Boolean = false): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getRowHeightDp()))
            clipChildren = false
            clipToPadding = false
        }
        val fontSize = when {
            isEmoji -> getEmojiFontSize()
            isLetterRow -> getLetterFontSize()
            else -> getSymbolFontSize()
        }
        keys.forEach { k ->
            val display = if (applyShift && (shiftOn || capsLock)) k.uppercase() else k
            row.addView(makeKey(display, weight = 1f, fontSize = fontSize) {
                when {
                    isEmoji -> currentInputConnection?.commitText(display, 1)
                    isLetterRow -> commitLetter(display)
                    else -> commitSymbol(display)
                }
            })
        }
        return row
    }

    private fun buildEnglishLetterRow0(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getRowHeightDp()))
            clipChildren = false
            clipToPadding = false
        }
        val keys = KeyboardLayoutData.englishRows[0]
        val hints = KeyboardLayoutData.englishHints[0]
        keys.forEachIndexed { index, k ->
            val display = if (shiftOn || capsLock) k.uppercase() else k
            val hint = hints.getOrNull(index)
            row.addView(
                makeKey(
                    label = display,
                    weight = 1f,
                    fontSize = getLetterFontSize(),
                    hint = hint,
                    onLongClick = hint?.let { h -> { commitSymbol(h) } },
                    gridX = index.toFloat(),
                    gridY = 0f,
                    onTapWithTouchPoint = { tp -> commitLetter(display, tp) }
                ) {
                    commitLetter(display)
                }
            )
        }
        return row
    }

    private fun buildEnglishLetterRow1(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getRowHeightDp()))
            clipChildren = false
            clipToPadding = false
        }
        row.addView(spacer(0.5f))
        val keys = KeyboardLayoutData.englishRows[1]
        val hints = KeyboardLayoutData.englishHints[1]
        keys.forEachIndexed { index, k ->
            val display = if (shiftOn || capsLock) k.uppercase() else k
            val hint = hints.getOrNull(index)
            row.addView(
                makeKey(
                    label = display,
                    weight = 1f,
                    fontSize = getLetterFontSize(),
                    hint = hint,
                    onLongClick = hint?.let { h -> { commitSymbol(h) } },
                    gridX = index + 0.5f,
                    gridY = 1f,
                    onTapWithTouchPoint = { tp -> commitLetter(display, tp) }
                ) {
                    commitLetter(display)
                }
            )
        }
        row.addView(spacer(0.5f))
        return row
    }

    private fun buildEnglishLetterRow2WithShiftAndBackspace(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getRowHeightDp()))
            clipChildren = false
            clipToPadding = false
        }
        row.addView(makeShiftKey(weight = 1.5f))
        val keys = KeyboardLayoutData.englishRows[2]
        val hints = KeyboardLayoutData.englishHints[2]
        keys.forEachIndexed { index, k ->
            val display = if (shiftOn || capsLock) k.uppercase() else k
            val hint = hints.getOrNull(index)
            row.addView(
                makeKey(
                    label = display,
                    weight = 1f,
                    fontSize = getLetterFontSize(),
                    hint = hint,
                    onLongClick = hint?.let { h -> { commitSymbol(h) } },
                    gridX = index + 1.5f,
                    gridY = 2f,
                    onTapWithTouchPoint = { tp -> commitLetter(display, tp) }
                ) {
                    commitLetter(display)
                }
            )
        }
        // Swipe left on backspace to delete more than one character at a time.
        row.addView(makeBackspaceKey(weight = 1.5f))
        return row
    }

    private fun buildArabicNumberRow(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getRowHeightDp()))
            clipChildren = false
            clipToPadding = false
        }
        KeyboardLayoutData.arabicNumberRow.forEach { num ->
            row.addView(makeKey(num, weight = 1f, fontSize = getLetterFontSize(label = num)) {
                commitSymbol(num)
            })
        }
        return row
    }

    private fun buildArabicLetterRow(rowIndex: Int): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getRowHeightDp()))
            clipChildren = false
            clipToPadding = false
        }
        val keys = KeyboardLayoutData.arabicRows[rowIndex]
        val hints = KeyboardLayoutData.arabicHints[rowIndex]
        keys.forEachIndexed { index, letter ->
            val hint = hints.getOrNull(index)
            row.addView(
                makeKey(
                    label = letter,
                    weight = 1f,
                    fontSize = getLetterFontSize(label = letter),
                    hint = hint,
                    onLongClick = hint?.let { h -> { commitSymbol(h) } },
                    gridX = index.toFloat(),
                    gridY = rowIndex.toFloat(),
                    onTapWithTouchPoint = { tp -> commitLetter(letter, tp) }
                ) {
                    commitLetter(letter)
                }
            )
        }
        return row
    }

    private fun buildArabicLetterRow2WithBackspace(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getRowHeightDp()))
            clipChildren = false
            clipToPadding = false
        }
        val keys = KeyboardLayoutData.arabicRows[2]
        val hints = KeyboardLayoutData.arabicHints[2]
        keys.forEachIndexed { index, letter ->
            val hint = hints.getOrNull(index)
            row.addView(
                makeKey(
                    label = letter,
                    weight = 1f,
                    fontSize = getLetterFontSize(label = letter),
                    hint = hint,
                    onLongClick = hint?.let { h -> { commitSymbol(h) } },
                    gridX = index.toFloat(),
                    gridY = 2f,
                    onTapWithTouchPoint = { tp -> commitLetter(letter, tp) }
                ) {
                    commitLetter(letter)
                }
            )
        }
        // 11th key in row 3 is Backspace with weight 1f to complete the 11-column grid
        row.addView(makeBackspaceKey(weight = 1f))
        return row
    }

    private fun getSymbolsRowHeightDp(): Int {
        return (getRowHeightDp() * 5) / 4
    }

    private fun makeNumpadToggleKey(weight: Float = 1f): View {
        val radius = SPECIAL_RADIUS_DP
        val resting = keyBackground(specialKeyColor(), radius, showStroke = true)
        val numpadFontSize = when (prefs.getString("key_font_size", "normal")) {
            "small" -> 9.5f
            "large" -> 12f
            "extra_large" -> 13.5f
            else -> 10.5f
        }
        return TextView(this).apply {
            text = "1 2\n3 4"
            gravity = Gravity.CENTER
            setTextColor(textColor())
            setTypeface(getKeyTypeface())
            textSize = numpadFontSize
            includeFontPadding = false
            setLineSpacing(0f, 0.82f)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
            background = resting
            applyKeyTouchBehavior(this, pressHighlightColor(), resting, radius) {
                switchMode(Mode.NUMBERS)
            }
        }
    }

    private fun makePunctuationSpecialKey(
        label: String,
        weight: Float = 1f,
        fontSize: Float = getSymbolFontSize(),
        onClick: () -> Unit
    ): TextView {
        val radius = SPECIAL_RADIUS_DP
        val resting = keyBackground(specialKeyColor(), radius, showStroke = true)
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(textColor())
            setTypeface(getKeyTypeface())
            textSize = fontSize
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
            background = resting
            applyKeyTouchBehavior(this, pressHighlightColor(), resting, radius) { onClick() }
        }
    }

    private fun buildSymbolsRow0(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getSymbolsRowHeightDp()))
            clipChildren = false
            clipToPadding = false
        }
        val keys = if (symbolsPage == 1) KeyboardLayoutData.symbolsPage1Row0 else KeyboardLayoutData.symbolsPage2Row0
        keys.forEach { rawKey ->
            row.addView(makeKey(rawKey, weight = 1f, fontSize = getSymbolFontSize()) {
                if (symbolsPage == 1) commitLetter(rawKey) else commitSymbol(rawKey)
            })
        }
        return row
    }

    private fun buildSymbolsRow1(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getSymbolsRowHeightDp()))
            clipChildren = false
            clipToPadding = false
        }
        val keys = if (symbolsPage == 1) KeyboardLayoutData.symbolsPage1Row1 else KeyboardLayoutData.symbolsPage2Row1
        keys.forEach { rawKey ->
            row.addView(makeKey(rawKey, weight = 1f, fontSize = getSymbolFontSize()) {
                commitSymbol(rawKey)
            })
        }
        return row
    }

    private fun buildSymbolsRow2(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getSymbolsRowHeightDp()))
            clipChildren = false
            clipToPadding = false
        }
        val toggleLabel = if (symbolsPage == 1) "=\\<" else (if (currentLang == Lang.AR) "\u061f123" else "?123")
        row.addView(makeSpecialKey(toggleLabel, weight = 1.5f) {
            toggleSymbolsPage()
        })

        val keys = if (symbolsPage == 1) KeyboardLayoutData.symbolsPage1Row2 else KeyboardLayoutData.symbolsPage2Row2
        keys.forEach { rawKey ->
            val k = if (rawKey == "?" && currentLang == Lang.AR) "\u061f" else rawKey
            row.addView(makeKey(k, weight = 1f, fontSize = getSymbolFontSize()) {
                commitSymbol(k)
            })
        }

        row.addView(makeBackspaceKey(weight = 1.5f))
        return row
    }

    private fun buildSymbolsBottomRow(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getSymbolsRowHeightDp()))
            clipChildren = false
            clipToPadding = false
        }
        // 1. ABC Key
        row.addView(make123Key("ABC", weight = 1.4f) {
            switchMode(Mode.LETTERS)
        })

        // 2. Comma on Page 1, Less-than "<" on Page 2
        if (symbolsPage == 1) {
            val commaSymbol = if (currentLang == Lang.AR) "\u060c" else ","
            row.addView(makePunctuationSpecialKey(commaSymbol, weight = 1f) {
                commitPunctuationOrSpace(commaSymbol)
            })
        } else {
            row.addView(makePunctuationSpecialKey("<", weight = 1f) {
                commitSymbol("<")
            })
        }

        // 3. 1 2 / 3 4 Numpad Key
        row.addView(makeNumpadToggleKey(weight = 1f))

        // 4. Space bar
        val spaceLabel = if (currentLang == Lang.EN) "English" else "\u0627\u0644\u0639\u0631\u0628\u064a\u0629"
        row.addView(makeSpaceKey(spaceLabel, weight = 4.2f))

        // 5. Period "." on Page 1, Greater-than ">" on Page 2
        if (symbolsPage == 1) {
            row.addView(makePunctuationSpecialKey(".", weight = 1f) {
                commitPunctuationOrSpace(".")
            })
        } else {
            row.addView(makePunctuationSpecialKey(">", weight = 1f) {
                commitSymbol(">")
            })
        }

        // 6. Enter / Search Key
        row.addView(makeEnterKey(weight = 1.4f))
        return row
    }

    private fun buildEmojiPanel(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        // 1. Category Bar
        val catBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(38))
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        KeyboardLayoutData.emojiCategoryIcons.forEach { (icon, catName) ->
            val isSelected = (catName == currentEmojiCategory)
            val tabBg = if (isSelected) keyBackground(accentColor(), KEY_RADIUS_DP) else keyBackground(specialKeyColor(), KEY_RADIUS_DP)
            val tv = TextView(this).apply {
                text = icon
                textSize = 18f
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    setMargins(dp(1), 0, dp(1), 0)
                }
                background = tabBg
                applyKeyTouchBehavior(this, pressHighlightColor(), tabBg, KEY_RADIUS_DP) {
                    currentEmojiCategory = catName
                    render()
                }
            }
            catBar.addView(tv)
        }
        panel.addView(catBar)

        // 2. All emojis in selected category
        val emojis = KeyboardLayoutData.emojiCategoryData[currentEmojiCategory]
            ?: KeyboardLayoutData.emojiCategoryData["Smileys"]
            ?: emptyList()

        val row1 = mutableListOf<String>()
        val row2 = mutableListOf<String>()
        val row3 = mutableListOf<String>()
        for (i in emojis.indices) {
            when (i % 3) {
                0 -> row1.add(emojis[i])
                1 -> row2.add(emojis[i])
                2 -> row3.add(emojis[i])
            }
        }

        val emojiContent = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val r1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(getRowHeightDp()))
        }
        row1.forEach { em -> r1.addView(makeEmojiKey(em)) }
        emojiContent.addView(r1)

        val r2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(getRowHeightDp()))
        }
        row2.forEach { em -> r2.addView(makeEmojiKey(em)) }
        emojiContent.addView(r2)

        val r3 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(getRowHeightDp()))
        }
        row3.forEach { em -> r3.addView(makeEmojiKey(em)) }
        emojiContent.addView(r3)

        val scrollView = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addView(emojiContent)
        }
        panel.addView(scrollView)

        return panel
    }

    private fun makeEmojiKey(emoji: String): TextView {
        val resting = keyBackground(keyColor(), KEY_RADIUS_DP)
        return TextView(this).apply {
            text = emoji
            textSize = getEmojiFontSize()
            gravity = Gravity.CENTER
            val size = dp(getRowHeightDp() - 6)
            layoutParams = LinearLayout.LayoutParams(size, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                setMargins(dp(2), dp(2), dp(2), dp(2))
            }
            background = resting
            applyKeyTouchBehavior(this, pressHighlightColor(), resting, KEY_RADIUS_DP) {
                currentInputConnection?.commitText(emoji, 1)
            }
        }
    }

    private fun buildBottomRow(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getRowHeightDp()))
            clipChildren = false
            clipToPadding = false
        }
        val expressive = isPixelExpressiveLayout()
        val altW = if (expressive) 1.35f else 1.5f
        val sideW = if (expressive) 0.95f else 1f
        val enterW = if (expressive) 1.4f else 1.5f

        if (currentLang == Lang.AR && currentMode == Mode.LETTERS) {
            val arSpaceW = if (expressive) 5.4f else 5f
            row.addView(make123Key("\u061f\u0663\u0662\u0661", weight = altW) { switchMode(Mode.SYMBOLS) })
            row.addView(makeArabicCommaEmojiKey(weight = sideW))
            row.addView(makeGlobeKey(weight = sideW) { switchLanguage() })
            row.addView(makeSpaceKey("\u0627\u0644\u0639\u0631\u0628\u064a\u0629", weight = arSpaceW))
            row.addView(makeArabicPeriodTashkeelKey(weight = sideW))
            row.addView(makeEnterKey(weight = enterW))
            return row
        }

        when (currentMode) {
            Mode.EMOJI -> {
                row.addView(make123Key("ABC", weight = altW) { switchMode(Mode.LETTERS) })
            }
            else -> {
                val altLabel = if (currentLang == Lang.AR) "\u061f123" else "?123"
                row.addView(make123Key(altLabel, weight = altW) { switchMode(Mode.SYMBOLS) })
                row.addView(makeCommaEmojiKey(weight = sideW))
            }
        }

        row.addView(makeGlobeKey(weight = sideW) { switchLanguage() })

        val spaceLabel = if (currentLang == Lang.EN) "English" else "\u0627\u0644\u0639\u0631\u0628\u064a\u0629"
        val spaceW = if (expressive) 4.4f else 4f
        // Swipe left/right on the space bar to move the cursor through existing text.
        row.addView(makeSpaceKey(spaceLabel, weight = spaceW))

        row.addView(makeSpecialKey(".", weight = sideW) { commitPunctuationOrSpace(".") })
        row.addView(makeEnterKey(weight = enterW))

        return row
    }

    // ---------- dedicated numbers page (matching Gboard screenshot) ----------

    /**
     * Numbers page, laid out like the reference pad Amr sent on 17 Dec 2026:
     *
     *     +  | 1  2  3  %
     *     -  | 4  5  6  return
     *     *  | 7  8  9  backspace
     *     /  |
     *     ABC   ,   !?#   0   =   .   (search)
     *
     * The four operators live in one rail as tall as the three number rows, stacked inside it with
     * a hairline down its right edge, exactly as the reference shows. Column widths follow the
     * reference: three digit columns, then a narrower action column.
     *
     * Only this page changes. Every other page and every magic effect keeps its own layout.
     */
    private fun buildNumbersView(): View {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        val rowH = getRowHeightDp()
        val upperBlock = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(rowH * 3))
        }
        upperBlock.addView(buildMathOperatorRail())

        val rightLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.MATCH_PARENT,
                NUM_DIGIT_WEIGHT * 3f + NUM_ACTION_WEIGHT
            )
        }

        // Row 1: 1 2 3 %
        val r1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(rowH))
        }
        r1.addView(makeNumberKey("1", weight = NUM_DIGIT_WEIGHT) { commitLetter("1") })
        r1.addView(makeNumberKey("2", weight = NUM_DIGIT_WEIGHT) { commitLetter("2") })
        r1.addView(makeNumberKey("3", weight = NUM_DIGIT_WEIGHT) { commitLetter("3") })
        r1.addView(makeNumberSpecialKey("%", weight = NUM_ACTION_WEIGHT) { commitSymbol("%") })
        rightLayout.addView(r1)

        // Row 2: 4 5 6 return
        val r2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(rowH))
        }
        r2.addView(makeNumberKey("4", weight = NUM_DIGIT_WEIGHT) { commitLetter("4") })
        r2.addView(makeNumberKey("5", weight = NUM_DIGIT_WEIGHT) { commitLetter("5") })
        r2.addView(makeNumberKey("6", weight = NUM_DIGIT_WEIGHT) { commitLetter("6") })
        r2.addView(makeNumberGlyphKey(GlyphIconView.Glyph.RETURN, NUM_ACTION_WEIGHT) { handleEnter() })
        rightLayout.addView(r2)

        // Row 3: 7 8 9 backspace
        val r3 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(rowH))
        }
        r3.addView(makeNumberKey("7", weight = NUM_DIGIT_WEIGHT) { commitLetter("7") })
        r3.addView(makeNumberKey("8", weight = NUM_DIGIT_WEIGHT) { commitLetter("8") })
        r3.addView(makeNumberKey("9", weight = NUM_DIGIT_WEIGHT) { commitLetter("9") })
        r3.addView(makeBackspaceKey(weight = NUM_ACTION_WEIGHT))
        rightLayout.addView(r3)

        upperBlock.addView(rightLayout)
        container.addView(upperBlock)

        // Bottom row: ABC , !?# 0 = . and the round search key. The left group ends where the
        // rail plus the first digit column ends and the zero takes the second digit column, so it
        // lines up with 2 5 8; the equals, the full stop and the search key fill the rest.
        val r4 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(rowH))
        }
        val bottomLeft = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                0,
                ViewGroup.LayoutParams.MATCH_PARENT,
                NUM_RAIL_WEIGHT + NUM_DIGIT_WEIGHT
            )
        }
        bottomLeft.addView(makeSpecialKey("ABC", weight = NUM_BOTTOM_ABC_WEIGHT) { switchMode(Mode.LETTERS) })
        bottomLeft.addView(makeSpecialKey(",", weight = NUM_BOTTOM_COMMA_WEIGHT) { commitPunctuationOrSpace(",") })
        val symbolToggleLabel = if (currentLang == Lang.AR) "!\u061f#" else "!?#"
        bottomLeft.addView(makeSpecialKey(symbolToggleLabel, weight = NUM_BOTTOM_SYMBOLS_WEIGHT) { switchMode(Mode.SYMBOLS) })
        r4.addView(bottomLeft)
        val zeroKey = makeNumberKey("0", weight = NUM_DIGIT_WEIGHT) { commitLetter("0") }
        r4.addView(zeroKey)
        r4.addView(makeSpecialKey("=", weight = NUM_BOTTOM_EQUALS_WEIGHT) { commitSymbol("=") })
        r4.addView(makeSpecialKey(".", weight = NUM_BOTTOM_DOT_WEIGHT) { commitPunctuationOrSpace(".") })
        r4.addView(buildSearchKey())
        alignBottomRowToGrid(bottomLeft, zeroKey, upperBlock, r1)

        container.addView(r4)
        return container
    }

    /**
     * The operator rail: one key as tall as the three number rows, with + - * / stacked inside it
     * and a hairline down its right edge, matching the reference pad.
     */
    private fun buildMathOperatorRail(): View {
        val rail = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, NUM_RAIL_WEIGHT)
            background = keyBackground(specialKeyColor(), SPECIAL_RADIUS_DP, showStroke = true)
        }

        val opsLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        }
        listOf("+", "-", "*", "/").forEach { op ->
            val tv = TextView(this).apply {
                text = op
                gravity = Gravity.CENTER
                setTextColor(textColor())
                setTypeface(getKeyTypeface())
                textSize = getSpecialKeyFontSize()
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
                applyKeyTouchBehavior(this, pressHighlightColor(), null, SPECIAL_RADIUS_DP) {
                    commitSymbol(op)
                }
            }
            opsLayout.addView(tv)
        }

        val hairline = View(this).apply {
            background = GradientDrawable().apply {
                setColor(if (isDarkMode()) Color.parseColor("#5A5D60") else Color.parseColor("#BDC1C6"))
                cornerRadius = dp(1).toFloat()
            }
            layoutParams = FrameLayout.LayoutParams(dp(1), ViewGroup.LayoutParams.MATCH_PARENT).apply {
                gravity = Gravity.END
                marginEnd = dp(4)
                topMargin = dp(8)
                bottomMargin = dp(8)
            }
        }

        rail.addView(opsLayout)
        rail.addView(hairline)
        return rail
    }

    private fun makeNumberKey(label: String, weight: Float, onClick: () -> Unit): TextView {
        val resting = keyBackground(keyColor(), KEY_RADIUS_DP, showStroke = true)
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(textColor())
            setTypeface(getKeyTypeface())
            textSize = getLetterFontSize() + 3f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
            background = resting
            applyKeyTouchBehavior(this, pressHighlightColor(), resting, KEY_RADIUS_DP) { onClick() }
        }
    }

    private fun makeNumberSpecialKey(label: String, weight: Float, onClick: () -> Unit): TextView {
        val radius = SPECIAL_RADIUS_DP
        val resting = keyBackground(specialKeyColor(), radius, showStroke = true)
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(textColor())
            setTypeface(getKeyTypeface())
            textSize = 21f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
            background = resting
            applyKeyTouchBehavior(this, pressHighlightColor(), resting, radius) { onClick() }
        }
    }

    /** A key showing a drawn glyph (return, backspace, search) rather than a character. */
    private fun makeNumberGlyphKey(glyph: GlyphIconView.Glyph, weight: Float, onClick: () -> Unit): View {
        val resting = keyBackground(specialKeyColor(), SPECIAL_RADIUS_DP, showStroke = true)
        val container = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
            background = resting
        }
        container.addView(GlyphIconView(this, glyph).apply {
            iconColor = textColor()
            layoutParams = FrameLayout.LayoutParams(dp(ICON_GLYPH_DP), dp(ICON_GLYPH_DP), Gravity.CENTER)
        })
        applyKeyTouchBehavior(container, pressHighlightColor(), resting, SPECIAL_RADIUS_DP) { onClick() }
        return container
    }

    /**
     * Round search key at the end of the numbers page, in the accent colour, as in the reference.
     * It performs the editor's search action, falling back to a hardware Enter when the field has
     * no search action of its own.
     */
    private fun buildSearchKey(): View {
        val rowH = getRowHeightDp()
        // A true circle, inset like every other key so it sits in the same visual band.
        val size = (rowH - KEY_INSET_V_DP * 2).coerceAtLeast(24)
        val radius = size / 2
        val resting = keyBackground(accentColor(), radius)
        val container = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(rowH), ViewGroup.LayoutParams.MATCH_PARENT)
        }
        val circle = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(size), dp(size), Gravity.CENTER)
            background = resting
        }
        circle.addView(GlyphIconView(this, GlyphIconView.Glyph.SEARCH).apply {
            iconColor = enterIconColor()
            layoutParams = FrameLayout.LayoutParams(dp(ICON_GLYPH_DP), dp(ICON_GLYPH_DP), Gravity.CENTER)
        })
        applyKeyTouchBehavior(circle, pressHighlightColor(), resting, radius) { triggerSearchFromNumbersPage() }
        container.addView(circle)
        return container
    }

    private fun triggerSearchFromNumbersPage() {
        val ic = currentInputConnection ?: return
        val info = currentInputEditorInfo
        val rawAction = info?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE
        val action = when {
            info?.actionId != null && info.actionId != 0 -> info.actionId
            rawAction == EditorInfo.IME_ACTION_SEARCH || rawAction == EditorInfo.IME_ACTION_GO -> rawAction
            else -> EditorInfo.IME_ACTION_SEARCH
        }
        val performed = ic.performEditorAction(action)
        if (!performed) sendHardwareEnter(ic)
    }

    /**
     * Lines the bottom row up with the grid above it: the left group ends where the rail plus the
     * first digit column ends, and the zero key takes the second digit column exactly. It runs
     * again on every layout of the upper block, so a width change or a keyboard-height change
     * stays aligned.
     */
    private fun alignBottomRowToGrid(
        leftGroup: View,
        zeroKey: View,
        upperBlock: ViewGroup,
        digitRow: ViewGroup
    ) {
        upperBlock.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val railW = upperBlock.getChildAt(0)?.width ?: 0
            val digitW = digitRow.getChildAt(0)?.width ?: 0
            if (railW > 0 && digitW > 0) {
                val leftLp = leftGroup.layoutParams as? LinearLayout.LayoutParams
                if (leftLp != null && leftLp.width != railW + digitW) {
                    leftLp.width = railW + digitW
                    leftLp.weight = 0f
                    leftGroup.layoutParams = leftLp
                }
                val zeroLp = zeroKey.layoutParams as? LinearLayout.LayoutParams
                if (zeroLp != null && zeroLp.width != digitW) {
                    zeroLp.width = digitW
                    zeroLp.weight = 0f
                    zeroKey.layoutParams = zeroLp
                }
            }
        }
    }

    private fun spacer(weight: Float): View {
        return View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
        }
    }

    // ---------- key factories ----------

    /**
     * Specialized ?123 / ABC key with covert magic trigger.
     * When covert typing is active, button color changes to match the Enter button (accentColor / enterIconColor).
     * Long-press (400ms) arms/disarms covert mode.
     */
    private fun make123Key(label: String, weight: Float, onClick: () -> Unit): View {
        // The 123 key is the armed indicator Amr watches: it keeps its accent styling for
        // covert typing and now lights for Typo too, so the space-bar toggle has exactly the
        // confirmation it always had.
        val isCovert = covertManager.isCovertActive || covertManager.isTypoEnabled
        val keyBgColor = if (isCovert) accentColor() else specialKeyColor()
        val textCl = if (isCovert) enterIconColor() else textColor()
        val radius = SPECIAL_RADIUS_DP
        val resting = keyBackground(keyBgColor, radius, showStroke = showKeyBorders())
        val pressedBg = keyBackground(pressHighlightColor(), radius)

        val tv = TextView(this).apply {
            text = label
            textDirection = View.TEXT_DIRECTION_LTR
            gravity = Gravity.CENTER
            setTextColor(textCl)
            setTypeface(getKeyTypeface())
            textSize = getSpecialKeyFontSize()
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
            background = resting
            isClickable = true
            isHapticFeedbackEnabled = true
        }

        var isLongPressed = false
        val longPressHandler = Handler(Looper.getMainLooper())
        val longPressRunnable = Runnable {
            isLongPressed = true
            covertManager.toggleCovert()
            tv.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
            render()
        }

        tv.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    isLongPressed = false
                    longPressHandler.postDelayed(longPressRunnable, 400)
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
                    v.background = pressedBg
                    v.animate().scaleX(1.15f).scaleY(1.15f).setDuration(45).start()
                    true
                }
                MotionEvent.ACTION_UP -> {
                    longPressHandler.removeCallbacks(longPressRunnable)
                    v.background = resting
                    v.animate().scaleX(1f).scaleY(1f).setDuration(80).start()
                    if (!isLongPressed) {
                        onClick()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    longPressHandler.removeCallbacks(longPressRunnable)
                    v.background = resting
                    v.animate().scaleX(1f).scaleY(1f).setDuration(80).start()
                    true
                }
                else -> false
            }
        }
        return tv
    }

    private fun makeKey(
        label: String,
        weight: Float,
        fontSize: Float = 20f,
        hint: String? = null,
        onLongClick: (() -> Unit)? = null,
        gridX: Float? = null,
        gridY: Float? = null,
        onTapWithTouchPoint: ((SpatialDecoder.TouchPoint?) -> Unit)? = null,
        onClick: () -> Unit
    ): View {
        val resting = keyBackground(keyColor(), KEY_RADIUS_DP, showStroke = true)
        val lookupKey = if (label.length == 1) label.lowercase() else label
        val rawVariations = KeyboardLayoutData.characterVariations[label] ?: KeyboardLayoutData.characterVariations[lookupKey]
        val twoRowSplit = KeyboardLayoutData.twoRowVariations[label] ?: KeyboardLayoutData.twoRowVariations[lookupKey]

        val isShiftActive = shiftOn || capsLock
        val variations: List<String> = when {
            twoRowSplit != null -> {
                val combined = twoRowSplit.first + twoRowSplit.second
                val list = if (hint != null && !combined.contains(hint)) combined + hint else combined
                val withBase = if (!list.contains(label)) listOf(label) + list else list
                if (isShiftActive) withBase.map { if (it.length == 1 && Character.isLetter(it[0])) it.uppercase() else it } else withBase
            }
            rawVariations != null -> {
                val list = if (hint != null && !rawVariations.contains(hint)) rawVariations + hint else rawVariations
                val withBase = if (!list.contains(label)) listOf(label) + list else list
                if (isShiftActive) withBase.map { if (it.length == 1 && Character.isLetter(it[0])) it.uppercase() else it } else withBase
            }
            hint != null -> listOf(label, hint)
            else -> listOf(label)
        }

        val defaultSelected: String? = when {
            twoRowSplit != null -> {
                val candidate = twoRowSplit.first.getOrNull(1) ?: twoRowSplit.first.firstOrNull()
                if (candidate != null && isShiftActive && candidate.length == 1 && Character.isLetter(candidate[0])) candidate.uppercase() else candidate
            }
            variations.size > 1 -> {
                variations.firstOrNull { it != label && it != lookupKey && it != hint } ?: hint ?: variations.firstOrNull()
            }
            else -> label
        }

        val isArabic = currentLang == Lang.AR
        val effectiveFontSize = computeEffectiveKeyFontSize(label, fontSize, isArabic, weight)

        val container = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
            background = resting
            clipChildren = false
            clipToPadding = false
            layoutDirection = View.LAYOUT_DIRECTION_LTR
        }

        val tvMain = TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(textColor())
            setTypeface(getKeyTypeface())
            textSize = effectiveFontSize
            includeFontPadding = isArabic
            setPadding(dp(2), 0, dp(2), 0)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
            // Baseline letters (\u0637, \u0643, \u0641, \u062b, \u0627, \u0629, \u0638, \u062f, etc.) have no descenders; keep them centered without colliding into hints.
            // Descender letters (\u0636, \u0635, \u064a, \u0631, \u0632, \u0648, \u0649, \u0634, \u0633, \u0642, \u062c, \u062d, \u062e, \u0639, \u063a, \u0645, \u0646, \u0644, etc.) keep optical balance.
            val raiseDp = if (isArabic) {
                if (label in baselineArabicLetters) {
                    if (prefs.getString("key_font_size", "normal") == "extra_large") 0.5f else 0f
                } else if (label in wideArabicLetters) {
                    when (prefs.getString("key_font_size", "normal")) {
                        "extra_large" -> 1.5f
                        "large" -> 1.2f
                        else -> 0.8f
                    }
                } else {
                    when (prefs.getString("key_font_size", "normal")) {
                        "extra_large" -> 2.0f
                        "large" -> 1.4f
                        else -> 1f
                    }
                }
            } else if (hint != null) {
                when (prefs.getString("key_font_size", "normal")) {
                    "extra_large" -> 2f
                    "large" -> 1.2f
                    else -> 0.8f
                }
            } else {
                0f
            }
            if (raiseDp != 0f) {
                translationY = -dpF(raiseDp)
            }
        }
        container.addView(tvMain)

        if (hint != null && showKeyHints()) {
            val tvHint = TextView(this).apply {
                text = hint
                setTextColor(textColor())
                alpha = 0.55f
                textSize = getHintFontSize(isArabic)
                setTypeface(Typeface.DEFAULT)
                includeFontPadding = false
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.RIGHT
                ).apply {
                    topMargin = dp(KEY_INSET_V_DP + if (isArabic) 2 else 1)
                    rightMargin = dp(getKeyInsetHDp() + 3)
                }
                // Underscore "_" is drawn at the bottom baseline of its font box; raise it into the top-right corner
                if (hint == "_") {
                    translationY = -dpF(5f)
                }
            }
            container.addView(tvHint)
        }

        val effectiveLongClick: (() -> Unit)? = onLongClick ?: if (hint != null) {
            { commitSymbol(hint) }
        } else null

        val relCallback: ((Float, Float) -> Unit)? = if (gridX != null && gridY != null && onTapWithTouchPoint != null) {
            { relX, relY ->
                val ch = label.firstOrNull()?.lowercaseChar() ?: ' '
                onTapWithTouchPoint(SpatialDecoder.TouchPoint(ch, gridX + relX, gridY + relY))
            }
        } else null
        applyKeyTouchBehavior(
            container,
            pressHighlightColor(),
            resting,
            KEY_RADIUS_DP,
            popupLabel = label,
            popupHint = hint,
            variations = variations,
            defaultSelected = defaultSelected,
            twoRowSplit = twoRowSplit,
            onLongClick = effectiveLongClick,
            onTapWithRelativeOffset = relCallback
        ) { onClick() }

        return container
    }

    private fun makeSpecialKey(
        label: String,
        weight: Float,
        textHighlighted: Boolean = false,
        onClick: () -> Unit
    ): TextView {
        val radius = SPECIAL_RADIUS_DP
        val resting = keyBackground(specialKeyColor(), radius, showStroke = true)
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(if (textHighlighted) accentColor() else textColor())
            setTypeface(getKeyTypeface())
            textSize = getSpecialKeyFontSize()
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
            background = resting
            applyKeyTouchBehavior(this, pressHighlightColor(), resting, radius) { onClick() }
        }
    }

    private fun makeCommaEmojiKey(weight: Float): View {
        val radius = SPECIAL_RADIUS_DP
        val resting = keyBackground(specialKeyColor(), radius, showStroke = true)
        val container = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
            background = resting
            isClickable = true
            isHapticFeedbackEnabled = true
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }

        val ivEmoji = ImageView(this).apply {
            setImageResource(R.drawable.ic_emoji_toolbar)
            setColorFilter(textColor())
            val emojiSize = dp(14)
            layoutParams = LinearLayout.LayoutParams(emojiSize, emojiSize).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(2)
                bottomMargin = dp(0)
            }
            translationY = dpF(2.5f)
        }
        content.addView(ivEmoji)

        val tvComma = TextView(this).apply {
            text = ","
            gravity = Gravity.CENTER_HORIZONTAL
            setTextColor(textColor())
            setTypeface(getKeyTypeface())
            textSize = 19f
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = -dp(2)
            }
        }
        content.addView(tvComma)

        container.addView(content)

        applyKeyTouchBehavior(
            container,
            pressHighlightColor(),
            resting,
            radius,
            onLongClick = {
                switchMode(Mode.EMOJI)
            }
        ) {
            commitPunctuationOrSpace(",")
        }

        return container
    }

    private fun makeGlobeKey(weight: Float, onClick: () -> Unit): View {
        val radius = SPECIAL_RADIUS_DP
        val resting = keyBackground(specialKeyColor(), radius, showStroke = true)
        val container = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
            background = resting
        }
        val iv = ImageView(this).apply {
            setImageResource(R.drawable.ic_globe)
            setColorFilter(textColor())
            layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
        }
        container.addView(iv)
        applyKeyTouchBehavior(container, pressHighlightColor(), resting, radius) { onClick() }
        return container
    }

    private fun makeArabicCommaEmojiKey(weight: Float): View {
        val radius = SPECIAL_RADIUS_DP
        val resting = keyBackground(specialKeyColor(), radius, showStroke = true)
        val container = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
            background = resting
            isClickable = true
            isHapticFeedbackEnabled = true
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        }

        val ivEmoji = ImageView(this).apply {
            setImageResource(R.drawable.ic_emoji_toolbar)
            setColorFilter(textColor())
            val emojiSize = dp(14)
            layoutParams = LinearLayout.LayoutParams(emojiSize, emojiSize).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(1)
            }
        }
        content.addView(ivEmoji)

        val tvComma = TextView(this).apply {
            text = "\u060c"
            gravity = Gravity.CENTER_HORIZONTAL
            setTextColor(textColor())
            setTypeface(getKeyTypeface())
            textSize = 19f
            includeFontPadding = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = -dp(1)
            }
        }
        content.addView(tvComma)

        container.addView(content)

        applyKeyTouchBehavior(
            container,
            pressHighlightColor(),
            resting,
            radius,
            onLongClick = {
                switchMode(Mode.EMOJI)
            }
        ) {
            commitPunctuationOrSpace("\u060c")
        }
        return container
    }

    private fun makeArabicPeriodTashkeelKey(weight: Float): View {
        val radius = SPECIAL_RADIUS_DP
        val resting = keyBackground(specialKeyColor(), radius, showStroke = true)
        val container = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
            background = resting
        }
        val showHints = showKeyHints()
        val tvPeriod = TextView(this).apply {
            text = "."
            gravity = Gravity.CENTER
            setTextColor(textColor())
            setTypeface(getKeyTypeface())
            textSize = 21f
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ).apply {
                if (showHints) topMargin = dp(2)
            }
        }
        container.addView(tvPeriod)

        if (showHints) {
            val tvTashkeel = TextView(this).apply {
                text = "\u25cc\u064b"
                gravity = Gravity.CENTER_HORIZONTAL
                setTextColor(textColor())
                alpha = 0.65f
                textSize = 10f
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.CENTER_HORIZONTAL
                ).apply {
                    topMargin = dp(KEY_INSET_V_DP + 2)
                }
            }
            container.addView(tvTashkeel)
        }

        val dotVariations = listOf("\u064e", "\u064f", "\u0650", "\u064b", "\u064c", "\u064d", "\u0651", "\u0652", "\u0640", ".")
        val dotTwoRow = Pair(listOf("\u064e", "\u064f", "\u0650", "\u064b", "\u064c"), listOf("\u064d", "\u0651", "\u0652", "\u0640", "."))

        applyKeyTouchBehavior(
            container,
            pressHighlightColor(),
            resting,
            radius,
            popupLabel = ".",
            popupHint = "\u25cc\u064b",
            variations = dotVariations,
            defaultSelected = "\u064e",
            twoRowSplit = dotTwoRow,
            onLongClick = null
        ) {
            commitPunctuationOrSpace(".")
        }
        return container
    }

    private fun showTashkeelPopup(anchorView: View) {
        if (anchorView.windowToken == null) return
        val marks = listOf(
            "\u064e", "\u064f", "\u0650", "\u064b", "\u064c", "\u064d", "\u0651", "\u0652", "\u0640"
        )
        val popupLayout = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = keyBackground(specialKeyColor(), KEY_RADIUS_DP)
            setPadding(dp(4), dp(4), dp(4), dp(4))
            elevation = dp(8).toFloat()
        }
        var popupWindow: PopupWindow? = null
        marks.forEach { mark ->
            val markBtn = TextView(this).apply {
                text = "\u0640$mark"
                textSize = 20f
                setTextColor(textColor())
                gravity = Gravity.CENTER
                val size = dp(36)
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    setMargins(dp(2), dp(2), dp(2), dp(2))
                }
                background = keyBackground(keyColor(), KEY_RADIUS_DP)
                isClickable = true
                setOnClickListener {
                    currentInputConnection?.commitText(mark, 1)
                    popupWindow?.dismiss()
                }
            }
            popupLayout.addView(markBtn)
        }
        try {
            popupWindow = PopupWindow(
                popupLayout,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                true
            ).apply {
                isOutsideTouchable = true
                showAsDropDown(anchorView, -dp(140), -dp(70) - anchorView.height)
            }
        } catch (_: Exception) {
        }
    }

    internal enum class EnterActionType {
        NEWLINE,
        SEARCH,
        SEND,
        GO,
        NEXT,
        PREVIOUS,
        DONE
    }

    /**
     * Determines the exact enter action and visual glyph based on the typing field (EditorInfo).
     * In normal mode, the enter button acts ONLY based on the typing field:
     * - Search bar -> Searches (magnifying glass)
     * - Note-taking area / multi-line text -> Newline (return arrow)
     * - Chat / messaging -> Sends (send paper airplane)
     * - Browser URL bar -> Go (forward arrow)
     * - Form next field -> Next (next arrow)
     * - Form done field -> Done (checkmark)
     */
    /**
     * The action the enter key shows and performs. Covert typing can override the field while it is
     * armed; otherwise the field's own declaration decides, and [EnterKeyPolicy] fills in the rest.
     * Every decision is kept for the diagnostic and logged once per new field.
     */
    private fun getEnterActionType(editorInfo: EditorInfo? = null): EnterActionType {
        val info = editorInfo ?: currentActiveEditorInfo ?: currentInputEditorInfo ?: return EnterActionType.NEWLINE

        // If covert typing mode is actively on, handle any covert overrides for single-line inputs
        if (covertManager.isCovertActive) {
            when (covertManager.enterKeyBehavior) {
                "newline_only" ->
                    return recordEnterKeyDecision(info, EnterActionType.NEWLINE, "covert: newline only")
                "search_only" ->
                    return recordEnterKeyDecision(info, EnterActionType.SEARCH, "covert: search only")
                "auto_effect" -> {
                    val requiresMultiLineEffect = covertManager.isCovertActive ||
                            covertManager.isMathEnabled ||
                            (covertManager.isTextPeekEnabled && (covertManager.textPeekMode == "line" || covertManager.textPeekMode == "cursor_line" || covertManager.textPeekMode == "last_word"))
                    if (requiresMultiLineEffect) {
                        return recordEnterKeyDecision(info, EnterActionType.NEWLINE, "covert: auto effect")
                    } else if (covertManager.isTextReplaceEnabled) {
                        return recordEnterKeyDecision(info, EnterActionType.SEARCH, "covert: auto effect, text replace")
                    }
                }
                // "auto_field" proceeds to the field's own action below
            }
        }

        val decision = EnterKeyPolicy.decide(
            imeOptions = info.imeOptions,
            inputType = info.inputType,
            actionId = info.actionId,
            hintText = (info.hintText ?: "").toString(),
            actionLabel = (info.actionLabel ?: "").toString(),
            fieldName = info.fieldName ?: "",
            privateImeOptions = info.privateImeOptions ?: "",
            packageName = info.packageName ?: ""
        )
        return recordEnterKeyDecision(info, decision.action, decision.rule)
    }

    /**
     * Keeps the enter key's decision for the diagnostic and logs it once per new field, so what a
     * field declared and which rule fired can be read back without guessing. Long-pressing the
     * enter key shows the same line on screen.
     */
    private fun recordEnterKeyDecision(info: EditorInfo, action: EnterActionType, rule: String): EnterActionType {
        val line = buildString {
            append("Enter key: ").append(action.name).append(" (").append(rule).append(")")
            append(" | package=").append(info.packageName ?: "-")
            append(" | inputType=0x").append(Integer.toHexString(info.inputType))
            append(" | imeOptions=0x").append(Integer.toHexString(info.imeOptions))
            append(" | actionId=").append(info.actionId)
            append(" | hint=").append((info.hintText ?: "").toString().ifEmpty { "-" })
            append(" | field=").append(info.fieldName ?: "-")
        }
        lastEnterKeyDiagnostic = line
        if (line != lastLoggedEnterKeyDiagnostic) {
            lastLoggedEnterKeyDiagnostic = line
            android.util.Log.i("KeystarEnterKey", line)
        }
        return action
    }

    private fun getGlyphForActionType(actionType: EnterActionType): GlyphIconView.Glyph {
        return when (actionType) {
            EnterActionType.SEARCH -> GlyphIconView.Glyph.SEARCH
            EnterActionType.SEND -> GlyphIconView.Glyph.SEND
            EnterActionType.GO -> GlyphIconView.Glyph.GO
            EnterActionType.NEXT -> GlyphIconView.Glyph.NEXT
            EnterActionType.PREVIOUS -> GlyphIconView.Glyph.PREVIOUS
            EnterActionType.DONE -> GlyphIconView.Glyph.DONE
            EnterActionType.NEWLINE -> GlyphIconView.Glyph.RETURN
        }
    }

    private fun refreshEnterKey(info: EditorInfo? = null) {
        val actionType = getEnterActionType(info)
        val glyph = getGlyphForActionType(actionType)
        val icon = activeEnterKeyIcon
        if (icon != null) {
            val isRtl = (currentLang == Lang.AR)
            val color = enterIconColor()
            if (icon.glyph != glyph || icon.isRtl != isRtl || icon.iconColor != color) {
                icon.glyph = glyph
                icon.iconColor = color
                icon.isRtl = isRtl
                icon.invalidate()
            }
        } else if (::rootContainer.isInitialized && rootContainer.childCount > 0) {
            render()
        }
    }

    /** Filled, pill-shaped enter/send key drawn with a hand-built glyph (no bitmap assets)
     *  and a Material-You-aware accent color, so it reads as part of the same design
     *  language as the rest of the keyboard instead of a plain text character. */
    private fun makeEnterKey(weight: Float): View {
        val resting = keyBackground(accentColor(), PILL_RADIUS_DP)
        val container = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
            background = resting
        }
        val actionType = getEnterActionType(currentActiveEditorInfo ?: currentInputEditorInfo)
        val glyph = getGlyphForActionType(actionType)
        val icon = GlyphIconView(this, glyph).apply {
            iconColor = enterIconColor()
            isRtl = currentLang == Lang.AR
            layoutParams = FrameLayout.LayoutParams(dp(ICON_GLYPH_DP), dp(ICON_GLYPH_DP), Gravity.CENTER)
        }
        activeEnterKeyIcon = icon
        container.addView(icon)
        applyKeyTouchBehavior(
            container,
            pressHighlightColor(),
            resting,
            PILL_RADIUS_DP,
            onLongClick = {
                // Why this key looks the way it does: what the field declared, and the rule that won.
                val text = lastEnterKeyDiagnostic.ifEmpty { "Enter key: no field seen yet" }
                Toast.makeText(this, text, Toast.LENGTH_LONG).show()
            }
        ) { handleEnter() }
        return container
    }

    /** Shift/caps-lock key drawn with a hand-built arrow glyph so it's crisp and sized to
     *  match the other icon keys (a plain unicode \u21e7 character renders tiny in most fonts). */
    private fun makeShiftKey(weight: Float): View {
        val active = shiftOn || capsLock
        val bgColor = if (active) accentTintColor() else specialKeyColor()
        val radius = SPECIAL_RADIUS_DP
        val resting = keyBackground(bgColor, radius, showStroke = !active)
        val container = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
            background = resting
        }
        val icon = GlyphIconView(this, GlyphIconView.Glyph.SHIFT).apply {
            iconColor = if (active) shiftActiveIconColor() else textColor()
            locked = capsLock
            isActive = active
            layoutParams = FrameLayout.LayoutParams(dp(ICON_GLYPH_DP), dp(ICON_GLYPH_DP), Gravity.CENTER)
        }
        container.addView(icon)
        applyKeyTouchBehavior(container, pressHighlightColor(), resting, radius) { onShiftTapped() }
        return container
    }

    /** Backspace key: a normal tap deletes one character, holding continuously deletes (auto-repeat),
     *  and dragging left performs swipe-to-delete with live word-by-word highlight in the text field. */
    private fun makeBackspaceKey(weight: Float): View {
        val radius = SPECIAL_RADIUS_DP
        val resting = keyBackground(specialKeyColor(), radius, showStroke = true)
        val pressedBg = keyBackground(pressHighlightColor(), radius)
        val container = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
            background = resting
            isClickable = true
            isHapticFeedbackEnabled = true
        }
        val icon = GlyphIconView(this, GlyphIconView.Glyph.BACKSPACE).apply {
            iconColor = textColor()
            isRtl = currentLang == Lang.AR
            layoutParams = FrameLayout.LayoutParams(dp(ICON_GLYPH_DP), dp(ICON_GLYPH_DP), Gravity.CENTER)
        }
        container.addView(icon)

        val repeatHandler = Handler(Looper.getMainLooper())
        var down = false
        var startX = 0f
        var isSwiping = false
        var repeatCount = 0
        var wordsSelectedCount = 0
        var initialCursorPos = 0
        var initialTextBefore = ""
        val wordOffsets = mutableListOf<Int>()
        val stepPx = dp(24)

        lateinit var repeatRunnable: Runnable
        repeatRunnable = Runnable {
            if (down && !isSwiping) {
                repeatCount++
                deleteChar()
                container.performHapticFeedback(
                    HapticFeedbackConstants.KEYBOARD_TAP,
                    HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING
                )
                // Accelerate deletion speed smoothly as user continues holding
                val nextDelay = if (repeatCount > 15) 30L else if (repeatCount > 5) 45L else 60L
                repeatHandler.postDelayed(repeatRunnable, nextDelay)
            }
        }

        container.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    down = true
                    startX = event.rawX
                    isSwiping = false
                    repeatCount = 0
                    wordsSelectedCount = 0
                    wordOffsets.clear()

                    val ic = currentInputConnection
                    val et = ic?.getExtractedText(ExtractedTextRequest(), 0)
                    initialCursorPos = if (et != null && et.selectionEnd >= 0) {
                        et.selectionEnd
                    } else if (currentSelEnd > 0) {
                        currentSelEnd
                    } else {
                        ic?.getTextBeforeCursor(3000, 0)?.length ?: 0
                    }
                    initialTextBefore = ic?.getTextBeforeCursor(3000, 0)?.toString() ?: ""

                    // Precompute word boundaries backwards from end of initialTextBefore
                    var i = initialTextBefore.length
                    while (i > 0) {
                        while (i > 0 && initialTextBefore[i - 1].isWhitespace()) {
                            i--
                        }
                        if (i == 0) break
                        while (i > 0 && !initialTextBefore[i - 1].isWhitespace()) {
                            i--
                        }
                        var wordStart = i
                        while (wordStart > 0 && initialTextBefore[wordStart - 1] == ' ') {
                            wordStart--
                            break
                        }
                        val charCount = initialTextBefore.length - wordStart
                        wordOffsets.add(charCount)
                        i = wordStart
                    }

                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
                    v.background = pressedBg
                    v.animate().scaleX(1.12f).scaleY(1.12f).setDuration(45).start()

                    // Schedule repeat if user holds down the delete button (380ms initial delay)
                    repeatHandler.removeCallbacks(repeatRunnable)
                    repeatHandler.postDelayed(repeatRunnable, 380L)
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (down) {
                        val draggedLeft = startX - event.rawX
                        val ic = currentInputConnection
                        // If user swipes left, cancel auto-repeat and switch to live highlight swipe-to-delete
                        if (draggedLeft > dp(14)) {
                            if (!isSwiping) {
                                isSwiping = true
                                repeatHandler.removeCallbacks(repeatRunnable)
                            }
                            val targetCount = ((draggedLeft - dp(14)) / stepPx).toInt() + 1
                            val clamped = if (wordOffsets.isNotEmpty()) {
                                targetCount.coerceIn(1, wordOffsets.size)
                            } else {
                                targetCount.coerceAtLeast(1)
                            }
                            if (clamped != wordsSelectedCount) {
                                wordsSelectedCount = clamped
                                val charsToSelect = if (wordOffsets.isNotEmpty()) {
                                    wordOffsets[clamped - 1]
                                } else {
                                    clamped
                                }
                                val selStart = (initialCursorPos - charsToSelect).coerceAtLeast(0)
                                val selEnd = initialCursorPos
                                ic?.setSelection(selStart, selEnd)
                                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
                            }
                        } else if (isSwiping && draggedLeft <= dp(8)) {
                            // User slid back to the right to cancel swipe deletion
                            if (wordsSelectedCount > 0) {
                                wordsSelectedCount = 0
                                ic?.setSelection(initialCursorPos, initialCursorPos)
                                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
                            }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    down = false
                    repeatHandler.removeCallbacks(repeatRunnable)
                    v.background = resting
                    v.animate().scaleX(1f).scaleY(1f).setDuration(80).start()

                    if (isSwiping) {
                        if (wordsSelectedCount > 0) {
                            val sel = currentInputConnection?.getSelectedText(0)
                            if (!sel.isNullOrEmpty()) {
                                deleteChar()
                            } else {
                                val charsToDelete = if (wordOffsets.isNotEmpty()) {
                                    wordOffsets[(wordsSelectedCount - 1).coerceIn(0, wordOffsets.size - 1)]
                                } else {
                                    wordsSelectedCount
                                }
                                currentInputConnection?.deleteSurroundingText(charsToDelete, 0)
                                // The swipe deleted characters without going through deleteChar,
                                // so the Typo record is popped here to stay in step.
                                if (covertManager.isTypoEnabled && !isTypingInOwnApp()) {
                                    fireTypoIfCompleted(
                                        TypoEngine.onDelete(charsToDelete, covertManager.typoMinLength, typoFieldWord())
                                    )
                                }
                                clearWordBuffers()
                                val tb = currentInputConnection?.getTextBeforeCursor(4000, 0)
                                covertManager.handleBackspace(tb)
                                scheduleTopBarRefresh()
                            }
                            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
                        } else {
                            currentInputConnection?.setSelection(initialCursorPos, initialCursorPos)
                        }
                        isSwiping = false
                        wordsSelectedCount = 0
                    } else {
                        // Normal tap: if auto-repeat hasn't fired yet, delete 1 char
                        if (repeatCount == 0) {
                            deleteChar()
                        }
                    }
                    true
                }
                else -> false
            }
        }
        return container
    }

    /** True only if a DPAD key sent from the space bar will move the caret inside the current
     *  field. Otherwise the host app treats it as focus navigation (arrow past the first/last
     *  line or the start/end of the text) and highlights / scrolls to other items on the page. */
    private fun canSpaceBarMove(keyCode: Int): Boolean {
        val ic = currentInputConnection ?: return false
        val horizontal = keyCode == KeyEvent.KEYCODE_DPAD_LEFT || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
        val before1 = ic.getTextBeforeCursor(1, 0)
        val after1 = ic.getTextAfterCursor(1, 0)
        if (before1 == null || after1 == null) {
            // The editor doesn't expose its text, so its edges can't be detected:
            // keep sideways movement only, never up/down.
            return horizontal
        }

        if (horizontal) {
            val atStart = before1.isEmpty()
            val atEnd = after1.isEmpty()
            if (atStart && atEnd) return false      // empty field
            if (!atStart && !atEnd) return true     // caret is inside the text
            // Caret is at the very start or end. Left/Right are visual, so in right-to-left
            // (Arabic) text "forward" through the text is towards the LEFT.
            val before = ic.getTextBeforeCursor(200, 0)?.toString() ?: ""
            val after = ic.getTextAfterCursor(200, 0)?.toString() ?: ""
            val paragraph = before.substringAfterLast('\n') + after.substringBefore('\n')
            val rtl = paragraph.isNotEmpty() &&
                android.text.TextDirectionHeuristics.FIRSTSTRONG_LTR.isRtl(paragraph, 0, paragraph.length)
            val movingForward = (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) != rtl
            return if (movingForward) !atEnd else !atStart
        }

        // Up / Down: only in multi-line text fields.
        val info = currentInputEditorInfo ?: return false
        val isMultiLine = (info.inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT &&
            (info.inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0
        if (!isMultiLine) return false

        // A line break in that direction means another line definitely exists. Without one we
        // can't see soft-wrapped lines, so only move if there is more text than could fit on a
        // single screen-wide line.
        val maxCharsPerLine = (resources.displayMetrics.widthPixels / dp(3)).coerceAtLeast(40)
        return if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            val before = ic.getTextBeforeCursor(1000, 0)?.toString() ?: return false
            before.contains('\n') || before.length > maxCharsPerLine
        } else {
            val after = ic.getTextAfterCursor(1000, 0)?.toString() ?: return false
            after.contains('\n') || after.length > maxCharsPerLine
        }
    }

    /** Space key: a tap inserts a space as usual. Dragging left/right before releasing moves
     *  the text cursor through the existing text instead of inserting anything, matching the
     *  space-bar cursor gesture found on most modern keyboards. Long-press toggles Typo, which is
     *  the only effect that owns that gesture. */
    private fun makeSpaceKey(label: String, weight: Float): View {
        val radius = SPECIAL_RADIUS_DP
        val resting = keyBackground(spacebarColor(), radius, showStroke = true)
        val pressedBg = keyBackground(pressHighlightColor(), radius)
        val tv = TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(if (isPixelExpressiveLayout()) textSecondaryColor() else textColor())
            setTypeface(getKeyTypeface())
            textSize = getSpecialKeyFontSize()
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
            background = resting
            isClickable = true
            isHapticFeedbackEnabled = true
        }

        var startX = 0f
        var startY = 0f
        var lastStepX = 0f
        var lastStepY = 0f
        var isDragging = false
        var isLongPressed = false
        var isSelectionMode = false
        val longPressHandler = Handler(Looper.getMainLooper())
        val longPressRunnable = Runnable {
            if (!isDragging) {
                isLongPressed = true
                // The space-bar hold belongs to Typo alone now: covert typing no longer takes this
                // gesture, whichever way round its own space-bar setting is. A clean hold and
                // release toggles Typo (see ACTION_UP); holding on and dragging still extends the
                // selection exactly as it did before.
                isSelectionMode = true
                tv.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
            }
        }
        val stepPx = dp(14).toFloat()
        val stepYPx = dp(18).toFloat()
        val dragThreshold = dp(8).toFloat()

        fun sendDpadMovement(keyCode: Int, isSelection: Boolean): Boolean {
            // Skip the key if it would leave the text field (see canSpaceBarMove)
            if (!canSpaceBarMove(keyCode)) return false
            return try {
                val meta = if (isSelection) KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON else 0
                val now = android.os.SystemClock.uptimeMillis()
                currentInputConnection?.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, meta))
                currentInputConnection?.sendKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0, meta))
                true
            } catch (e: Exception) {
                android.util.Log.e("CustomKeyboard", "Error sending DPAD movement", e)
                false
            }
        }

        tv.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    startX = event.rawX
                    startY = event.rawY
                    lastStepX = event.rawX
                    lastStepY = event.rawY
                    isDragging = false
                    isLongPressed = false
                    isSelectionMode = false
                    longPressHandler.postDelayed(longPressRunnable, 350)
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
                    v.background = pressedBg
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    val totalDx = event.rawX - startX
                    val totalDy = event.rawY - startY
                    if (!isDragging && (kotlin.math.abs(totalDx) > dragThreshold || kotlin.math.abs(totalDy) > dragThreshold)) {
                        isDragging = true
                        longPressHandler.removeCallbacks(longPressRunnable)
                    }
                    if (isDragging) {
                        // Horizontal cursor / selection movement (Left & Right)
                        val dxSinceStep = event.rawX - lastStepX
                        if (kotlin.math.abs(dxSinceStep) >= stepPx) {
                            val steps = (dxSinceStep / stepPx).toInt()
                            val keyCode = if (steps > 0) KeyEvent.KEYCODE_DPAD_RIGHT else KeyEvent.KEYCODE_DPAD_LEFT
                            var moved = false
                            repeat(kotlin.math.abs(steps)) {
                                if (sendDpadMovement(keyCode, isSelectionMode)) moved = true
                            }
                            if (moved) {
                                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
                            }
                            lastStepX += steps * stepPx
                        }

                        // Vertical cursor / selection movement (Up & Down lines)
                        val dySinceStep = event.rawY - lastStepY
                        if (kotlin.math.abs(dySinceStep) >= stepYPx) {
                            val stepsY = (dySinceStep / stepYPx).toInt()
                            val keyCodeY = if (stepsY > 0) KeyEvent.KEYCODE_DPAD_DOWN else KeyEvent.KEYCODE_DPAD_UP
                            var movedY = false
                            repeat(kotlin.math.abs(stepsY)) {
                                if (sendDpadMovement(keyCodeY, isSelectionMode)) movedY = true
                            }
                            if (movedY) {
                                v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
                            }
                            lastStepY += stepsY * stepYPx
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    longPressHandler.removeCallbacks(longPressRunnable)
                    v.background = resting
                    v.animate().scaleX(1f).scaleY(1f).setDuration(80).start()
                    if (!isDragging && !isLongPressed) {
                        commitPunctuationOrSpace(" ")
                    } else if (isLongPressed && !isDragging) {
                        // Holding the space bar and releasing without dragging toggles Typo, always.
                        // The 123 key lights as the confirmation. Covert typing used to share this
                        // gesture; it does not any more, so the hold can never arm both effects.
                        covertManager.isTypoEnabled = !covertManager.isTypoEnabled
                        TypoEngine.reset()
                        v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
                        render()
                    } else if (wordBuffer.isNotEmpty() && isDragging) {
                        // Cursor was moved away from the word being typed - drop the in-progress
                        // suggestion buffer rather than keep suggesting against stale text.
                        clearWordBuffers()
                        scheduleTopBarRefresh()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    longPressHandler.removeCallbacks(longPressRunnable)
                    v.background = resting
                    v.animate().scaleX(1f).scaleY(1f).setDuration(80).start()
                    true
                }
                else -> false
            }
        }
        return tv
    }

    private fun roundedDrawable(
        color: Int,
        radiusDp: Int = KEY_RADIUS_DP,
        strokeColor: Int? = null
    ): GradientDrawable {
        return GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radiusDp).toFloat()
            if (strokeColor != null && color != Color.TRANSPARENT) {
                setStroke(dp(1), strokeColor)
            }
        }
    }

    /** Builds a key's visual box as an inset drawable: the View itself stays the full,
     *  edge-to-edge cell (with zero internal padding so large letters never crop against an
     *  inner border), while only the painted box is shrunk inward for the gap between keys. */
    private fun keyBackground(
        color: Int,
        radiusDp: Int = KEY_RADIUS_DP,
        insetHDp: Int = getKeyInsetHDp(),
        insetVDp: Int = KEY_INSET_V_DP,
        showStroke: Boolean = false
    ): Drawable {
        val stroke = if (showStroke && KeyboardThemeManager.shouldShowKeyStroke(getThemeMode(), showKeyBorders(), isDarkMode())) {
            currentPalette().keyStroke
        } else {
            null
        }
        return object : InsetDrawable(
            roundedDrawable(color, radiusDp, stroke),
            dp(insetHDp),
            dp(insetVDp),
            dp(insetHDp),
            dp(insetVDp)
        ) {
            override fun getPadding(padding: android.graphics.Rect): Boolean {
                padding.set(0, 0, 0, 0)
                return false
            }
        }
    }

    private fun applyKeyTouchBehavior(
        view: View,
        pressColor: Int,
        restingBackground: Drawable?,
        radiusDp: Int,
        popupLabel: String? = null,
        popupHint: String? = null,
        variations: List<String> = emptyList(),
        defaultSelected: String? = null,
        twoRowSplit: Pair<List<String>, List<String>>? = null,
        onLongClick: (() -> Unit)? = null,
        onTapWithRelativeOffset: ((Float, Float) -> Unit)? = null,
        onTap: () -> Unit
    ) {
        view.isClickable = true
        view.isHapticFeedbackEnabled = true
        // Built once per key instead of on every ACTION_DOWN; the colour cannot change
        // without the keyboard being rebuilt.
        val pressedBackground = keyBackground(pressColor, radiusDp)
        var pressed = false
        var isLongPressed = false
        var downRawX = 0f
        var downRawY = 0f
        val longPressHandler = Handler(Looper.getMainLooper())
        val longPressRunnable = Runnable {
            if (pressed) {
                isLongPressed = true
                view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
                if (variations.isNotEmpty() || twoRowSplit != null) {
                    keyPopupManager?.transitionToVariations(
                        anchor = view,
                        variations = variations,
                        defaultSelected = defaultSelected ?: popupHint ?: popupLabel,
                        twoRow = twoRowSplit,
                        initialTouchX = downRawX,
                        initialTouchY = downRawY
                    )
                } else if (popupHint != null) {
                    keyPopupManager?.transitionToVariations(
                        anchor = view,
                        variations = listOf(popupLabel ?: "", popupHint).filter { it.isNotEmpty() },
                        defaultSelected = popupHint,
                        twoRow = null,
                        initialTouchX = downRawX,
                        initialTouchY = downRawY
                    )
                } else if (popupLabel != null) {
                    keyPopupManager?.transitionToVariations(
                        anchor = view,
                        variations = listOf(popupLabel),
                        defaultSelected = popupLabel,
                        twoRow = null,
                        initialTouchX = downRawX,
                        initialTouchY = downRawY
                    )
                } else {
                    onLongClick?.invoke()
                }
            }
        }
        view.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    pressed = true
                    isLongPressed = false
                    downRawX = event.rawX
                    downRawY = event.rawY
                    val hasLongPress = variations.isNotEmpty() || twoRowSplit != null || popupHint != null || popupLabel != null || onLongClick != null
                    if (hasLongPress) {
                        longPressHandler.postDelayed(longPressRunnable, 280)
                    }
                    v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
                    v.background = pressedBackground
                    if (popupLabel != null) {
                        keyPopupManager?.showPopup(v, popupLabel, popupHint, hasAlternates = variations.size > 1 || twoRowSplit != null)
                    }
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    if (isLongPressed) {
                        keyPopupManager?.updateSelectionFromTouch(event.rawX, event.rawY)
                    } else {
                        // Allow generous drift upward toward popup without cancelling long-press
                        val dx = kotlin.math.abs(event.rawX - downRawX)
                        val dy = event.rawY - downRawY
                        val cancelThreshold = dp(60)
                        if ((dx > cancelThreshold || dy > cancelThreshold) && pressed) {
                            pressed = false
                            longPressHandler.removeCallbacks(longPressRunnable)
                            v.background = restingBackground
                            keyPopupManager?.hidePopup(immediate = true)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    longPressHandler.removeCallbacks(longPressRunnable)
                    v.background = restingBackground
                    if (pressed) {
                        pressed = false
                        if (isLongPressed) {
                            val chosen = keyPopupManager?.getSelectedVariation() ?: defaultSelected ?: popupHint ?: popupLabel
                            keyPopupManager?.hidePopup(immediate = false)
                            if (chosen != null && chosen.isNotEmpty()) {
                                if (chosen.length == 1 && Character.isLetter(chosen[0])) {
                                    commitLetter(chosen)
                                } else {
                                    commitSymbol(chosen)
                                }
                            } else {
                                onLongClick?.invoke()
                            }
                        } else {
                            keyPopupManager?.hidePopup(immediate = false)
                            if (onTapWithRelativeOffset != null) {
                                val w = v.width.coerceAtLeast(1).toFloat()
                                val h = v.height.coerceAtLeast(1).toFloat()
                                val rawRelX = ((event.x - w / 2f) / w).coerceIn(-0.6f, 0.6f)
                                val relX = if (v.layoutDirection == View.LAYOUT_DIRECTION_RTL) -rawRelX else rawRelX
                                val relY = ((event.y - h / 2f) / h).coerceIn(-0.6f, 0.6f)
                                onTapWithRelativeOffset(relX, relY)
                            } else {
                                onTap()
                            }
                        }
                    } else {
                        keyPopupManager?.hidePopup(immediate = true)
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    longPressHandler.removeCallbacks(longPressRunnable)
                    pressed = false
                    isLongPressed = false
                    v.background = restingBackground
                    keyPopupManager?.hidePopup(immediate = true)
                    true
                }
                else -> false
            }
        }
    }

    // ---------- input actions ----------

    private fun handleKeyCommit(
        originalText: String,
        isLetter: Boolean,
        touchPoint: SpatialDecoder.TouchPoint? = null
    ) {
        if (originalText.isEmpty()) return
        notifyUserTypingAction()
        try {
            // Our own settings fields type normally even while covert mode is armed.
            val typingOwnApp = isTypingInOwnApp()
            if (!typingOwnApp && TriggerManager.isDelayTriggerEnabled(this)) {
                TriggerManager.scheduleDelayTrigger(this, "Key Typed")
            }

            if (!typingOwnApp && covertManager.isCovertActive) {
                val ic = triggerInputConnection()
                val textBeforeCursor = ic?.getTextBeforeCursor(4000, 0)
                val output = covertManager.processCommit(originalText, isLetter, textBeforeCursor)
                ic?.commitText(output, 1)

                if (shiftOn && !capsLock && isLetter) {
                    shiftOn = false
                    refreshAfterShiftAutoOff()
                }
                return
            }

            // Typo (blind-type): the key the spectator really hit is recorded and a physical
            // neighbour of it is printed instead, so the field never holds the real word.
            val typoActive = isLetter && !typingOwnApp && covertManager.isTypoEnabled
            val printedText = if (typoActive) typoPrintedChar(originalText, touchPoint) else originalText
            currentInputConnection?.commitText(printedText, 1)
            if (isLetter) {
                // The buffer mirrors what the field now holds, so the suggestion bar keeps
                // working on the printed characters exactly as it would on real ones.
                wordBuffer.append(printedText.lowercase())
                if (!typoActive && originalText.length == 1) {
                    val ch = originalText[0].lowercaseChar()
                    val tp = touchPoint ?: run {
                        val center = SpatialDecoder.keyCenter(ch, currentLang == Lang.AR)
                        if (center != null) SpatialDecoder.TouchPoint(ch, center.first, center.second) else null
                    }
                    if (tp != null && touchPointBuffer.size + 1 == wordBuffer.length) {
                        touchPointBuffer.add(tp)
                    }
                }
            } else if (TypoEngine.hasWordInProgress()) {
                // A space, punctuation mark or symbol ends the Typo word. The record is dropped
                // rather than fired, so a finished word can never dispatch on a later backspace.
                TypoEngine.reset()
            }

            if (shiftOn && !capsLock && isLetter) {
                shiftOn = false
                refreshAfterShiftAutoOff()
            } else {
                scheduleTopBarRefresh()
            }
        } catch (e: Exception) {
            android.util.Log.e("CustomKeyboard", "Error in handleKeyCommit", e)
        }
    }

    private fun commitLetter(letter: String, touchPoint: SpatialDecoder.TouchPoint? = null) {
        if (letter.isEmpty()) return
        handleKeyCommit(letter, isLetter = true, touchPoint = touchPoint)
    }

    /**
     * One Typo keystroke: records the key that was really hit and returns what to print instead.
     *
     * The drift is the touch position relative to the centre of the key the finger landed on, in
     * the same key-grid units the suggestion engine scores with. The returned character is a
     * physical neighbour of that key, never the key itself, so the field can never show the
     * recorded word. Characters with no key in the current layout (symbols, numpad digits) and
     * multi-character variations are printed as typed and not recorded.
     */
    private fun typoPrintedChar(originalText: String, touchPoint: SpatialDecoder.TouchPoint?): String {
        if (originalText.length != 1) return originalText
        val intended = originalText[0]
        if (!intended.isLetter()) return originalText
        val isArabic = currentLang == Lang.AR
        var driftX = 0f
        var driftY = 0f
        if (touchPoint != null) {
            val centre = SpatialDecoder.keyCenter(intended.lowercaseChar(), isArabic)
            if (centre != null) {
                driftX = touchPoint.x - centre.first
                driftY = touchPoint.y - centre.second
            }
        }
        val decoy = TypoEngine.onKeyHit(
            intended = intended,
            driftX = driftX,
            driftY = driftY,
            isArabic = isArabic,
            angleJitter = (kotlin.random.Random.nextFloat() - 0.5f) * TYPO_ANGLE_JITTER,
            fieldWord = typoFieldWord(),
            correctPrefix = covertManager.typoCorrectPrefix
        )
        val shown = if (intended.isUpperCase() && decoy.isLetter()) decoy.uppercaseChar() else decoy
        return shown.toString()
    }

    /**
     * A boundary character ends the word being typed blind. The record is delivered here, before
     * the boundary moves the field to a new word, and it is consumed, so the delete-back-to-the-
     * baseline path cannot fire the same record a second time.
     */
    private fun fireTypoOnBoundary() {
        if (!covertManager.isTypoEnabled || isTypingInOwnApp()) return
        fireTypoIfCompleted(
            TypoEngine.onWordBoundary(covertManager.typoMinLength, typoFieldWord())
        )
    }

    /** Corrects a finished Typo word and hands it to the normal delivery paths. */
    private fun fireTypoIfCompleted(completed: TypoEngine.CompletedWord?) {
        if (completed == null) return
        val delivered = TypoEngine.correct(completed)
        if (delivered.isBlank()) return
        TriggerManager.dispatchTypoWord(delivered, this, covertManager)
    }

    /**
     * The word immediately before the cursor, as the editor currently holds it.
     *
     * Typo uses this only to check that the field still shows the characters it printed: the word
     * that gets delivered always comes from the record, never from here.
     */
    private fun typoFieldWord(ic: InputConnection? = currentInputConnection): String {
        val text = ic?.getTextBeforeCursor(96, 0)?.toString() ?: return ""
        var i = text.length
        while (i > 0 && isWordCharacter(text[i - 1])) i--
        return text.substring(i)
    }

    private fun commitSymbol(text: String) {
        if (text.isEmpty()) return
        try {
            if (text == "?" || text == "\u061f" || text == "!" || text == "." || text == ",") {
                commitPunctuationOrSpace(text)
                return
            }
            // Any other symbol ends the word too.
            fireTypoOnBoundary()
            val ctx = getActiveTypingContext()
            // While Typo is recording, the field holds printed decoys rather than real words:
            // they must never be learned into the personal dictionary or the habits table.
            val learn = !TypoEngine.hasWordInProgress()
            if (ctx.currentWord.isNotEmpty()) {
                if (learn) Dictionary.recordUsedWord(ctx.currentWord, ctx.prev1, ctx.prev2)
                lastCommittedWord = ctx.currentWord
            } else if (wordBuffer.isNotEmpty()) {
                val typed = wordBuffer.toString().trim()
                if (learn) Dictionary.recordUsedWord(typed, ctx.prev1, ctx.prev2)
                lastCommittedWord = typed
            }
            handleKeyCommit(text, isLetter = false)
            if (wordBuffer.isNotEmpty()) clearWordBuffers()
            scheduleTopBarRefresh()
        } catch (e: Exception) {
            android.util.Log.e("CustomKeyboard", "Error in commitSymbol", e)
        }
    }

    // Word boundaries no longer silently rewrite what was typed - suggestions are only ever
    // applied when the user explicitly taps a suggestion chip in the top bar.
    private fun commitPunctuationOrSpace(boundary: String) {
        if (boundary.isEmpty()) return
        try {
            // Space and punctuation end the word being typed blind, so the record is delivered
            // before the boundary moves the field on to a new word.
            fireTypoOnBoundary()
            val ctx = getActiveTypingContext()
            // Decoy characters are not words: keep them out of the dictionary while Typo records.
            val learn = !TypoEngine.hasWordInProgress()
            if (ctx.currentWord.isNotEmpty()) {
                if (learn) Dictionary.recordUsedWord(ctx.currentWord, ctx.prev1, ctx.prev2)
                lastCommittedWord = ctx.currentWord
            } else if (wordBuffer.isNotEmpty()) {
                val typed = wordBuffer.toString().trim()
                if (learn) Dictionary.recordUsedWord(typed, ctx.prev1, ctx.prev2)
                lastCommittedWord = typed
            } else {
                val textBefore = currentInputConnection?.getTextBeforeCursor(40, 0)?.toString()?.trim() ?: ""
                val p = textBefore.split(Regex("\\s+")).lastOrNull { it.isNotEmpty() } ?: ""
                if (p.isNotEmpty()) {
                    lastCommittedWord = p
                }
            }
            handleKeyCommit(boundary, isLetter = false)
            clearWordBuffers()
            scheduleTopBarRefresh()
        } catch (e: Exception) {
            android.util.Log.e("CustomKeyboard", "Error in commitPunctuationOrSpace", e)
        }
    }

    private fun deleteChar() {
        notifyUserTypingAction()
        val ic = currentInputConnection ?: return
        // Typo keeps its record in step with the field: every deleted character is popped below.
        val typoArmed = covertManager.isTypoEnabled && !isTypingInOwnApp()

        // 1. Check if there is an active selection (e.g., Select All or highlighted text)
        val selectedText = ic.getSelectedText(0)
        if (!selectedText.isNullOrEmpty()) {
            val chunk = selectedText.toString()
            DeletePeekMemory.recordDeletedChunk(chunk, this, covertManager)
            if (!isTypingInOwnApp() && covertManager.isCovertActive) {
                val textBeforeCursor = ic.getTextBeforeCursor(4000, 0)
                covertManager.handleBackspace(textBeforeCursor)
            }
            // In Android InputConnection, commitText("", 1) replaces the selection with empty text (deleting it)
            val committed = ic.commitText("", 1)
            if (!committed) {
                // Fallback: send hardware DEL key events to delete the selection
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
            }
            // A selection delete (select-all, or a backspace swipe) takes as many recorded
            // characters as it took from the field, so the record cannot drift.
            if (typoArmed) {
                fireTypoIfCompleted(
                    TypoEngine.onDelete(chunk.length, covertManager.typoMinLength, typoFieldWord(ic))
                )
            }
            clearWordBuffers()
            scheduleTopBarRefresh()
            return
        }

        // 2. Normal deletion of 1 character before the cursor
        val textBefore = ic.getTextBeforeCursor(1, 0)
        if (!textBefore.isNullOrEmpty()) {
            val charDeleted = textBefore[0]
            DeletePeekMemory.recordDeletedChar(charDeleted, this, covertManager)
        }
        if (!isTypingInOwnApp() && covertManager.isCovertActive) {
            val textBeforeCursor = ic.getTextBeforeCursor(4000, 0)
            covertManager.handleBackspace(textBeforeCursor)
        }
        val deleted = ic.deleteSurroundingText(1, 0)
        if (!deleted) {
            // Fallback: send hardware DEL key event
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DEL))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_DEL))
        }
        if (wordBuffer.isNotEmpty()) {
            wordBuffer.deleteCharAt(wordBuffer.length - 1)
            if (touchPointBuffer.size > wordBuffer.length) {
                touchPointBuffer.removeAt(touchPointBuffer.size - 1)
            }
        }
        // Only a deletion that actually removed a character pops the record, so an empty field
        // can never eat the word behind it. The field is checked against what we printed, so a
        // word the editor rewrote is dropped instead of being delivered as a fragment.
        if (typoArmed && !textBefore.isNullOrEmpty()) {
            fireTypoIfCompleted(
                TypoEngine.onDelete(1, covertManager.typoMinLength, typoFieldWord(ic))
            )
        }
        scheduleTopBarRefresh()
    }

    private fun onShiftTapped() {
        val now = System.currentTimeMillis()
        if (now - lastShiftTapTime < 300) {
            capsLock = !capsLock
            shiftOn = false
        } else {
            if (capsLock) {
                capsLock = false
                shiftOn = false
            } else {
                shiftOn = !shiftOn
            }
        }
        lastShiftTapTime = now
        render()
    }

    private fun switchLanguage() {
        currentLang = if (currentLang == Lang.EN) Lang.AR else Lang.EN
        if (currentMode != Mode.SYMBOLS && currentMode != Mode.NUMBERS) {
            currentMode = Mode.LETTERS
        }
        shiftOn = false
        capsLock = false
        clearWordBuffers()
        render()
    }

    private fun handleEnter() {
        clearWordBuffers()
        // Enter ends the word being typed blind: deliver the record before the newline lands, and
        // drop it if the field no longer shows what we printed.
        if (covertManager.isTypoEnabled && !isTypingInOwnApp()) {
            fireTypoIfCompleted(
                TypoEngine.onWordBoundary(covertManager.typoMinLength, typoFieldWord())
            )
        } else {
            TypoEngine.reset()
        }
        val textBefore = currentInputConnection?.getTextBeforeCursor(4000, 0)?.toString() ?: ""
        val textAfter = currentInputConnection?.getTextAfterCursor(1000, 0)?.toString() ?: ""
        val typingOwnApp = isTypingInOwnApp()
        if (!typingOwnApp && covertManager.isMathEnabled) {
            val payload = covertManager.extractMathPayload(textBefore)
            if (payload != null) {
                TriggerManager.queueMathPayload(payload, this, covertManager)
            }
        }
        if (!typingOwnApp && covertManager.isTextPeekEnabled) {
            val peekPayload = covertManager.extractTextPeekPayload(textBefore, textAfter)
            if (peekPayload != null) {
                TriggerManager.queueTextPeek(peekPayload, this, covertManager)
            }
        }
        if (!typingOwnApp && covertManager.isCovertActive && covertManager.capturedSecretWord.isNotEmpty()) {
            TriggerManager.queueCovertWord(covertManager.capturedSecretWord, this, covertManager)
        }

        val ic = currentInputConnection
        val info = currentInputEditorInfo
        val actionType = getEnterActionType()

        if (!typingOwnApp && TriggerManager.isEnterTriggerEnabled(this)) {
            val label = when (actionType) {
                EnterActionType.SEARCH -> "Enter / Search Key (SEARCH)"
                EnterActionType.SEND -> "Enter / Search Key (SEND)"
                EnterActionType.GO -> "Enter / Search Key (GO)"
                EnterActionType.DONE -> "Enter / Search Key (DONE)"
                EnterActionType.NEXT -> "Enter / Search Key (NEXT)"
                EnterActionType.PREVIOUS -> "Enter / Search Key (PREVIOUS)"
                else -> "Enter / Search Key (NEWLINE)"
            }
            TriggerManager.fireTrigger(label, this)
        }

        when (actionType) {
            EnterActionType.NEWLINE -> {
                val inputType = info?.inputType ?: 0
                val isMultiLineFlag = (inputType and android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0 ||
                        (inputType and android.text.InputType.TYPE_TEXT_FLAG_IME_MULTI_LINE) != 0 ||
                        (inputType and android.text.InputType.TYPE_MASK_VARIATION) == android.text.InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE ||
                        (info?.imeOptions?.and(EditorInfo.IME_FLAG_NO_ENTER_ACTION) ?: 0) != 0

                if (isMultiLineFlag) {
                    ic?.commitText("\n", 1)
                } else {
                    val rawAction = info?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE
                    if (rawAction != EditorInfo.IME_ACTION_NONE && rawAction != EditorInfo.IME_ACTION_UNSPECIFIED) {
                        val performed = ic?.performEditorAction(rawAction) ?: false
                        if (!performed) {
                            sendHardwareEnter(ic)
                        }
                    } else if (info?.actionId != null && info.actionId != 0) {
                        val performed = ic?.performEditorAction(info.actionId) ?: false
                        if (!performed) {
                            sendHardwareEnter(ic)
                        }
                    } else {
                        val performed = ic?.performEditorAction(EditorInfo.IME_ACTION_UNSPECIFIED) ?: false
                        if (!performed) {
                            sendHardwareEnter(ic)
                        }
                    }
                }
            }
            EnterActionType.SEARCH -> {
                val rawAction = info?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE
                val action = if (info?.actionId != null && info.actionId != 0) {
                    info.actionId
                } else if (rawAction == EditorInfo.IME_ACTION_SEARCH || rawAction == EditorInfo.IME_ACTION_GO) {
                    rawAction
                } else {
                    EditorInfo.IME_ACTION_SEARCH
                }
                var performed = ic?.performEditorAction(action) ?: false
                if (!performed && action != EditorInfo.IME_ACTION_SEARCH) {
                    performed = ic?.performEditorAction(EditorInfo.IME_ACTION_SEARCH) ?: false
                }
                if (!performed && action != EditorInfo.IME_ACTION_GO) {
                    performed = ic?.performEditorAction(EditorInfo.IME_ACTION_GO) ?: false
                }
                if (!performed) {
                    sendHardwareEnter(ic)
                }
            }
            EnterActionType.SEND -> {
                val action = if (info?.actionId != null && info.actionId != 0) {
                    info.actionId
                } else {
                    EditorInfo.IME_ACTION_SEND
                }
                val performed = ic?.performEditorAction(action) ?: false
                if (!performed) {
                    sendHardwareEnter(ic)
                }
            }
            EnterActionType.GO -> {
                val action = if (info?.actionId != null && info.actionId != 0) {
                    info.actionId
                } else {
                    EditorInfo.IME_ACTION_GO
                }
                val performed = ic?.performEditorAction(action) ?: false
                if (!performed) {
                    sendHardwareEnter(ic)
                }
            }
            EnterActionType.NEXT -> {
                val action = if (info?.actionId != null && info.actionId != 0) {
                    info.actionId
                } else {
                    EditorInfo.IME_ACTION_NEXT
                }
                val performed = ic?.performEditorAction(action) ?: false
                if (!performed) {
                    sendHardwareEnter(ic)
                }
            }
            EnterActionType.PREVIOUS -> {
                val action = if (info?.actionId != null && info.actionId != 0) {
                    info.actionId
                } else {
                    EditorInfo.IME_ACTION_PREVIOUS
                }
                val performed = ic?.performEditorAction(action) ?: false
                if (!performed) {
                    sendHardwareEnter(ic)
                }
            }
            EnterActionType.DONE -> {
                val action = if (info?.actionId != null && info.actionId != 0) {
                    info.actionId
                } else {
                    EditorInfo.IME_ACTION_DONE
                }
                val performed = ic?.performEditorAction(action) ?: false
                if (!performed) {
                    sendHardwareEnter(ic)
                }
            }
        }
        scheduleTopBarRefresh()
    }

    private fun sendHardwareEnter(ic: android.view.inputmethod.InputConnection?) {
        ic?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        ic?.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
    }

    /**
     * Reliably deletes text surrounding the cursor, with fallbacks for calculator apps,
     * web views, and custom input connections where deleteSurroundingText is ignored.
     */
    private fun reliableDeleteSurrounding(
        ic: android.view.inputmethod.InputConnection,
        charsBefore: Int,
        charsAfter: Int,
        isAllText: Boolean = false
    ) {
        if (charsBefore <= 0 && charsAfter <= 0 && !isAllText) return

        // 1. If text is currently selected, clear selection first
        try {
            val sel = ic.getSelectedText(0)
            if (!sel.isNullOrEmpty()) {
                ic.commitText("", 1)
            }
        } catch (_: Exception) {}

        // 2. If clearing all text (e.g. calculator display, full field replacement):
        if (isAllText) {
            try {
                ic.performContextMenuAction(android.R.id.selectAll)
                ic.commitText("", 1)
            } catch (_: Exception) {}

            try {
                ic.deleteSurroundingText(4000, 4000)
            } catch (_: Exception) {}

            try {
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CLEAR))
                ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_CLEAR))
            } catch (_: Exception) {}
            return
        }

        // 3. Partial deletion: delete ONLY the requested number of characters!
        val beforeCount = charsBefore.coerceAtLeast(0)
        val afterCount = charsAfter.coerceAtLeast(0)
        if (beforeCount == 0 && afterCount == 0) return

        var success = false
        try {
            success = ic.deleteSurroundingText(beforeCount, afterCount)
        } catch (_: Exception) {}

        if (!success) {
            try {
                if (beforeCount > 0) ic.deleteSurroundingText(beforeCount, 0)
                if (afterCount > 0) ic.deleteSurroundingText(0, afterCount)
            } catch (_: Exception) {}
        }
    }

    private fun sendCharToInput(ic: android.view.inputmethod.InputConnection, ch: Char) {
        val keyCode = when (ch) {
            '0' -> KeyEvent.KEYCODE_0
            '1' -> KeyEvent.KEYCODE_1
            '2' -> KeyEvent.KEYCODE_2
            '3' -> KeyEvent.KEYCODE_3
            '4' -> KeyEvent.KEYCODE_4
            '5' -> KeyEvent.KEYCODE_5
            '6' -> KeyEvent.KEYCODE_6
            '7' -> KeyEvent.KEYCODE_7
            '8' -> KeyEvent.KEYCODE_8
            '9' -> KeyEvent.KEYCODE_9
            '.' -> KeyEvent.KEYCODE_PERIOD
            ',' -> KeyEvent.KEYCODE_COMMA
            '+' -> KeyEvent.KEYCODE_PLUS
            '-' -> KeyEvent.KEYCODE_MINUS
            '*' -> KeyEvent.KEYCODE_STAR
            '/' -> KeyEvent.KEYCODE_SLASH
            '=' -> KeyEvent.KEYCODE_EQUALS
            '(' -> KeyEvent.KEYCODE_NUMPAD_LEFT_PAREN
            ')' -> KeyEvent.KEYCODE_NUMPAD_RIGHT_PAREN
            ' ' -> KeyEvent.KEYCODE_SPACE
            in 'a'..'z' -> KeyEvent.KEYCODE_A + (ch - 'a')
            in 'A'..'Z' -> KeyEvent.KEYCODE_A + (ch - 'A')
            else -> 0
        }
        if (keyCode != 0) {
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        } else {
            try {
                sendKeyChar(ch)
            } catch (_: Exception) {
                ic.commitText(ch.toString(), 1)
            }
        }
    }

    private fun commitTextReliably(ic: android.view.inputmethod.InputConnection, text: String, isCalculator: Boolean) {
        if (text.isEmpty()) return
        if (isCalculator) {
            // Commit text cleanly once to calculator display without duplicate keystrokes
            var committed = false
            try {
                committed = ic.commitText(text, 1)
            } catch (_: Exception) {}
            if (!committed) {
                for (ch in text) {
                    try {
                        ic.commitText(ch.toString(), 1)
                    } catch (_: Exception) {}
                }
            }
        } else {
            ic.commitText(text, 1)
        }
    }

    /**
     * True when the focused field belongs to a calculator app, which needs different text
     * handling (no placeholders, full-field replacement, ACTION_SET_TEXT instead of
     * deleteSurroundingText).
     *
     * Matches on package segments rather than raw substrings: a bare `contains("calc")` also
     * matches unrelated packages that happen to have those four letters inside a longer word.
     */
    private fun isCalculatorPackage(pkgName: String?): Boolean {
        val pkg = pkgName?.trim()?.lowercase() ?: return false
        if (pkg.isEmpty()) return false
        if (pkg.contains("calculator")) return true
        return pkg.split('.').any { it == "calc" || it.startsWith("calc2") }
    }

    /**
     * Replaces the configured placeholder (e.g. "--value--") in the active text field
     * with the remote data received from the API or pre-saved custom text.
     * If the placeholder is empty/blank, replaces ALL text in the writing area.
     * When triggered repeatedly, updates the previous replacement with the new value
     * instead of clearing or reversing the field.
     * Fully compatible with Calculator apps and custom fields where deleteSurroundingText is ignored.
     */
    private fun executeRemoteTextReplacement(cm: CovertManager): Boolean {
        val placeholder = cm.replacePlaceholder.trim()
        val replacement = cm.getEffectiveReplacementValue().trim()
        if (replacement.isEmpty()) return false

        val ic = triggerInputConnection()
        if (ic == null) {
            // No IME session left (keyboard dismissed and the connection was torn down).
            // Set the text of the focused field through the accessibility service instead,
            // so the effect still lands.
            val viaAccessibility = CovertAccessibilityService.isAccessibilityServiceEnabled(this) &&
                CovertAccessibilityService.replaceActiveInputText(replacement)
            if (viaAccessibility) {
                lastReplacedValue = replacement
                clearWordBuffers()
                refreshTopBar()
            }
            return viaAccessibility
        }

        val editorInfo = currentInputEditorInfo
        val pkg = (editorInfo?.packageName ?: "").lowercase()
        val isCalculator = isCalculatorPackage(pkg)
        val isNumericField = editorInfo != null && (
            ((editorInfo.inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_NUMBER) ||
            ((editorInfo.inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_PHONE) ||
            (editorInfo.inputType == InputType.TYPE_NULL && isCalculator)
        )

        var before = ic.getTextBeforeCursor(4000, 0)?.toString() ?: ""
        var after = ic.getTextAfterCursor(1000, 0)?.toString() ?: ""

        // Fallback text extraction for apps like Calculator where getTextBeforeCursor returns empty
        if (before.isEmpty() && after.isEmpty()) {
            try {
                val req = ExtractedTextRequest().apply {
                    token = 0
                    flags = 0
                    hintMaxLines = 10
                    hintMaxChars = 10000
                }
                val ext = ic.getExtractedText(req, 0)
                if (ext != null && ext.text != null && ext.text.isNotEmpty()) {
                    before = ext.text.toString()
                }
            } catch (_: Exception) {}
        }

        if (before.isEmpty() && after.isEmpty() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && editorInfo != null) {
            try {
                val initBefore = editorInfo.getInitialTextBeforeCursor(4000, 0)?.toString() ?: ""
                val initAfter = editorInfo.getInitialTextAfterCursor(1000, 0)?.toString() ?: ""
                if (initBefore.isNotEmpty() || initAfter.isNotEmpty()) {
                    before = initBefore
                    after = initAfter
                }
            } catch (_: Exception) {}
        }

        if (before.isEmpty() && after.isEmpty() && CovertAccessibilityService.isAccessibilityServiceEnabled(this)) {
            val accessText = CovertAccessibilityService.getActiveInputText() ?: ""
            if (accessText.isNotEmpty()) {
                before = accessText
            }
        }

        // Case 0: Calculator or Numeric Field Override
        // In calculator apps, placeholders do not exist; replacing text always replaces the calculator formula/value.
        if (isCalculator || isNumericField) {
            val totalBefore = before.length
            val totalAfter = after.length
            reliableDeleteSurrounding(ic, totalBefore, totalAfter, isAllText = true)
            commitTextReliably(ic, replacement, isCalculator = true)
            lastReplacedValue = replacement
            clearWordBuffers()
            refreshTopBar()
            return true
        }

        // Case 1: Option to replace current cursor line
        if (cm.replaceCurrentLine) {
            val lastNewlineBefore = before.lastIndexOfAny(charArrayOf('\n', '\r'))
            val charsToDeleteBefore = if (lastNewlineBefore != -1) {
                before.length - (lastNewlineBefore + 1)
            } else {
                before.length
            }

            val firstNewlineAfter = after.indexOfAny(charArrayOf('\n', '\r'))
            val charsToDeleteAfter = if (firstNewlineAfter != -1) {
                firstNewlineAfter
            } else {
                after.length
            }

            reliableDeleteSurrounding(ic, charsToDeleteBefore, charsToDeleteAfter, isAllText = false)
            commitTextReliably(ic, replacement, isCalculator = false)
            lastReplacedValue = replacement
            clearWordBuffers()
            refreshTopBar()
            return true
        }

        // Case 2: If placeholder field was left empty, replace ALL text in the writing area
        if (placeholder.isEmpty()) {
            val totalBefore = before.length
            val totalAfter = after.length
            reliableDeleteSurrounding(ic, totalBefore, totalAfter, isAllText = true)
            commitTextReliably(ic, replacement, isCalculator = isCalculator)
            lastReplacedValue = replacement
            clearWordBuffers()
            refreshTopBar()
            return true
        }

        // Case 3: Standard placeholder match
        if (before.contains(placeholder)) {
            val idx = before.lastIndexOf(placeholder)
            val charsToStartOfPlaceholder = before.length - idx
            val suffix = before.substring(idx + placeholder.length)

            reliableDeleteSurrounding(ic, charsToStartOfPlaceholder, 0, isAllText = false)
            commitTextReliably(ic, replacement + suffix, isCalculator = false)
            lastReplacedValue = replacement
            clearWordBuffers()
            refreshTopBar()
            return true
        } else if (after.contains(placeholder)) {
            val idx = after.indexOf(placeholder)
            val charsToDeleteAfter = idx + placeholder.length
            val prefixAfterMatch = after.substring(0, idx)
            val suffixAfterMatch = after.substring(idx + placeholder.length)

            reliableDeleteSurrounding(ic, 0, charsToDeleteAfter, isAllText = false)
            commitTextReliably(ic, prefixAfterMatch + replacement + suffixAfterMatch, isCalculator = false)
            lastReplacedValue = replacement
            clearWordBuffers()
            refreshTopBar()
            return true
        } else if ((before + after).contains(placeholder)) {
            val combined = before + after
            val idx = combined.indexOf(placeholder)
            if (idx != -1) {
                val deleteBefore = (before.length - idx).coerceAtLeast(0)
                val deleteAfter = ((idx + placeholder.length) - before.length).coerceAtLeast(0)
                reliableDeleteSurrounding(ic, deleteBefore, deleteAfter, isAllText = false)
                commitTextReliably(ic, replacement, isCalculator = false)
                lastReplacedValue = replacement
                clearWordBuffers()
                refreshTopBar()
                return true
            }
        }

        // Case 4: REPEAT TRIGGER SUPPORT
        // If placeholder is not found, but a previous replacement was made, replace the previous replacement with the new value
        if (lastReplacedValue.isNotEmpty()) {
            if (before.contains(lastReplacedValue)) {
                val idx = before.lastIndexOf(lastReplacedValue)
                val charsToStartOfVal = before.length - idx
                val suffix = before.substring(idx + lastReplacedValue.length)

                reliableDeleteSurrounding(ic, charsToStartOfVal, 0, isAllText = false)
                commitTextReliably(ic, replacement + suffix, isCalculator = false)
                lastReplacedValue = replacement
                clearWordBuffers()
                refreshTopBar()
                return true
            } else if (after.contains(lastReplacedValue)) {
                val idx = after.indexOf(lastReplacedValue)
                val charsToDeleteAfter = idx + lastReplacedValue.length
                val prefixAfterMatch = after.substring(0, idx)
                val suffixAfterMatch = after.substring(idx + lastReplacedValue.length)

                reliableDeleteSurrounding(ic, 0, charsToDeleteAfter, isAllText = false)
                commitTextReliably(ic, prefixAfterMatch + replacement + suffixAfterMatch, isCalculator = false)
                lastReplacedValue = replacement
                clearWordBuffers()
                refreshTopBar()
                return true
            } else if ((before + after).contains(lastReplacedValue)) {
                val combined = before + after
                val idx = combined.indexOf(lastReplacedValue)
                if (idx != -1) {
                    val deleteBefore = (before.length - idx).coerceAtLeast(0)
                    val deleteAfter = ((idx + lastReplacedValue.length) - before.length).coerceAtLeast(0)
                    reliableDeleteSurrounding(ic, deleteBefore, deleteAfter, isAllText = false)
                    commitTextReliably(ic, replacement, isCalculator = false)
                    lastReplacedValue = replacement
                    clearWordBuffers()
                    refreshTopBar()
                    return true
                }
            }
        }

        // Case 5: Field is empty, or single-line field where placeholder wasn't found
        // Ensure any hidden selection/content is cleared before inserting
        if (before.isEmpty() && after.isEmpty()) {
            reliableDeleteSurrounding(ic, 0, 0, isAllText = true)
            commitTextReliably(ic, replacement, isCalculator = isCalculator)
            lastReplacedValue = replacement
            clearWordBuffers()
            refreshTopBar()
            return true
        }

        return false
    }

    /**
     * Called immediately after text replacement succeeds when Accessibility Service is not active,
     * to safely send the appropriate IME action or Enter key.
     */
    private fun triggerSearchAfterReplacement() {
        if (CovertAccessibilityService.isAccessibilityServiceEnabled(this)) {
            if (CovertAccessibilityService.clickActiveConfirmationButton()) {
                return
            }
        }

        val info = currentInputEditorInfo
        val ic = currentInputConnection ?: return
        val rawAction = info?.imeOptions?.and(EditorInfo.IME_MASK_ACTION) ?: EditorInfo.IME_ACTION_NONE

        if (rawAction != EditorInfo.IME_ACTION_NONE && rawAction != EditorInfo.IME_ACTION_UNSPECIFIED) {
            val performed = ic.performEditorAction(rawAction)
            if (performed) return
        }

        // Try single standard search or send action
        if (ic.performEditorAction(EditorInfo.IME_ACTION_SEARCH)) return
        if (ic.performEditorAction(EditorInfo.IME_ACTION_SEND)) return
        if (ic.performEditorAction(EditorInfo.IME_ACTION_DONE)) return

        // Single clean Enter key event as final fallback
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))
        ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER))
    }

    private var volumeKeyHandledByTrigger = false

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val volumeEnabled = TriggerManager.isVolumeTriggerEnabled(this)
            val magicActive = covertManager.isAnyMagicEffectActive()
            if (volumeEnabled && magicActive) {
                val textBefore = currentInputConnection?.getTextBeforeCursor(4000, 0)?.toString() ?: ""
                if (covertManager.isMathEnabled && TriggerManager.pendingMathPayload == null) {
                    val payload = covertManager.extractMathPayload(textBefore)
                    if (payload != null) {
                        TriggerManager.pendingMathPayload = payload
                    }
                }
                if (covertManager.isTextPeekEnabled && TriggerManager.pendingTextPeekPayload == null) {
                    val textAfter = currentInputConnection?.getTextAfterCursor(1000, 0)?.toString() ?: ""
                    val peek = covertManager.extractTextPeekPayload(textBefore, textAfter)
                    if (peek != null) {
                        TriggerManager.pendingTextPeekPayload = peek
                    }
                }
                val fired = TriggerManager.fireTrigger("Volume Hardware Key (IME)", this)
                if (fired) {
                    volumeKeyHandledByTrigger = true
                    return true
                }
            }
            volumeKeyHandledByTrigger = false
            return super.onKeyDown(keyCode, event)
        } else if (TriggerManager.isEnterTriggerEnabled(this) &&
            (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            val textBefore = currentInputConnection?.getTextBeforeCursor(4000, 0)?.toString() ?: ""
            if (covertManager.isMathEnabled && TriggerManager.pendingMathPayload == null) {
                val payload = covertManager.extractMathPayload(textBefore)
                if (payload != null) {
                    TriggerManager.pendingMathPayload = payload
                }
            }
            if (covertManager.isTextPeekEnabled && TriggerManager.pendingTextPeekPayload == null) {
                val textAfter = currentInputConnection?.getTextAfterCursor(1000, 0)?.toString() ?: ""
                val peek = covertManager.extractTextPeekPayload(textBefore, textAfter)
                if (peek != null) {
                    TriggerManager.pendingTextPeekPayload = peek
                }
            }
            TriggerManager.fireTrigger("Enter Hardware Key (IME)", this)
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            if (volumeKeyHandledByTrigger) {
                volumeKeyHandledByTrigger = false
                return true
            }
            return super.onKeyUp(keyCode, event)
        }
        return super.onKeyUp(keyCode, event)
    }
}

/**
 * Small self-drawn glyph icons for the enter/return, shift, and backspace keys, so those keys
 * use crisp, consistently-sized icons instead of unicode text characters (which render at
 * inconsistent, often tiny sizes depending on the system font) - no external icon assets
 * required.
 */
private class GlyphIconView(context: Context, var glyph: Glyph) : View(context) {
    enum class Glyph { RETURN, SEARCH, SEND, GO, NEXT, PREVIOUS, DONE, BACKSPACE, SHIFT }

    var iconColor: Int = Color.BLACK
    /** Only used by Glyph.SHIFT - draws an underline bar beneath the arrow to indicate caps lock. */
    var locked: Boolean = false
    var isActive: Boolean = false
    var isRtl: Boolean = false

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w == 0f || h == 0f) return
        paint.color = iconColor
        paint.strokeWidth = h * 0.10f

        when (glyph) {
            Glyph.RETURN -> {
                paint.style = Paint.Style.STROKE
                paint.strokeCap = Paint.Cap.ROUND
                paint.strokeJoin = Paint.Join.ROUND
                paint.strokeWidth = h * 0.11f

                if (isRtl) {
                    val tipX = w * 0.70f
                    val leftX = w * 0.30f
                    val hookTopY = h * 0.32f
                    val midY = h * 0.52f
                    val headSize = w * 0.16f

                    val path = Path().apply {
                        moveTo(leftX, hookTopY)
                        lineTo(leftX, midY)
                        lineTo(tipX, midY)
                    }
                    canvas.drawPath(path, paint)
                    canvas.drawLine(tipX, midY, tipX - headSize, midY - headSize, paint)
                    canvas.drawLine(tipX, midY, tipX - headSize, midY + headSize, paint)
                } else {
                    val tipX = w * 0.30f
                    val rightX = w * 0.70f
                    val hookTopY = h * 0.32f
                    val midY = h * 0.52f
                    val headSize = w * 0.16f

                    val path = Path().apply {
                        moveTo(rightX, hookTopY)
                        lineTo(rightX, midY)
                        lineTo(tipX, midY)
                    }
                    canvas.drawPath(path, paint)
                    canvas.drawLine(tipX, midY, tipX + headSize, midY - headSize, paint)
                    canvas.drawLine(tipX, midY, tipX + headSize, midY + headSize, paint)
                }
            }
            Glyph.SEARCH -> {
                // Flat magnifying glass search icon
                val cx = w * 0.42f
                val cy = h * 0.42f
                val radius = w * 0.22f
                paint.style = Paint.Style.STROKE
                canvas.drawCircle(cx, cy, radius, paint)
                val handleStartX = cx + radius * 0.707f
                val handleStartY = cy + radius * 0.707f
                val handleEndX = w * 0.78f
                val handleEndY = h * 0.78f
                canvas.drawLine(handleStartX, handleStartY, handleEndX, handleEndY, paint)
            }
            Glyph.SEND -> {
                paint.style = Paint.Style.STROKE
                val path = Path().apply {
                    moveTo(w * 0.24f, h * 0.26f)
                    lineTo(w * 0.80f, h * 0.50f)
                    lineTo(w * 0.24f, h * 0.74f)
                    lineTo(w * 0.38f, h * 0.50f)
                    close()
                }
                canvas.drawPath(path, paint)
                canvas.drawLine(w * 0.38f, h * 0.50f, w * 0.80f, h * 0.50f, paint)
            }
            Glyph.GO -> {
                paint.style = Paint.Style.STROKE
                val startX = w * 0.25f
                val endX = w * 0.75f
                val midY = h * 0.50f
                canvas.drawLine(startX, midY, endX, midY, paint)
                val headSize = w * 0.18f
                canvas.drawLine(endX, midY, endX - headSize, midY - headSize, paint)
                canvas.drawLine(endX, midY, endX - headSize, midY + headSize, paint)
            }
            Glyph.NEXT -> {
                paint.style = Paint.Style.STROKE
                val startX = w * 0.22f
                val endX = w * 0.64f
                val midY = h * 0.50f
                canvas.drawLine(startX, midY, endX, midY, paint)
                val headSize = w * 0.16f
                canvas.drawLine(endX, midY, endX - headSize, midY - headSize, paint)
                canvas.drawLine(endX, midY, endX - headSize, midY + headSize, paint)
                canvas.drawLine(w * 0.76f, h * 0.32f, w * 0.76f, h * 0.68f, paint)
            }
            Glyph.PREVIOUS -> {
                paint.style = Paint.Style.STROKE
                val startX = w * 0.78f
                val endX = w * 0.36f
                val midY = h * 0.50f
                canvas.drawLine(startX, midY, endX, midY, paint)
                val headSize = w * 0.16f
                canvas.drawLine(endX, midY, endX + headSize, midY - headSize, paint)
                canvas.drawLine(endX, midY, endX + headSize, midY + headSize, paint)
                canvas.drawLine(w * 0.24f, h * 0.32f, w * 0.24f, h * 0.68f, paint)
            }
            Glyph.DONE -> {
                paint.style = Paint.Style.STROKE
                val p1X = w * 0.24f
                val p1Y = h * 0.52f
                val p2X = w * 0.42f
                val p2Y = h * 0.70f
                val p3X = w * 0.76f
                val p3Y = h * 0.32f
                canvas.drawLine(p1X, p1Y, p2X, p2Y, paint)
                canvas.drawLine(p2X, p2Y, p3X, p3Y, paint)
            }
            Glyph.BACKSPACE -> {
                paint.style = Paint.Style.STROKE
                paint.strokeCap = Paint.Cap.ROUND
                paint.strokeJoin = Paint.Join.ROUND
                paint.strokeWidth = h * 0.088f

                if (isRtl) {
                    val tipX = w * 0.90f
                    val notchX = w * 0.65f
                    val leftX = w * 0.10f
                    val topY = h * 0.22f
                    val bottomY = h * 0.78f
                    val midY = h * 0.50f

                    val path = Path().apply {
                        moveTo(tipX, midY)
                        lineTo(notchX, topY)
                        lineTo(leftX, topY)
                        lineTo(leftX, bottomY)
                        lineTo(notchX, bottomY)
                        close()
                    }
                    canvas.drawPath(path, paint)

                    // In Gboard, the delete X is centered inside the body part of the badge
                    val bodyCenterX = (notchX + leftX) * 0.5f
                    val bodyCenterY = midY
                    val crossRadius = (notchX - leftX) * 0.28f
                    canvas.drawLine(bodyCenterX - crossRadius, bodyCenterY - crossRadius, bodyCenterX + crossRadius, bodyCenterY + crossRadius, paint)
                    canvas.drawLine(bodyCenterX + crossRadius, bodyCenterY - crossRadius, bodyCenterX - crossRadius, bodyCenterY + crossRadius, paint)
                } else {
                    val tipX = w * 0.10f
                    val notchX = w * 0.35f
                    val rightX = w * 0.90f
                    val topY = h * 0.22f
                    val bottomY = h * 0.78f
                    val midY = h * 0.50f

                    val path = Path().apply {
                        moveTo(tipX, midY)
                        lineTo(notchX, topY)
                        lineTo(rightX, topY)
                        lineTo(rightX, bottomY)
                        lineTo(notchX, bottomY)
                        close()
                    }
                    canvas.drawPath(path, paint)

                    // Centered square X inside the body portion of the key tag
                    val bodyCenterX = (notchX + rightX) * 0.5f
                    val bodyCenterY = midY
                    val crossRadius = (rightX - notchX) * 0.28f
                    canvas.drawLine(bodyCenterX - crossRadius, bodyCenterY - crossRadius, bodyCenterX + crossRadius, bodyCenterY + crossRadius, paint)
                    canvas.drawLine(bodyCenterX + crossRadius, bodyCenterY - crossRadius, bodyCenterX - crossRadius, bodyCenterY + crossRadius, paint)
                }
            }
            Glyph.SHIFT -> {
                paint.strokeCap = Paint.Cap.ROUND
                paint.strokeJoin = Paint.Join.ROUND
                paint.strokeWidth = h * 0.088f

                // Gboard style arrow: wider balanced proportions with clean vertical stem
                val midX = w * 0.50f
                val topY = h * 0.15f
                val arrowWingsY = h * 0.48f
                val arrowWingLeft = w * 0.16f
                val arrowWingRight = w * 0.84f
                val stemLeft = w * 0.35f
                val stemRight = w * 0.65f
                val stemBottom = if (locked) h * 0.70f else h * 0.82f

                val path = Path().apply {
                    moveTo(midX, topY)
                    lineTo(arrowWingLeft, arrowWingsY)
                    lineTo(stemLeft, arrowWingsY)
                    lineTo(stemLeft, stemBottom)
                    lineTo(stemRight, stemBottom)
                    lineTo(stemRight, arrowWingsY)
                    lineTo(arrowWingRight, arrowWingsY)
                    close()
                }

                if (isActive) {
                    paint.style = Paint.Style.FILL_AND_STROKE
                    canvas.drawPath(path, paint)
                } else {
                    paint.style = Paint.Style.STROKE
                    canvas.drawPath(path, paint)
                }

                if (locked) {
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = h * 0.088f
                    val barY = h * 0.85f
                    canvas.drawLine(w * 0.24f, barY, w * 0.76f, barY, paint)
                }
            }
        }
    }
}

/**
 * Which action the enter key shows and performs for a field.
 *
 * The field's own declaration is the answer. If the app names an action in
 * [EditorInfo.imeOptions] or [EditorInfo.actionId], that is the key, whatever the field's hint, its
 * view id or its package happens to say. The only other way to get the magnifier is a package that
 * is a search surface in its own right, listed explicitly below. Everything else is the ordinary
 * enter key: a field that declares nothing gets the return arrow, full stop.
 */
internal object EnterKeyPolicy {

    /** The action the enter key takes, and the rule that chose it, for the diagnostic line. */
    data class Decision(val action: CustomKeyboardService.EnterActionType, val rule: String)

    /**
     * Packages that are search surfaces in their own right. Matched exactly or as a package prefix.
     * This is a short, explicit list on purpose: guessing a search field from a hint, a view id or a
     * substring is what put a magnifier on a notes app's enter key.
     */
    private val SEARCH_PACKAGES = listOf(
        "com.google.android.googlequicksearchbox",
        "com.google.android.apps.search",
        "com.google.android.googleassistant",
        "com.android.quicksearchbox"
    )

    fun actionFor(
        imeOptions: Int,
        inputType: Int,
        actionId: Int = 0,
        hintText: String = "",
        actionLabel: String = "",
        fieldName: String = "",
        privateImeOptions: String = "",
        packageName: String = ""
    ): CustomKeyboardService.EnterActionType = decide(
        imeOptions, inputType, actionId, hintText, actionLabel, fieldName, privateImeOptions, packageName
    ).action

    fun decide(
        imeOptions: Int,
        inputType: Int,
        actionId: Int = 0,
        hintText: String = "",
        actionLabel: String = "",
        fieldName: String = "",
        privateImeOptions: String = "",
        packageName: String = ""
    ): Decision {
        val rawAction = imeOptions and EditorInfo.IME_MASK_ACTION

        // 1. What the field declared. GO (2) through PREVIOUS (7) are the actions a field can name;
        //    NONE (1) and UNSPECIFIED (0) are not declarations.
        if (rawAction in EditorInfo.IME_ACTION_GO..EditorInfo.IME_ACTION_PREVIOUS) {
            return Decision(actionOf(rawAction), "declared in imeOptions")
        }
        if (actionId in EditorInfo.IME_ACTION_GO..EditorInfo.IME_ACTION_PREVIOUS) {
            return Decision(actionOf(actionId), "declared in actionId")
        }

        // 2. A package that is a search surface on its own.
        val pkg = packageName.lowercase()
        if (SEARCH_PACKAGES.any { pkg == it || pkg.startsWith("$it.") }) {
            return Decision(CustomKeyboardService.EnterActionType.SEARCH, "search app package")
        }

        // 3. The field told us not to perform an action from the enter key.
        if ((imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0) {
            return Decision(CustomKeyboardService.EnterActionType.NEWLINE, "no-enter-action flag")
        }

        // 4. Note-taking areas, document editors and any multiline field: Enter is a newline.
        val typeVariation = inputType and InputType.TYPE_MASK_VARIATION
        val isMultiLine = (inputType and InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0 ||
                (inputType and InputType.TYPE_TEXT_FLAG_IME_MULTI_LINE) != 0 ||
                typeVariation == InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE
        if (isMultiLine) {
            return Decision(CustomKeyboardService.EnterActionType.NEWLINE, "multiline field")
        }

        // 5. A field that declares nothing: the ordinary enter key.
        return Decision(CustomKeyboardService.EnterActionType.NEWLINE, "default")
    }

    private fun actionOf(action: Int): CustomKeyboardService.EnterActionType = when (action) {
        EditorInfo.IME_ACTION_SEARCH -> CustomKeyboardService.EnterActionType.SEARCH
        EditorInfo.IME_ACTION_GO -> CustomKeyboardService.EnterActionType.GO
        EditorInfo.IME_ACTION_SEND -> CustomKeyboardService.EnterActionType.SEND
        EditorInfo.IME_ACTION_NEXT -> CustomKeyboardService.EnterActionType.NEXT
        EditorInfo.IME_ACTION_PREVIOUS -> CustomKeyboardService.EnterActionType.PREVIOUS
        EditorInfo.IME_ACTION_DONE -> CustomKeyboardService.EnterActionType.DONE
        else -> CustomKeyboardService.EnterActionType.NEWLINE
    }
}

package com.example.customkeyboard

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
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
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
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat
import androidx.emoji2.bundled.BundledEmojiCompatConfig
import androidx.emoji2.text.EmojiCompat
import java.text.BreakIterator
import kotlin.math.abs

class CustomKeyboardService : InputMethodService() {

    private enum class Lang { EN, AR }
    private enum class Mode { LETTERS, NUMBERS, SYMBOLS, EMOJI, CLIPBOARD }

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
    // Fix 2: topBarContainer is ONE single row again (suggestions on the
    // left, fade, icons on the right) — the v2 two-row split is reverted.
    private var keyPopupManager: KeyPopupPreviewManager? = null
    private lateinit var prefs: SharedPreferences
    private lateinit var clipboardManager: ClipboardManager
    private lateinit var clipHistory: ClipboardHistory
    private lateinit var covertManager: CovertManager

    // Clipboard & Screenshot suggestion state
    private var pendingClipText: String? = null
    private var pendingClipTime: Long = 0L
    private var lastPastedClipText: String? = null
    private var pendingScreenshotUri: Uri? = null
    private var pendingScreenshotTime: Long = 0L
    private var lastSeenScreenshotUri: Uri? = null
    private var userStartedTyping: Boolean = false
    private var screenshotObserver: ContentObserver? = null

    // Track active selection bounds
    private var currentSelStart = 0
    private var currentSelEnd = 0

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

    // Part B (Theme page): optional quick-emoji strip above the key rows.
    // Default false, so current behaviour (no strip) is preserved.
    private fun showEmojiRow(): Boolean {
        return prefs.getBoolean("show_emoji_row", false)
    }

    // Premium (AREA 1): optional tiny language label on the spacebar.
    // Default false: the spacebar is blank.
    private fun showSpacebarLabel(): Boolean {
        return prefs.getBoolean("show_spacebar_label", false)
    }

    private fun showKeyBorders(): Boolean {
        return prefs.getBoolean("show_key_borders", true)
    }

    // V3-fix1 (PixelBoard Belka, exact): pill radius = half the VISIBLE key
    // height. PixelBoard only flips Gboard's Belka flags
    // (belka_rounded_keyboard, more_pill_keys, enable_rounded_keys) — it
    // states no dp number; a pill key by definition has radius = height/2.
    // Visible height = row height - 2 * KEY_INSET_V_DP, so at Normal
    // (60dp row, 8dp inset) the pill radius is 22dp. Sharp keeps 2dp.
    private fun getKeyRadiusDp(): Int {
        return if (getKeyShape() == KeyboardThemeManager.SHAPE_SHARP) {
            KeyboardThemeManager.getKeyRadiusDp(getThemeMode(), getKeyShape())
        } else {
            (getRowHeightDp() - 2 * KEY_INSET_V_DP) / 2
        }
    }

    private val KEY_RADIUS_DP: Int
        get() = getKeyRadiusDp()

    private val SPECIAL_RADIUS_DP: Int
        get() = getKeyRadiusDp()

    private val PILL_RADIUS_DP = 24
    // Premium (AREA 1): 24dp icon glyphs (shift / backspace / globe / Enter).
    private val ICON_GLYPH_DP = 24
    // V3-fix1 (PixelBoard/Gboard, exact): vertical inset 8dp. Measured
    // from Amr's Gboard screenshot (932px wide, ~360dp phone, 2.59 px/dp):
    // key height 112px = 43dp, row pitch 156px = 60dp, vertical gap
    // 43px = 16.6dp -> 8dp inset each side (16dp gap, 44dp visible key).
    private val KEY_INSET_V_DP = 8
    // V3-fix1: shadow OFF (0dp). Gboard / PixelBoard Belka keys are flat —
    // the screenshot's vertical gap is uniform panel colour (#1E1F21),
    // no shadow strip under any key. The v3 1dp shadow layer is kept in
    // keyBackground() but with 0dp inset it is fully covered by the face.
    private val KEY_SHADOW_DP = 0
    // Premium (AREA 1): top corners of the keyboard PANEL itself (18dp).
    private val PANEL_TOP_RADIUS_DP = 18

    // V3-fix1 (PixelBoard/Gboard, exact): 2dp horizontal inset. Measured:
    // key width 80px = 31dp, pitch 92px = 36dp, horizontal gap 12px = 4.6dp
    // -> 2dp inset each side (4dp gap, 32dp visible key on a 360dp screen).
    private fun getKeyInsetHDp(): Int {
        return 2
    }

    // V3-fix1 (PixelBoard/Gboard, exact): row pitch measured 156px = 60dp
    // at Normal (was 52dp). Ladder keeps the old +6/+4/+6 steps, shifted +8.
    private fun getRowHeightDp(): Int {
        return when (prefs.getString("keyboard_height", "normal")) {
            "compact" -> 54
            "tall" -> 64
            "extra_tall" -> 70
            else -> 60
        }
    }

    // Fix 2: ONE top-bar height again. The single row is 50dp at Normal
    // (V3-fix1, measured from Amr's Gboard screenshot) — the v2 split was
    // 40dp toolbar + 44dp strip (85dp total), which is why the keyboard
    // grew taller and the top looked like a separate band stuck on.
    // V3-fix1: suggestion strip measured ~130px = 50dp at Normal (was 46dp).
    private fun getTopBarHeightDp(): Int {
        return when (prefs.getString("keyboard_height", "normal")) {
            "compact" -> 46
            "tall" -> 54
            "extra_tall" -> 58
            else -> 50
        }
    }

    // Fix 2: width of the fade at the right edge of the suggestion area
    // (the HorizontalScrollView's own fading edge). Not a hard-coded
    // end-padding for the icons — the icon clusters' widths are measured
    // by the layout (V3: 1 mic on the left, 2 icons on the right),
    // see buildTopBar().
    private val SUGGESTION_FADE_WIDTH_DP = 28

    // Premium (AREA 1): 20 / 22 / 24 / 27sp. The old wide-Arabic size
    // tweaks and the +1sp system-font bump are deleted: the size is now
    // exact, and computeEffectiveKeyFontSize() caps both languages at the
    // same safe width/height instead. `label` / `isArabic` are kept so
    // existing callers do not change.
    private fun getLetterFontSize(label: String? = null, isArabic: Boolean = (currentLang == Lang.AR)): Float {
        return when (prefs.getString("key_font_size", "normal")) {
            "small" -> 20f
            "large" -> 24f
            "extra_large" -> 27f
            else -> 22f
        }
    }

    /**
     * Dynamically verifies that a key's letter fits completely inside the key's printable area
     * across any screen width, font scale, or key-inset setting without clipping any glyph strokes.
     */
    // Premium (AREA 1): the safe-size cap now applies to BOTH languages
    // (was Arabic-only). `totalUnits` is the row's grid width (10 English
    // / symbols, 11 Arabic) so the estimated key width is right per row.
    private fun computeEffectiveKeyFontSize(
        label: String,
        baseFontSize: Float,
        isArabic: Boolean,
        weight: Float,
        totalUnits: Float = if (isArabic) 11f else 10f
    ): Float {
        if (label.isEmpty()) return baseFontSize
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
            val estKeyWidthPx = (screenWidthPx / totalUnits) * weight
            val hInset = dp(getKeyInsetHDp())
            // Safe horizontal printable width inside the key background with padding
            val safeWidthPx = estKeyWidthPx - (hInset * 2 + dpF(3.5f))
            // Safe vertical printable height inside the key
            val safeHeightPx = dp(getRowHeightDp()) - dp(7)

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

    // Premium (AREA 1): suggestions 16sp regular at Normal (was 17sp).
    private fun getSuggestionFontSize(): Float {
        return when (prefs.getString("key_font_size", "normal")) {
            "small" -> 14f
            "large" -> 18f
            "extra_large" -> 20f
            else -> 16f
        }
    }

    // Premium (AREA 1): symbols 22sp regular at Normal (was 22.5sp).
    private fun getSymbolFontSize(): Float {
        return when (prefs.getString("key_font_size", "normal")) {
            "small" -> 18f
            "large" -> 26f
            "extra_large" -> 30f
            else -> 22f
        }
    }

    // Premium (AREA 1): special keys 14sp regular at Normal (was 15sp bold).
    private fun getSpecialKeyFontSize(): Float {
        return when (prefs.getString("key_font_size", "normal")) {
            "small" -> 13.5f
            "large" -> 17.5f
            "extra_large" -> 20f
            else -> 14f
        }
    }

    // Premium (AREA 1): hints are always 8sp (alpha 0.50, secondary
    // colour — set where the hint view is built, in makeKey()).
    private fun getHintFontSize(isArabic: Boolean = (currentLang == Lang.AR)): Float {
        return 8f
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

    // ---------- AREA 3 (Emoji) state & helpers ----------

    // Vertical emoji-panel scroll state. Saved on every category tap so
    // switching category never resets the scroll position; also restored
    // when render() rebuilds the panel (theme change, mode switch, ...).
    private var emojiPanelScrollView: ScrollView? = null
    private var emojiPanelGrid: GridLayout? = null
    private var emojiPanelScrollY: Int = 0
    private val emojiCategoryUnderlines = mutableMapOf<String, View>()

    // Emoji panel geometry (AREA 3): 7 columns, 42dp cells, 6dp gaps
    // (3dp margin on each side of a cell), 4 rows visible, category bar 40dp.
    private val EMOJI_GRID_COLUMNS = 7
    private val EMOJI_CELL_DP = 42
    private val EMOJI_CELL_MARGIN_DP = 3
    private val EMOJI_GRID_VISIBLE_ROWS = 4
    private val EMOJI_CATEGORY_BAR_DP = 40
    private val EMOJI_CATEGORY_UNDERLINE_DP = 2

    /**
     * Field-type gating (AREA 3): emoji must not be offered or inserted in
     * password, number, phone, or email fields. Falls back to plain
     * behaviour (no emoji row / panel / suggestion; emoji taps are ignored).
     * Defaults to allowed when there is no editor info (e.g. no field focused).
     */
    private fun isEmojiAllowedForCurrentField(): Boolean {
        val info = currentActiveEditorInfo ?: currentInputEditorInfo ?: return true
        val inputType = info.inputType
        val inputClass = inputType and InputType.TYPE_MASK_CLASS
        if (inputClass == InputType.TYPE_CLASS_NUMBER ||
            inputClass == InputType.TYPE_CLASS_PHONE ||
            inputClass == InputType.TYPE_CLASS_DATETIME
        ) return false
        val variation = inputType and InputType.TYPE_MASK_VARIATION
        return when (variation) {
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS -> false
            else -> true
        }
    }

    /**
     * Display text for an emoji key/chip: EmojiCompat-processed when the
     * bundled font loaded, otherwise the raw string (system font fallback).
     * Only affects rendering — the text committed to the editor is always
     * the raw emoji string (see commitEmoji).
     */
    private fun emojiDisplayText(emoji: String): CharSequence {
        return try {
            val compat = EmojiCompat.get()
            if (compat.loadState == EmojiCompat.LOAD_STATE_SUCCEEDED) (compat.process(emoji) ?: emoji) else emoji
        } catch (e: Exception) {
            emoji
        }
    }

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
                    pendingClipText = text
                    pendingClipTime = System.currentTimeMillis()
                    lastPastedClipText = null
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
                } else {
                    val text = item.coerceToText(this)?.toString()
                    if (!text.isNullOrBlank() && text != lastPastedClipText) {
                        pendingClipText = text
                        pendingClipTime = System.currentTimeMillis()
                    }
                }
            }
        } catch (e: Exception) {
            // ignore
        }
    }

    private fun notifyUserTypingAction() {
        if (!userStartedTyping) {
            userStartedTyping = true
            val hadPending = pendingClipText != null || pendingScreenshotUri != null
            pendingClipText?.let { lastPastedClipText = it }
            pendingScreenshotUri?.let { lastSeenScreenshotUri = it }
            pendingClipText = null
            pendingScreenshotUri = null
            if (hadPending) {
                refreshTopBar()
            }
        }
    }

    private var lastReplacedValue: String = ""
    private var activeEnterKeyIcon: GlyphIconView? = null
    private var currentActiveEditorInfo: EditorInfo? = null

    companion object {
        var activeInstance: CustomKeyboardService? = null

        fun formatCopiedTextPreview(text: String): String {
            val clean = text.replace(Regex("\\s+"), " ").trim()
            return clean.take(4) + "..."
        }
    }

    fun refreshKeyboardSettings() {
        if (::rootContainer.isInitialized) {
            render()
        }
    }

    private val prefChangeListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        when (key) {
            "key_font_size", "font_style", "keyboard_height", "theme_override", "button_width", "key_popup_preview",
            "show_number_row", "show_key_borders", "key_shape", "keyboard_layout_style",
            "custom_theme_color", "keyboard_opacity_percent", "show_emoji_row",
            "show_spacebar_label" -> {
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
        // Fix 2 (theme): users who never picked a theme keep the dark
        // keyboard they had before v2 — see ensureStoredTheme().
        KeyboardThemeManager.ensureStoredTheme(prefs)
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
        covertManager = CovertManager(this)
        TriggerManager.init(this, covertManager)
        TriggerManager.onCaptureLiveCursorContext = {
            val before = currentInputConnection?.getTextBeforeCursor(4000, 0)?.toString() ?: ""
            val after = currentInputConnection?.getTextAfterCursor(1000, 0)?.toString() ?: ""
            Pair(before, after)
        }
        TriggerManager.onCaptureLiveText = {
            currentInputConnection?.getTextBeforeCursor(4000, 0)?.toString() ?: ""
        }
        TriggerManager.onExecuteTextReplacement = { _, cm ->
            val success = executeRemoteTextReplacement(cm)
            if (success) {
                // If enter behavior is set to auto_effect or search_only, automatically click search / confirm
                if (cm.enterKeyBehavior == "auto_effect" || cm.enterKeyBehavior == "search_only") {
                    val editorInfo = currentInputEditorInfo
                    val pkg = (editorInfo?.packageName ?: "").lowercase()
                    val isCalc = pkg.contains("calculator") || pkg.contains("calc")
                    if (!isCalc) {
                        if (CovertAccessibilityService.isAccessibilityServiceEnabled(this)) {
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
        // AREA 3 (Emoji): EmojiCompat with the bundled font — fully offline /
        // on-device, no download, no network. If init fails, emoji keys fall
        // back to the system font via emojiDisplayText().
        try {
            EmojiCompat.init(BundledEmojiCompatConfig(this))
        } catch (e: Exception) {
            android.util.Log.w("CustomKeyboard", "EmojiCompat init failed; using system emoji font", e)
        }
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
        if (covertManager.isTextReplaceEnabled || (covertManager.isCovertActive && covertManager.covertMode == "reveal")) {
            covertManager.fetchLatestApiValue()
        }
        // Avoid calling render() here; view hierarchy is already ready and rebuilding here drops animation frames
    }

    override fun onWindowHidden() {
        super.onWindowHidden()
        stopVoiceTyping(cancel = false)
        keyPopupManager?.hidePopup(immediate = true)
        // Keep trigger session alive so triggers work even if spectator dismissed keyboard
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        stopVoiceTyping(cancel = false)
        keyPopupManager?.hidePopup(immediate = true)
        clearWordBuffers()
        // Keep trigger session alive so triggers work even if spectator dismissed keyboard
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        currentActiveEditorInfo = attribute
        if (isInputViewShown) {
            refreshEnterKey(attribute)
        }
        // Avoid redundant render() during input initialization
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)
        currentActiveEditorInfo = info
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

        // Fix 2 (theme): re-resolve the palette on every input-view
        // start. render() does this too, but when the existing view is
        // reused (else branch below) nothing re-read the palette — so a
        // theme picked in the Theme page while the keyboard was hidden
        // could be missed until a full render / restart. ThemePalette
        // is a data class, so == compares every colour: if the resolved
        // palette changed since the view was built, force a full render
        // (refreshActivePalette() alone only updates the stored palette
        // field — it does not repaint the keys already on screen).
        // With this, the Theme page selection shows on the next field
        // open at the latest. When nothing changed, the cheap else
        // branch is kept, so opening a field stays fast.
        val paletteBefore = activePalette
        val paletteAfter = refreshActivePalette()
        val themeChanged = paletteBefore != null && paletteBefore != paletteAfter
        if (!::rootContainer.isInitialized || rootContainer.childCount == 0 || modeChanged || themeChanged) {
            render()
        } else {
            // New field: top-bar state and suggestion content may both
            // have changed, so rebuild the single top bar.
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
            refreshTopBar()
        }
    }

    // ---------- theming ----------

    private var activePalette: KeyboardThemeManager.ThemePalette? = null
    private var pixelSansTypeface: Typeface? = null

    private fun getThemeMode(): String {
        // Fix 2 (theme): the STORED pick is authoritative and is never
        // overridden here. "premium" is only the fallback when nothing
        // was ever stored — and ensureStoredTheme() (called in onCreate)
        // has already written "dark" for pre-v2 users who never picked,
        // so the fallback only ever fires for genuinely new installs.
        // Premium follows the ANDROID SYSTEM night mode, not the host
        // app's dark mode: a dark chat app does not make Premium dark.
        // A user who wants a dark keyboard while the system is light
        // must pick Dark (not Premium / System) in the Theme page.
        return prefs.getString("theme_override", "premium") ?: "premium"
    }

    private fun refreshActivePalette(): KeyboardThemeManager.ThemePalette {
        val base = KeyboardThemeManager.resolvePalette(this, getThemeMode())
        // Part B (Theme page): layer the custom accent colour (only when the
        // "custom" theme is selected) and the liquid-glass opacity over the
        // resolved base palette. Opacity applies to every base theme.
        return KeyboardThemeManager.applyCustomAndGlass(
            base,
            getCustomThemeColor(),
            getKeyboardOpacityPercent()
        ).also {
            activePalette = it
        }
    }

    // Part B (Theme page): the custom colour only applies when the theme
    // mode is "custom". -1 (or unset) means "no colour picked" and leaves
    // the base palette untouched. Stored as an Int via SharedPreferences.
    private fun getCustomThemeColor(): Int? {
        if (getThemeMode() != KeyboardThemeManager.THEME_CUSTOM) return null
        val stored = prefs.getInt(KeyboardThemeManager.PREF_CUSTOM_THEME_COLOR, -1)
        return if (stored == -1) null else stored
    }

    // Part B (Theme page): keyboard translucency, 50..100 percent.
    // 100 (default) = fully opaque, i.e. the base palette unchanged.
    private fun getKeyboardOpacityPercent(): Int {
        return prefs.getInt(KeyboardThemeManager.PREF_KEYBOARD_OPACITY, 100)
            .coerceIn(50, 100)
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

    /**
     * Premium (AREA 1): the effective font style. When the user never picked
     * a font (no stored `font_style` pref) and the theme is Premium, the
     * default is "system" (regular) instead of "bold". A stored pick always
     * wins, for every theme.
     */
    private fun getFontStyle(): String {
        if (prefs.contains("font_style")) {
            return prefs.getString("font_style", "bold") ?: "bold"
        }
        return if (getThemeMode() == KeyboardThemeManager.THEME_PREMIUM) "system" else "bold"
    }

    private fun getKeyTypeface(): Typeface {
        return when (getFontStyle()) {
            "system" -> Typeface.DEFAULT
            "pixel_sans" -> getOrLoadPixelSansTypeface()
            else -> Typeface.DEFAULT_BOLD
        }
    }

    private fun toggleFontStyle() {
        val current = getFontStyle()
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

    private fun applyWindowChrome() {
        val win = window?.window
        win?.navigationBarColor = bgColor()
        // Premium (AREA 1): the decor view stays transparent so the rounded
        // top corners of the panel (applyPanelTopCorners) actually show the
        // app behind them instead of a square slab of keyboard colour.
        win?.decorView?.setBackgroundColor(Color.TRANSPARENT)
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

    /**
     * Premium (AREA 1) — PANEL TOP CORNERS (confirmed by Amr 2026-12-01):
     * rounds the TOP corners of the keyboard panel / root view itself
     * (18dp, topLeft/topRight only); bottom corners stay square/flush, as
     * normal for an IME. This is NOT the keys (they keep their own
     * pill radius, V3-fix1) and NOT the host app's message input field. Implemented by
     * painting the root background as a top-rounded GradientDrawable; the
     * window decor view is transparent (see applyWindowChrome) so the
     * square window does not show through the rounded corners. Child views
     * cannot overpaint the corners: every key background is inset >= 3dp
     * and the root padding is 4dp.
     */
    private fun applyPanelTopCorners() {
        val r = dpF(PANEL_TOP_RADIUS_DP.toFloat())
        rootContainer.background = GradientDrawable().apply {
            setColor(bgColor())
            cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
        }
    }

    private fun render() {
        refreshActivePalette()
        applyWindowChrome()
        keyPopupManager?.applyTheme()
        keyPopupManager?.isEnabled = prefs.getBoolean("key_popup_preview", true)
        rootContainer.removeAllViews()
        applyPanelTopCorners()
        rootContainer.setPadding(dp(4), dp(4), dp(4), dp(6))

        topBarContainer = buildTopBar()
        rootContainer.addView(topBarContainer)

        // Part B (Theme page): optional quick-emoji strip, above the key rows
        // (same render() spot where the number row is gated below, in the
        // Mode.LETTERS branch). Only in LETTERS mode — it would be redundant
        // above the full emoji panel / clipboard / numbers views. Default off.
        // Note: refreshAfterShiftAutoOff() also re-adds this strip
        // (coordinator fix, 2026-11-30), so it survives shift auto-off.
        if (showEmojiRow() && isEmojiAllowedForCurrentField() && currentMode == Mode.LETTERS) {
            rootContainer.addView(buildEmojiRow())
        }

        when (currentMode) {
            Mode.CLIPBOARD -> rootContainer.addView(buildClipboardPanel())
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

        if (currentMode != Mode.CLIPBOARD && currentMode != Mode.NUMBERS && currentMode != Mode.SYMBOLS) {
            rootContainer.addView(buildBottomRow())
        }
    }

    // Fix 2: ONE refresh for the ONE top bar. The v2 split had
    // refreshToolbar() + refreshSuggestions() rebuilding two rows
    // independently; the single row is rebuilt whole, exactly like
    // the pre-v2 refreshTopBar() (replace in place in rootContainer).
    private fun refreshTopBar() {
        if (!::topBarContainer.isInitialized || !::rootContainer.isInitialized) return
        val index = rootContainer.indexOfChild(topBarContainer)
        if (index < 0) return
        val newBar = buildTopBar()
        rootContainer.removeViewAt(index)
        rootContainer.addView(newBar, index)
        topBarContainer = newBar
    }

    // Rebuilds only the top bar and the letter/number rows (for shift-state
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
        if (showEmojiRow() && isEmojiAllowedForCurrentField()) {
            rootContainer.addView(buildEmojiRow(), insertAt++)
        }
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
        // AREA 3: never open the emoji panel in a gated field type
        // (password / number / phone / email) — stay in the current mode.
        if (mode == Mode.EMOJI && !isEmojiAllowedForCurrentField()) return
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

    // ---------- top bar: ONE single row (Fix 2) ----------
    //
    // Amr's correction (2026-12-01): the v2 two-row split was wrong.
    // The bar is ONE row again, 50dp at Normal (V3-fix1).
    // V3 (2026-12-01): mic on the LEFT, suggestions in the middle,
    // clipboard + settings on the RIGHT; the emoji icon is removed
    // from this row (emoji stays on the bottom row + emoji panel):
    //   [ mic | suggestions (scrolling) | fade | clipboard settings ]
    //
    // How the old overlap bug is fixed properly this time (no overlay,
    // no hard-coded 145dp):
    //   * The row is a plain horizontal LinearLayout — NOT a FrameLayout
    //     overlay. The suggestion scroll area is a HorizontalScrollView
    //     with layout weight 1, so its width is MEASURED by the layout:
    //     screen width minus the two fixed icon clusters. It physically
    //     cannot extend under the icons, because it ends where they begin.
    //   * The icon clusters are 40dp touch targets + 8dp gaps (1 mic on
    //     the left, 2 icons on the right) plus the row's 6dp padding —
    //     that is the measured reserve, not a guessed constant.
    //   * The fade is the scroll view's OWN horizontal fading edge
    //     (28dp, SUGGESTION_FADE_WIDTH_DP), drawn by Android over the
    //     scroll content at the edge nearest the icons. It appears
    //     whenever the suggestion content is wider than the area — i.e.
    //     exactly when a word would otherwise run into the icons — and
    //     is invisible when everything fits, so there is no ghosting.
    //   * The scroll container's end padding is one fade width (28dp),
    //     so the last chip can be scrolled fully clear of the fade and
    //     is never left half-faded forever.
    //   * Chips keep the v2 pill style and ellipsize (maxWidth 1/3 of
    //     the screen), so a long word is cut with "…" inside its chip
    //     instead of sliding under an icon.
    //
    // Integration (Amr: "strip looks stuck on top of the keyboard"):
    //   * The row has NO background of its own — it is transparent, so
    //     the root container's top-rounded keyboard background
    //     (applyPanelTopCorners, 18dp) shows straight through. There is
    //     no separate white/light band and no divider line between the
    //     bar and the keys: the bar IS the top of the keyboard.
    //   * The icon cluster alone gets a solid bgColor() background
    //     (== keyboardBg in every palette) so nothing can ever show
    //     through behind the icons; same colour as the root, so no edge.
    //   * No extra top margin/padding between the bar and the number
    //     row: the bar is the first child of rootContainer, the number
    //     row follows immediately. The root's 4dp top padding is the
    //     panel edge (needed for the rounded corners), not a separator.
    //   * topBarBg / suggestionBarBg stay in the palette (both equal
    //     keyboardBg in every palette) but the single row no longer
    //     paints them as separate bands.
    //
    // Voice / clipboard keep the pre-v2 full-row behaviour: while voice
    // typing the whole row is the voice bar; in Clipboard mode the
    // whole row is the clipboard header. In every other mode the row
    // is always present with the same height (empty suggestion area
    // when there is nothing to suggest), so the keyboard never jumps.

    private fun buildTopBar(): ViewGroup {
        if (isVoiceListening) {
            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(getTopBarHeightDp())
                )
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), 0, dp(6), 0)
                addView(buildVoiceTypingBar())
            }
        }

        if (currentMode == Mode.CLIPBOARD) {
            return LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(getTopBarHeightDp())
                )
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(6), 0, dp(6), 0)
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

        // The single row: suggestions left, icons right, same row.
        // LTR is forced (as in the pre-v2 overlay) so the icons stay on
        // the right in both English and Arabic.
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(getTopBarHeightDp())
            )
            // No background: the root's top-rounded keyboard background
            // shows through — one keyboard, not a strip on top of one.
            setPadding(dp(6), 0, dp(6), 0)
        }

        // Suggestion area: weight 1, so its width is measured, never
        // guessed. It ends at the fade; the icons begin after it.
        val scroll = HorizontalScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            isHorizontalScrollBarEnabled = false
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            clipToPadding = false
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            isHorizontalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(SUGGESTION_FADE_WIDTH_DP))
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            // End padding = one fade width: the last chip can be scrolled
            // fully clear of the fade.
            setPadding(dp(2), 0, dp(SUGGESTION_FADE_WIDTH_DP), 0)
            clipToPadding = false
        }

        // Chips: leading media chips first, then contextual suggestions
        // (max 3 total, v2 pill style), then at most one word→emoji
        // slot — same chip-building logic as the v2 strip, minus the
        // strip itself. Engine call unchanged.
        val chips = mutableListOf<View>()
        if (!userStartedTyping && wordBuffer.isEmpty()) {
            val clipText = pendingClipText
            val shotUri = pendingScreenshotUri
            if (shotUri != null && pendingScreenshotTime > pendingClipTime) {
                chips.add(buildScreenshotChip(shotUri))
                if (!clipText.isNullOrBlank()) chips.add(buildCopiedTextChip(clipText))
            } else if (!clipText.isNullOrBlank()) {
                chips.add(buildCopiedTextChip(clipText))
                if (shotUri != null) chips.add(buildScreenshotChip(shotUri))
            }
        }
        val remaining = (3 - chips.size).coerceAtLeast(0)
        if (remaining > 0 && currentMode == Mode.LETTERS) {
            val typingContext = getActiveTypingContext()
            val activeTouchPoints = if (touchPointBuffer.size == typingContext.currentWord.length) {
                touchPointBuffer.toList()
            } else {
                emptyList()
            }
            Dictionary.getContextualSuggestions(
                currentWord = typingContext.currentWord,
                previousWords = typingContext.previousWords,
                isArabic = currentLang == Lang.AR,
                limit = 6,
                touchPoints = activeTouchPoints
            ).filter { !it.isEmoji }.take(remaining).forEachIndexed { index, item ->
                chips.add(suggestionChip(item, isPrimarySlot = (index == 0)))
            }
        }
        if (chips.size < 3 && currentMode == Mode.LETTERS && isEmojiAllowedForCurrentField()) {
            val currentWord = getActiveTypingContext().currentWord
            val emojiSuggestion = if (currentWord.isNotBlank()) {
                Dictionary.getEmojisForWord(currentWord, limit = 1).firstOrNull()
            } else null
            if (emojiSuggestion != null) {
                chips.add(
                    suggestionChip(
                        Dictionary.SuggestionItem(text = emojiSuggestion, isEmoji = true),
                        isPrimarySlot = false
                    )
                )
            }
        }
        chips.forEach { container.addView(it) }
        scroll.addView(container)

        // V3 (Amr, 2026-12-01): mic on the LEFT of the same row, and
        // clipboard + settings on the RIGHT. The emoji icon is REMOVED
        // from this row entirely — emoji access stays on the bottom row
        // (long-press the comma key) and in the emoji panel. Layout:
        //   [ mic | suggestions (fading) | clipboard  settings ]
        // The row is forced LTR, so mic stays left and the other two
        // stay right in both English and Arabic. The suggestion scroll
        // (weight 1) sits between the two fixed clusters, so its width
        // is measured by the layout and it physically cannot extend
        // under either cluster; the 28dp fading edge still fades a long
        // word out before the right-hand icons.
        val micCluster = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(bgColor())
        }
        micCluster.addView(topBarIconButton(R.drawable.ic_mic, "Voice Typing") { triggerVoiceInput() })
        row.addView(micCluster)
        row.addView(scroll)

        // Right-hand cluster, on the same row. Solid bgColor()
        // (== keyboardBg in every palette) so no suggestion can ever
        // show through behind an icon; same colour as the root, so the
        // cluster does not read as a separate band.
        val icons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(bgColor())
        }
        icons.addView(topBarIconButton(R.drawable.ic_clipboard, "Clipboard") { switchMode(Mode.CLIPBOARD) })
        icons.addView(topBarIconButton(R.drawable.ic_settings, "Settings") {
            val intent = android.content.Intent(this, MainActivity::class.java).apply {
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        })
        row.addView(icons)
        return row
    }

    // One toolbar icon: 24dp glyph on a 40dp touch target, 8dp gap to
    // the next icon. V3: three of these in total on the row (mic left,
    // clipboard + settings right) — the clusters' widths are measured
    // by the layout in buildTopBar(), never a hard-coded constant.
    private fun topBarIconButton(drawableResId: Int, contentDesc: String, onClick: () -> Unit): View {
        val touch = dp(40)
        val pad = dp(8)
        return ImageView(this).apply {
            setImageResource(drawableResId)
            setColorFilter(textColor())
            contentDescription = contentDesc
            scaleType = ImageView.ScaleType.FIT_CENTER
            setPadding(pad, pad, pad, pad)
            layoutParams = LinearLayout.LayoutParams(touch, touch).apply {
                marginEnd = dp(8)
            }
            applyKeyTouchBehavior(this, pressHighlightColor(), null, KEY_RADIUS_DP) { onClick() }
        }
    }

    // Max width of one suggestion chip: a third of the screen width, so a
    // long word ellipsizes inside its chip instead of running into the
    // icons. Recomputed on every rebuild, so rotation (which recreates
    // the input view) picks up the new width. The scroll view clips and
    // fades anything beyond the measured suggestion area anyway.
    private fun suggestionSlotMaxWidth(): Int {
        return (resources.displayMetrics.widthPixels / 3) - dp(12)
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


    private fun buildCopiedTextChip(text: String): View {
        val palette = currentPalette()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, dp(10), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply {
                setMargins(dp(3), dp(5), dp(3), dp(5))
            }
            // Area 2: pill in all layouts, like the suggestion chips.
            val normalBg: Drawable = roundedDrawable(palette.suggestionChipBg, PILL_RADIUS_DP)
            val pressedBg = roundedDrawable(pressHighlightColor(), PILL_RADIUS_DP)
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
            textSize = 13f
            isSingleLine = true
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxWidth = suggestionSlotMaxWidth()
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
        }
        container.addView(tv)

        container.setOnClickListener {
            container.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
            currentInputConnection?.commitText(text, 1)
            lastPastedClipText = text
            pendingClipText = null
            userStartedTyping = true
            refreshTopBar()
        }

        return container
    }

    private fun buildScreenshotChip(uri: Uri): View {
        val palette = currentPalette()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, dp(10), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply {
                setMargins(dp(3), dp(5), dp(3), dp(5))
            }
            // Area 2: pill in all layouts, like the suggestion chips.
            val normalBg: Drawable = roundedDrawable(palette.suggestionChipBg, PILL_RADIUS_DP)
            val pressedBg = roundedDrawable(pressHighlightColor(), PILL_RADIUS_DP)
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
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxWidth = suggestionSlotMaxWidth()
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
            text = emojiDisplayText(emoji)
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
                // AREA 3: single commitEmoji() path. Deliberate behaviour
                // change: no trailing space (old code committed "$emoji ").
                commitEmoji(emoji)
            }
        }
    }

    /**
     * Part B (Theme page): wrapper that makes buildCommonEmojiScroll() usable
     * as a standalone row. That function was dead code (defined, never called)
     * and returns a HorizontalScrollView sized (0 wide, weight 1) for a
     * horizontal parent — added directly to the vertical rootContainer it
     * would be 0 wide and invisible. Re-parenting its LayoutParams to
     * MATCH_PARENT x one key row high fixes that without touching the
     * function itself. The inner emoji TextViews commit the tapped emoji
     * (no trailing space, matching the original dead code) via
     * applyKeyTouchBehavior.
     */
    private fun buildEmojiRow(): View {
        val scroll = buildCommonEmojiScroll()
        scroll.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(getRowHeightDp())
        )
        return scroll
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
                text = emojiDisplayText(emoji)
                textSize = 18f
                includeFontPadding = false
                gravity = Gravity.CENTER
                setPadding(dp(10), 0, dp(10), 0)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT)
                applyKeyTouchBehavior(this, pressHighlightColor(), null, KEY_RADIUS_DP) {
                    // AREA 3: single commitEmoji() path (was a raw commitText
                    // with no word-buffer clearing and no covert check).
                    commitEmoji(emoji)
                }
            })
        }
        return HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
            addView(inner, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
    }

    // Area 2: pill chip in ALL layouts (not only Pixel Expressive), 16sp
    // regular (see getSuggestionFontSize), centred text, max one slot wide
    // with ellipsis. The first suggestion slot uses the primary palette
    // colours (suggestionPrimaryBg/Text) in every layout. Tap behaviour
    // is unchanged: the suggestion is applied only on an explicit tap —
    // no setComposingText(), no autocorrect.
    private fun suggestionChip(item: Dictionary.SuggestionItem, isPrimarySlot: Boolean = false): View {
        val palette = currentPalette()
        val usePrimaryHighlight = isPrimarySlot
        val tv = TextView(this).apply {
            text = if (item.isEmoji) emojiDisplayText(item.text) else item.text
            setTextColor(if (usePrimaryHighlight) palette.suggestionPrimaryText else textColor())
            setTypeface(getKeyTypeface(), Typeface.NORMAL)
            textSize = if (item.isEmoji) getEmojiFontSize() else getSuggestionFontSize()
            includeFontPadding = false
            isSingleLine = true
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.CENTER
            setPadding(dp(14), 0, dp(14), 0)
            minimumWidth = dp(48)
            maxWidth = suggestionSlotMaxWidth()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            ).apply {
                setMargins(dp(3), dp(5), dp(3), dp(5))
            }
        }

        // Use StateListDrawable for press highlight without blocking scroll gestures
        val normal: Drawable = roundedDrawable(
            if (usePrimaryHighlight) palette.suggestionPrimaryBg else palette.suggestionChipBg,
            PILL_RADIUS_DP
        )
        val pressed = roundedDrawable(pressHighlightColor(), PILL_RADIUS_DP)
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
            if (item.isEmoji) {
                // AREA 3: word→emoji chip (e.g. "love" → ❤️). Replaces the
                // typed word with the emoji — the same replace behaviour as
                // word chips — but commits via commitEmoji(): no trailing
                // space, no recordUsedWord() (an emoji is not a learned
                // word), and the covert check applies. No-op in gated fields.
                val lengthToDelete = if (ctx.currentWord.isNotEmpty()) ctx.currentWord.length else wordBuffer.length
                if (lengthToDelete > 0) {
                    currentInputConnection?.deleteSurroundingText(lengthToDelete, 0)
                }
                clearWordBuffers()
                commitEmoji(item.text)
                return@setOnClickListener
            }
            // Area 4: suggestion-chip tap — learned with the higher tap weight.
            Dictionary.recordUsedWord(item.text, ctx.prev1, ctx.prev2, fromSuggestionTap = true)
            lastCommittedWord = item.text
            val lengthToDelete = if (ctx.currentWord.isNotEmpty()) ctx.currentWord.length else wordBuffer.length
            if (lengthToDelete > 0) {
                currentInputConnection?.deleteSurroundingText(lengthToDelete, 0)
            }
            clearWordBuffers()
            currentInputConnection?.commitText("${item.text} ", 1)
            refreshTopBar()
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

    // ---------- clipboard panel with hidden covert effect toggles ----------

    // Premium (AREA 1): clipboard-panel stroke colour comes from the
    // palette (keyStroke), never a hard-coded hex. Falls back to the
    // secondary text colour if a palette ever leaves it null.
    private fun panelStrokeColor(): Int {
        return currentPalette().keyStroke ?: textSecondaryColor()
    }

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
                        setStroke(dp(1), panelStrokeColor())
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
                        setStroke(dp(1), panelStrokeColor())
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
                setStroke(dp(1), panelStrokeColor())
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
            else -> false
        }
        val effectTitle = when (effectKey) {
            "covert" -> "Covert Typing Engine"
            "math" -> "Math Magic Equation"
            "delete_peek" -> "Delete Peek Magic"
            "text_peek" -> "Universal Text Peek"
            "replace" -> "API Text Replace"
            else -> "Magic Effect"
        }
        val effectIconRes = when (effectKey) {
            "covert" -> R.drawable.ic_effect_covert
            "math" -> R.drawable.ic_effect_math
            "delete_peek" -> R.drawable.ic_effect_delete_peek
            "text_peek" -> R.drawable.ic_effect_text_peek
            "replace" -> R.drawable.ic_effect_replace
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
            setBackgroundColor(currentPalette().dividerColor)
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
                            setStroke(dp(1), panelStrokeColor())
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
                        title = "Spacebar Double-Tap Trigger",
                        subtitle = "Double space triggers secret word capture",
                        isChecked = covertManager.stealthSpacebarTrigger
                    ) {
                        covertManager.stealthSpacebarTrigger = it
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
                setStroke(dp(1), panelStrokeColor())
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
                setStroke(dp(1), panelStrokeColor())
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
                        setStroke(dp(1), panelStrokeColor())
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
                        setStroke(dp(1), panelStrokeColor())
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
                        setStroke(dp(1), panelStrokeColor())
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
                    val strokeColor = if (isSelectedTab) accentColor() else (panelStrokeColor())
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
        }
        val fontSize = when {
            isEmoji -> getEmojiFontSize()
            isLetterRow -> getLetterFontSize()
            else -> getSymbolFontSize()
        }
        keys.forEach { k ->
            val display = if (applyShift && (shiftOn || capsLock)) k.uppercase() else k
            row.addView(makeKey(display, weight = 1f, fontSize = fontSize, totalUnits = 10f) {
                when {
                    isEmoji -> commitEmoji(display)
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
                    totalUnits = 10f,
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
                    totalUnits = 10f,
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
                    totalUnits = 10f,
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
        // Premium (AREA 1): 11-unit grid — spacer 0.5 + 10 digits + spacer
        // 0.5, so the digits sit centred under the letter rows.
        row.addView(spacer(0.5f))
        KeyboardLayoutData.arabicNumberRow.forEach { num ->
            row.addView(makeKey(num, weight = 1f, fontSize = getLetterFontSize(label = num), totalUnits = 11f) {
                commitSymbol(num)
            })
        }
        row.addView(spacer(0.5f))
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
        // Premium (AREA 1): row 1 is centred on the 11-unit grid — spacer
        // 0.5 + 11 letters at 0.95 each + spacer 0.5 (weights are relative,
        // so the 11.45 total normalises). Row 0 keeps 11 x 1.0.
        val isStaggeredRow = rowIndex == 1
        val letterWeight = if (isStaggeredRow) 0.95f else 1f
        if (isStaggeredRow) row.addView(spacer(0.5f))
        keys.forEachIndexed { index, letter ->
            val hint = hints.getOrNull(index)
            // gridX is the key-centre x in SpatialDecoder's frame (see
            // PREMIUM_NOTES.md): visual centre minus 0.5, because the
            // decoder's key centres sit at integers (row 0: 0..10).
            // Row 1: 0.5 + index*0.95 + 0.475 - 0.5 = 0.475 + 0.95*index.
            // Row 0: index + 0.5 - 0.5 = index (unchanged).
            val gridX = if (isStaggeredRow) 0.475f + 0.95f * index else index.toFloat()
            row.addView(
                makeKey(
                    label = letter,
                    weight = letterWeight,
                    fontSize = getLetterFontSize(label = letter),
                    totalUnits = 11f,
                    hint = hint,
                    onLongClick = hint?.let { h -> { commitSymbol(h) } },
                    gridX = gridX,
                    gridY = rowIndex.toFloat(),
                    onTapWithTouchPoint = { tp -> commitLetter(letter, tp) }
                ) {
                    commitLetter(letter)
                }
            )
        }
        if (isStaggeredRow) row.addView(spacer(0.5f))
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
        // Premium (AREA 1): 11-unit grid — spacer 0.5 + 10 letters at 0.9
        // each + backspace 1.5 (= 11.0). Backspace is usable now, and the
        // row is centred.
        row.addView(spacer(0.5f))
        keys.forEachIndexed { index, letter ->
            val hint = hints.getOrNull(index)
            // gridX in SpatialDecoder's frame (see PREMIUM_NOTES.md):
            // 0.5 + index*0.9 + 0.45 - 0.5 = 0.45 + 0.9*index.
            val gridX = 0.45f + 0.9f * index
            row.addView(
                makeKey(
                    label = letter,
                    weight = 0.9f,
                    fontSize = getLetterFontSize(label = letter),
                    totalUnits = 11f,
                    hint = hint,
                    onLongClick = hint?.let { h -> { commitSymbol(h) } },
                    gridX = gridX,
                    gridY = 2f,
                    onTapWithTouchPoint = { tp -> commitLetter(letter, tp) }
                ) {
                    commitLetter(letter)
                }
            )
        }
        row.addView(makeBackspaceKey(weight = 1.5f))
        return row
    }

    // Premium (AREA 1): getSymbolsRowHeightDp() (row x 1.25) is DELETED —
    // symbols rows now use the letter row height, like every other row.

    private fun makeNumpadToggleKey(weight: Float = 1f): View {
        val radius = SPECIAL_RADIUS_DP
        val resting = keyBackground(specialKeyColor(), radius, showStroke = false)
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
        val resting = keyBackground(specialKeyColor(), radius, showStroke = false)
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
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getRowHeightDp()))
            clipChildren = false
            clipToPadding = false
        }
        val keys = if (symbolsPage == 1) KeyboardLayoutData.symbolsPage1Row0 else KeyboardLayoutData.symbolsPage2Row0
        keys.forEach { rawKey ->
            row.addView(makeKey(rawKey, weight = 1f, fontSize = getSymbolFontSize(), totalUnits = 10f) {
                if (symbolsPage == 1) commitLetter(rawKey) else commitSymbol(rawKey)
            })
        }
        return row
    }

    private fun buildSymbolsRow1(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getRowHeightDp()))
            clipChildren = false
            clipToPadding = false
        }
        val keys = if (symbolsPage == 1) KeyboardLayoutData.symbolsPage1Row1 else KeyboardLayoutData.symbolsPage2Row1
        keys.forEach { rawKey ->
            row.addView(makeKey(rawKey, weight = 1f, fontSize = getSymbolFontSize(), totalUnits = 10f) {
                commitSymbol(rawKey)
            })
        }
        return row
    }

    private fun buildSymbolsRow2(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getRowHeightDp()))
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
            row.addView(makeKey(k, weight = 1f, fontSize = getSymbolFontSize(), totalUnits = 10f) {
                commitSymbol(k)
            })
        }

        row.addView(makeBackspaceKey(weight = 1.5f))
        return row
    }

    private fun buildSymbolsBottomRow(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getRowHeightDp()))
            clipChildren = false
            clipToPadding = false
        }
        // 1. ABC Key
        // Premium (AREA 1): exactly the letters bottom-row weights
        // (was ABC 1.4 / space 4.2 / Enter 1.4).
        row.addView(make123Key("ABC", weight = 1.5f) {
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
        row.addView(makeSpaceKey(spaceLabel, weight = 4f))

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
        row.addView(makeEnterKey(weight = 1.5f))
        return row
    }

    private fun buildEmojiPanel(): LinearLayout {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        // 1. Category bar (40dp). AREA 3: tabs are transparent — no solid
        // accent background on the selected tab (Area 1 tab style); the
        // selected tab is marked by a 2dp accent underline instead.
        emojiCategoryUnderlines.clear()
        val catBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(EMOJI_CATEGORY_BAR_DP))
            setPadding(dp(2), 0, dp(2), 0)
        }
        KeyboardLayoutData.emojiCategoryIcons.forEach { (icon, catName) ->
            val isSelected = (catName == currentEmojiCategory)
            val tab = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
                    setMargins(dp(1), 0, dp(1), 0)
                }
            }
            val iconView = TextView(this).apply {
                text = emojiDisplayText(icon)
                textSize = 18f
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            }
            tab.addView(iconView)
            val underline = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(EMOJI_CATEGORY_UNDERLINE_DP))
                setBackgroundColor(if (isSelected) accentColor() else Color.TRANSPARENT)
            }
            tab.addView(underline)
            emojiCategoryUnderlines[catName] = underline
            applyKeyTouchBehavior(tab, pressHighlightColor(), null, KEY_RADIUS_DP) {
                // AREA 3: a category tap rebuilds only the grid in place —
                // never render(), so the scroll position is preserved.
                if (catName != currentEmojiCategory) {
                    emojiPanelScrollY = emojiPanelScrollView?.scrollY ?: 0
                    currentEmojiCategory = catName
                    refreshEmojiGrid()
                }
            }
            catBar.addView(tab)
        }
        panel.addView(catBar)

        // 2. Single vertical-scrolling grid, categories in natural order.
        // AREA 3: replaces the old 3 horizontally-scrolling rows whose
        // round-robin order (i % 3) scrambled the category sequence.
        val grid = GridLayout(this).apply {
            columnCount = EMOJI_GRID_COLUMNS
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER_HORIZONTAL
            )
        }
        emojiPanelGrid = grid
        populateEmojiGrid(grid)
        val scrollView = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp((EMOJI_CELL_DP + EMOJI_CELL_MARGIN_DP * 2) * EMOJI_GRID_VISIBLE_ROWS)
            )
            addView(grid)
        }
        emojiPanelScrollView = scrollView
        panel.addView(scrollView)
        // Restore the saved scroll position after layout (category taps and
        // render() rebuilds alike).
        scrollView.post { scrollView.scrollTo(0, emojiPanelScrollY) }

        return panel
    }

    /**
     * AREA 3: (re)populates the emoji grid for the current category and
     * refreshes the category-bar underlines, without rebuilding the panel
     * or resetting scroll. Called on category tap; buildEmojiPanel() calls
     * populateEmojiGrid() directly for the initial build.
     */
    private fun refreshEmojiGrid() {
        val grid = emojiPanelGrid ?: return
        populateEmojiGrid(grid)
        for ((catName, underline) in emojiCategoryUnderlines) {
            underline.setBackgroundColor(if (catName == currentEmojiCategory) accentColor() else Color.TRANSPARENT)
        }
        emojiPanelScrollView?.post { emojiPanelScrollView?.scrollTo(0, emojiPanelScrollY) }
    }

    private fun populateEmojiGrid(grid: GridLayout) {
        val emojis = KeyboardLayoutData.emojiCategoryData[currentEmojiCategory]
            ?: KeyboardLayoutData.emojiCategoryData["Smileys"]
            ?: emptyList()
        grid.removeAllViews()
        emojis.forEachIndexed { index, em ->
            val params = GridLayout.LayoutParams(
                GridLayout.spec(index / EMOJI_GRID_COLUMNS),
                GridLayout.spec(index % EMOJI_GRID_COLUMNS)
            ).apply {
                width = dp(EMOJI_CELL_DP)
                height = dp(EMOJI_CELL_DP)
                setMargins(
                    dp(EMOJI_CELL_MARGIN_DP),
                    dp(EMOJI_CELL_MARGIN_DP),
                    dp(EMOJI_CELL_MARGIN_DP),
                    dp(EMOJI_CELL_MARGIN_DP)
                )
            }
            grid.addView(makeEmojiKey(em), params)
        }
    }

    private fun makeEmojiKey(emoji: String): TextView {
        // AREA 3: 42dp cell, same key background as letter keys.
        val resting = keyBackground(keyColor(), KEY_RADIUS_DP)
        return TextView(this).apply {
            text = emojiDisplayText(emoji)
            textSize = getEmojiFontSize()
            gravity = Gravity.CENTER
            background = resting
            applyKeyTouchBehavior(this, pressHighlightColor(), resting, KEY_RADIUS_DP) {
                commitEmoji(emoji)
            }
        }
    }

    private fun buildBottomRow(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getRowHeightDp()))
        }
        // Premium (AREA 1): one grid per language — the bottom-row weights
        // never change between layout styles. English 1.5/1/1/4/1/1.5,
        // Arabic 1.5/1/1/5/1/1.5.
        val altW = 1.5f
        val sideW = 1f
        val enterW = 1.5f

        if (currentLang == Lang.AR && currentMode == Mode.LETTERS) {
            val arSpaceW = 5f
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
        val spaceW = 4f
        // Swipe left/right on the space bar to move the cursor through existing text.
        row.addView(makeSpaceKey(spaceLabel, weight = spaceW))

        row.addView(makeSpecialKey(".", weight = sideW) { commitPunctuationOrSpace(".") })
        row.addView(makeEnterKey(weight = enterW))

        return row
    }

    // ---------- dedicated numbers page (matching Gboard screenshot) ----------

    private fun buildNumbersView(): View {
        // Premium (AREA 1): the numbers page is one 4-row horizontal block:
        // a 1.25-wide math column (+ - * / as four separate 1-row keys) on
        // the left, and the 6.75-wide digit column on the right with rows
        // 1-3 plus row 4. Row 4's weights still sum to 8.0 internally
        // (ABC 1.25 + !?# 1.25 + 0 1.8 + , 0.85 + . 0.85 + = 0.85 +
        // Enter 1.15, was 1.35); it now renders inside the 6.75 column,
        // aligned under the digit rows, instead of spanning full width.
        // Trade-off, see PREMIUM_NOTES.md: a literal 4x1-row math column
        // needs 4 rows, so row 4 moved into the digit column.
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getRowHeightDp() * 4))
        }

        container.addView(buildMathOperatorColumn())

        // Right 4-row layout
        val rightLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 6.75f)
        }

        // Row 1: 1 2 3 %
        val r1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getRowHeightDp()))
        }
        r1.addView(makeNumberKey("1", weight = 1.8f) { commitLetter("1") })
        r1.addView(makeNumberKey("2", weight = 1.8f) { commitLetter("2") })
        r1.addView(makeNumberKey("3", weight = 1.8f) { commitLetter("3") })
        r1.addView(makeNumberSpecialKey("%", weight = 1.35f) { commitSymbol("%") })
        rightLayout.addView(r1)

        // Row 2: 4 5 6 \u2423
        val r2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getRowHeightDp()))
        }
        r2.addView(makeNumberKey("4", weight = 1.8f) { commitLetter("4") })
        r2.addView(makeNumberKey("5", weight = 1.8f) { commitLetter("5") })
        r2.addView(makeNumberKey("6", weight = 1.8f) { commitLetter("6") })
        r2.addView(makeNumberSpaceKey(weight = 1.35f))
        rightLayout.addView(r2)

        // Row 3: 7 8 9 \u232b
        val r3 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getRowHeightDp()))
        }
        r3.addView(makeNumberKey("7", weight = 1.8f) { commitLetter("7") })
        r3.addView(makeNumberKey("8", weight = 1.8f) { commitLetter("8") })
        r3.addView(makeNumberKey("9", weight = 1.8f) { commitLetter("9") })
        r3.addView(makeBackspaceKey(weight = 1.35f))
        rightLayout.addView(r3)

        // Row 4: ABC !?# 0 , . = \u21b5
        val r4 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getRowHeightDp()))
        }
        r4.addView(makeSpecialKey("ABC", weight = 1.25f) { switchMode(Mode.LETTERS) })
        val symbolToggleLabel = if (currentLang == Lang.AR) "!\u061f#" else "!?#"
        r4.addView(makeSpecialKey(symbolToggleLabel, weight = 1.25f) { switchMode(Mode.SYMBOLS) })
        r4.addView(makeNumberKey("0", weight = 1.8f) { commitLetter("0") })
        r4.addView(makeSpecialKey(",", weight = 0.85f) { commitPunctuationOrSpace(",") })
        r4.addView(makeSpecialKey(".", weight = 0.85f) { commitPunctuationOrSpace(".") })
        r4.addView(makeSpecialKey("=", weight = 0.85f) { commitSymbol("=") })
        r4.addView(makeEnterKey(weight = 1.15f))
        rightLayout.addView(r4)

        container.addView(rightLayout)

        return container
    }

    private fun buildMathOperatorColumn(): View {
        // Premium (AREA 1): four separate 1-row keys (+ - * /), each with
        // its own keyBackground (the 3dp inset gap between the boxes is the
        // divider). The old 2-row merged box and the fake scroll track are
        // deleted.
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1.25f)
        }

        listOf("+", "-", "*", "/").forEach { op ->
            val resting = keyBackground(specialKeyColor(), KEY_RADIUS_DP)
            val tv = TextView(this).apply {
                text = op
                gravity = Gravity.CENTER
                setTextColor(textColor())
                setTypeface(getKeyTypeface())
                textSize = 21f
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(getRowHeightDp()))
                background = resting
                applyKeyTouchBehavior(this, pressHighlightColor(), resting, KEY_RADIUS_DP) {
                    commitSymbol(op)
                }
            }
            col.addView(tv)
        }

        return col
    }

    private fun makeNumberKey(label: String, weight: Float, onClick: () -> Unit): TextView {
        val resting = keyBackground(keyColor(), KEY_RADIUS_DP, showStroke = false)
        return TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(textColor())
            setTypeface(getKeyTypeface())
            // Premium (AREA 1): digits use the letter size (was +3sp).
            textSize = getLetterFontSize()
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
            background = resting
            applyKeyTouchBehavior(this, pressHighlightColor(), resting, KEY_RADIUS_DP) { onClick() }
        }
    }

    private fun makeNumberSpecialKey(label: String, weight: Float, onClick: () -> Unit): TextView {
        val radius = SPECIAL_RADIUS_DP
        val resting = keyBackground(specialKeyColor(), radius, showStroke = false)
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

    private fun makeNumberSpaceKey(weight: Float): View {
        val radius = SPECIAL_RADIUS_DP
        val resting = keyBackground(specialKeyColor(), radius, showStroke = false)
        val container = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
            background = resting
        }
        val iv = ImageView(this).apply {
            setImageResource(R.drawable.ic_space_bar)
            setColorFilter(textColor())
            scaleType = ImageView.ScaleType.FIT_CENTER
            val iconSize = dp(20)
            layoutParams = FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER)
        }
        container.addView(iv)
        applyKeyTouchBehavior(container, pressHighlightColor(), resting, radius) {
            commitPunctuationOrSpace(" ")
        }
        return container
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
        val isCovert = covertManager.isCovertActive
        val keyBgColor = if (isCovert) accentColor() else specialKeyColor()
        val textCl = if (isCovert) enterIconColor() else textColor()
        val radius = SPECIAL_RADIUS_DP
        val resting = keyBackground(keyBgColor, radius, showStroke = false)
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
                    true
                }
                MotionEvent.ACTION_UP -> {
                    longPressHandler.removeCallbacks(longPressRunnable)
                    v.background = resting
                    if (!isLongPressed) {
                        onClick()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    longPressHandler.removeCallbacks(longPressRunnable)
                    v.background = resting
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
        totalUnits: Float? = null,
        onClick: () -> Unit
    ): View {
        val resting = keyBackground(keyColor(), KEY_RADIUS_DP, showStroke = false)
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
        val effectiveFontSize = computeEffectiveKeyFontSize(label, fontSize, isArabic, weight, totalUnits ?: if (isArabic) 11f else 10f)

        if (hint == null) {
            return TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                setTextColor(textColor())
                setTypeface(getKeyTypeface())
                textSize = effectiveFontSize
                // Premium (AREA 1): geometrically centred — no font
                // padding, no translationY lift on the main letter.
                includeFontPadding = false
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
                background = resting
                val relCallback: ((Float, Float) -> Unit)? = if (gridX != null && gridY != null && onTapWithTouchPoint != null) {
                    { relX, relY ->
                        val ch = label.firstOrNull()?.lowercaseChar() ?: ' '
                        onTapWithTouchPoint(SpatialDecoder.TouchPoint(ch, gridX + relX, gridY + relY))
                    }
                } else null
                applyKeyTouchBehavior(
                    this,
                    pressHighlightColor(),
                    resting,
                    KEY_RADIUS_DP,
                    popupLabel = label,
                    popupHint = null,
                    variations = variations,
                    defaultSelected = defaultSelected,
                    twoRowSplit = twoRowSplit,
                    onLongClick = onLongClick,
                    onTapWithRelativeOffset = relCallback
                ) { onClick() }
            }
        }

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
            includeFontPadding = false
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        container.addView(tvMain)

        val tvHint = TextView(this).apply {
            text = hint
            // Premium (AREA 1): 8sp hint, alpha 0.50, secondary colour.
            setTextColor(textSecondaryColor())
            alpha = 0.50f
            textSize = getHintFontSize(isArabic)
            setTypeface(Typeface.DEFAULT)
            includeFontPadding = false
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.RIGHT
            ).apply {
                topMargin = dp(if (isArabic) 3 else 2)
                rightMargin = dp(if (isArabic) 3 else 3)
            }
            // Underscore "_" is drawn at the bottom baseline of its font box; raise it into the top-right corner
            if (hint == "_") {
                translationY = -dpF(6f)
            }
        }
        container.addView(tvHint)

        val effectiveLongClick = onLongClick ?: {
            commitSymbol(hint)
        }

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
        val resting = keyBackground(specialKeyColor(), radius, showStroke = false)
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
        val resting = keyBackground(specialKeyColor(), radius, showStroke = false)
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
        val resting = keyBackground(specialKeyColor(), radius, showStroke = false)
        val container = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
            background = resting
        }
        val iv = ImageView(this).apply {
            setImageResource(R.drawable.ic_globe)
            setColorFilter(textColor())
            layoutParams = FrameLayout.LayoutParams(dp(ICON_GLYPH_DP), dp(ICON_GLYPH_DP), Gravity.CENTER)
        }
        container.addView(iv)
        applyKeyTouchBehavior(container, pressHighlightColor(), resting, radius) { onClick() }
        return container
    }

    private fun makeArabicCommaEmojiKey(weight: Float): View {
        val radius = SPECIAL_RADIUS_DP
        val resting = keyBackground(specialKeyColor(), radius, showStroke = false)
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
        val resting = keyBackground(specialKeyColor(), radius, showStroke = false)
        val container = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, weight)
            background = resting
        }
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
                topMargin = dp(2)
            }
        }
        container.addView(tvPeriod)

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
                topMargin = dp(3)
            }
        }
        container.addView(tvTashkeel)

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
    private fun getEnterActionType(editorInfo: EditorInfo? = null): EnterActionType {
        val info = editorInfo ?: currentActiveEditorInfo ?: currentInputEditorInfo ?: return EnterActionType.NEWLINE

        val inputType = info.inputType
        val imeOptions = info.imeOptions
        val typeVariation = inputType and android.text.InputType.TYPE_MASK_VARIATION
        val rawAction = imeOptions and EditorInfo.IME_MASK_ACTION

        val isMultiLineFlag = (inputType and android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE) != 0 ||
                (inputType and android.text.InputType.TYPE_TEXT_FLAG_IME_MULTI_LINE) != 0
        val isLongMessage = typeVariation == android.text.InputType.TYPE_TEXT_VARIATION_LONG_MESSAGE

        // If covert typing mode is actively on, handle any covert overrides for single-line inputs
        if (covertManager.isCovertActive) {
            when (covertManager.enterKeyBehavior) {
                "newline_only" -> return EnterActionType.NEWLINE
                "search_only" -> return EnterActionType.SEARCH
                "auto_effect" -> {
                    val requiresMultiLineEffect = covertManager.isCovertActive ||
                            covertManager.isMathEnabled ||
                            (covertManager.isTextPeekEnabled && (covertManager.textPeekMode == "line" || covertManager.textPeekMode == "cursor_line" || covertManager.textPeekMode == "last_word"))
                    if (requiresMultiLineEffect) {
                        return EnterActionType.NEWLINE
                    } else if (covertManager.isTextReplaceEnabled) {
                        return EnterActionType.SEARCH
                    }
                }
                // "auto_field" proceeds to standard field inspection below
            }
        }

        // 1. Search bar: identify genuine search bars vs random single-line text areas.
        // Checked BEFORE the multiline rule below \u2014 many AI/assistant "ask anything"
        // style search boxes (Google app, Google feed, some in-app search fields)
        // internally set the multi-line input flag so they can wrap longer queries,
        // even though they look like a single-line search bar. If the multiline
        // check ran first, those fields would always fall back to the newline icon
        // and never reach these search checks at all.
        val hintText = (info.hintText ?: "").toString().lowercase()
        val actionLabel = (info.actionLabel ?: "").toString().lowercase()
        val fieldName = (info.fieldName ?: "").lowercase()
        val privateIme = (info.privateImeOptions ?: "").lowercase()
        val packageName = (info.packageName ?: "").lowercase()

        // Explicit IME action search set by the app developer
        val isExplicitSearchAction = rawAction == EditorInfo.IME_ACTION_SEARCH ||
                info.actionId == EditorInfo.IME_ACTION_SEARCH

        // Search variations defined by Android SDK
        val isSearchVariation = typeVariation == android.text.InputType.TYPE_TEXT_VARIATION_FILTER ||
                typeVariation == 0xa0 // TYPE_TEXT_VARIATION_WEB_SEARCH_QUERY

        // Dedicated search widgets / launcher search bars (e.g. Google Search App, Pixel Launcher)
        val isGoogleSearchApp = packageName.contains("googlequicksearchbox") ||
                packageName.contains(".apps.search") ||
                packageName.contains("searchwidget")

        // Search field by view ID (standard Android SearchView uses R.id.search_src_text, search_bar, etc.)
        val isSearchFieldId = fieldName.contains("search") ||
                fieldName.contains("query") ||
                fieldName.contains("find")

        // Clean regex for standalone search phrases in hint or actionLabel (avoids matching "task", "flask", etc.)
        val searchWordRegex = Regex("(?i)\\b(search|find|query|explore)\\b")
        val askWordRegex = Regex("(?i)\\bask\\s*(google|anything|whatever|something)?\\b")
        val arabicSearchMatch = hintText.contains("\u0628\u062d\u062b") || hintText.contains("\u0627\u0628\u062d\u062b") ||
                hintText.contains("\u0627\u0633\u0623\u0644") || hintText.contains("\u0627\u0633\u0627\u0644") ||
                actionLabel.contains("\u0628\u062d\u062b") || actionLabel.contains("\u0627\u0633\u0623\u0644") || actionLabel.contains("\u0627\u0633\u0627\u0644")

        val isSearchPrompt = searchWordRegex.containsMatchIn(hintText) ||
                searchWordRegex.containsMatchIn(actionLabel) ||
                askWordRegex.containsMatchIn(hintText) ||
                askWordRegex.containsMatchIn(actionLabel) ||
                arabicSearchMatch ||
                privateIme.contains("search")

        val isSearch = isExplicitSearchAction || isSearchVariation || isGoogleSearchApp || isSearchFieldId || isSearchPrompt
        if (isSearch) {
            return EnterActionType.SEARCH
        }

        // 2. Note-taking area, document editor, or multiline text area (anything not
        // already identified above as a search field). Enter always produces a
        // newline here \u2014 it must never show a Send icon either.
        if (isMultiLineFlag || isLongMessage) {
            return EnterActionType.NEWLINE
        }

        val hasNoEnterActionFlag = (imeOptions and EditorInfo.IME_FLAG_NO_ENTER_ACTION) != 0
        if (hasNoEnterActionFlag) {
            return EnterActionType.NEWLINE
        }

        // 3. Send action (e.g. Chat apps)
        val isSend = rawAction == EditorInfo.IME_ACTION_SEND ||
                info.actionId == EditorInfo.IME_ACTION_SEND ||
                typeVariation == android.text.InputType.TYPE_TEXT_VARIATION_SHORT_MESSAGE ||
                actionLabel.contains("send") ||
                actionLabel.contains("\u0625\u0631\u0633\u0627\u0644")
        if (isSend) {
            return EnterActionType.SEND
        }

        // 4. Go action (e.g. Browser URL bar)
        val isGo = rawAction == EditorInfo.IME_ACTION_GO ||
                info.actionId == EditorInfo.IME_ACTION_GO ||
                typeVariation == android.text.InputType.TYPE_TEXT_VARIATION_URI ||
                fieldName.contains("omnibox") || fieldName.contains("url_bar") ||
                actionLabel.contains("go") ||
                actionLabel.contains("\u0627\u0630\u0647\u0628")
        if (isGo) {
            return EnterActionType.GO
        }

        // 5. Next action (e.g. Form input field)
        val isNext = rawAction == EditorInfo.IME_ACTION_NEXT ||
                info.actionId == EditorInfo.IME_ACTION_NEXT ||
                actionLabel.contains("next") ||
                actionLabel.contains("\u0627\u0644\u062a\u0627\u0644\u064a")
        if (isNext) {
            return EnterActionType.NEXT
        }

        // 6. Previous action
        val isPrevious = rawAction == EditorInfo.IME_ACTION_PREVIOUS ||
                info.actionId == EditorInfo.IME_ACTION_PREVIOUS
        if (isPrevious) {
            return EnterActionType.PREVIOUS
        }

        // 7. Done action (e.g. Single-line form finish)
        val isDone = rawAction == EditorInfo.IME_ACTION_DONE ||
                info.actionId == EditorInfo.IME_ACTION_DONE ||
                actionLabel.contains("done") ||
                actionLabel.contains("\u062a\u0645")
        if (isDone) {
            return EnterActionType.DONE
        }

        // 8. Fallback for random text writing areas: normal Enter / Newline key
        return EnterActionType.NEWLINE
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

    /** V3-fix1: Enter has the SAME radius as every other key
     *  (KEY_RADIUS_DP, pill radius) — solid accent bg, white 24dp glyph.
     *  Drawn with a hand-built glyph (no bitmap assets). */
    private fun makeEnterKey(weight: Float): View {
        val resting = keyBackground(accentColor(), KEY_RADIUS_DP)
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
        applyKeyTouchBehavior(container, pressHighlightColor(), resting, KEY_RADIUS_DP) { handleEnter() }
        return container
    }

    /** Shift/caps-lock key drawn with a hand-built arrow glyph so it's crisp and sized to
     *  match the other icon keys (a plain unicode \u21e7 character renders tiny in most fonts). */
    private fun makeShiftKey(weight: Float): View {
        val active = shiftOn || capsLock
        // Premium (AREA 1): active shift is SOLID accent + white icon
        // (was the 0x46-alpha wash from the palette's shiftActiveBg).
        val bgColor = if (active) accentColor() else specialKeyColor()
        val radius = SPECIAL_RADIUS_DP
        val resting = keyBackground(bgColor, radius, showStroke = false)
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
        val resting = keyBackground(specialKeyColor(), radius, showStroke = false)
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
                                clearWordBuffers()
                                val tb = currentInputConnection?.getTextBeforeCursor(4000, 0)
                                covertManager.handleBackspace(tb)
                                refreshTopBar()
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
     *  space-bar cursor gesture found on most modern keyboards. Long-press activates secret Magic Force. */
    // Premium (AREA 1): the spacebar is BLANK by default. Only when the
    // `show_spacebar_label` pref is on does it show the language name, as
    // a tiny 11sp secondary label. Swipe-to-move-cursor and long-press
    // behaviour are unchanged.
    private fun makeSpaceKey(label: String, weight: Float): View {
        val radius = SPECIAL_RADIUS_DP
        val resting = keyBackground(spacebarColor(), radius, showStroke = false)
        val pressedBg = keyBackground(pressHighlightColor(), radius)
        val tv = TextView(this).apply {
            text = if (showSpacebarLabel()) label else ""
            gravity = Gravity.CENTER
            setTextColor(textSecondaryColor())
            setTypeface(getKeyTypeface())
            textSize = 11f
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
                if (covertManager.stealthSpacebarTrigger) {
                    covertManager.toggleCovert()
                    tv.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
                    render()
                } else {
                    // Activate Drag Selection Mode for extending text selection in all directions
                    isSelectionMode = true
                    tv.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS, HapticFeedbackConstants.FLAG_IGNORE_GLOBAL_SETTING)
                }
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
                    if (!isDragging && !isLongPressed) {
                        commitPunctuationOrSpace(" ")
                    } else if (wordBuffer.isNotEmpty() && isDragging) {
                        // Cursor was moved away from the word being typed - drop the in-progress
                        // suggestion buffer rather than keep suggesting against stale text.
                        clearWordBuffers()
                        refreshTopBar()
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    longPressHandler.removeCallbacks(longPressRunnable)
                    v.background = resting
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
     *  edge-to-edge cell (so the touch target has zero dead space), while only the painted
     *  box is shrunk inward to create the visible gap between keys. */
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
        val base = roundedDrawable(color, radiusDp, stroke)
        // V3-fix1: shadow is OFF (KEY_SHADOW_DP = 0) — Gboard / PixelBoard
        // Belka keys are flat; the screenshot shows no shadow strip.
        // The layer code below is kept but with 0dp inset the shadow
        // layer is fully covered by the face. Skipped for transparent keys.
        val useShadow = color != Color.TRANSPARENT
        val shadow = if (useShadow) {
            GradientDrawable().apply {
                setColor(if (isDarkMode()) Color.argb(90, 0, 0, 0) else Color.argb(40, 0, 0, 0))
                cornerRadius = dp(radiusDp).toFloat()
            }
        } else null
        // Premium (AREA 1): wire getGlassHighlightColor() in — a 1dp soft
        // white top highlight on the key, only while liquid-glass
        // translucency is active (opacity < 100) and the key is not
        // transparent. minSdk 24, so LayerDrawable.setLayerGravity /
        // setLayerHeight (API 23+) are safe.
        val useGlassHighlight = getKeyboardOpacityPercent() < 100 && color != Color.TRANSPARENT
        val drawable: Drawable = if (shadow == null && !useGlassHighlight) {
            base
        } else {
            val layers = mutableListOf<Drawable>()
            if (shadow != null) layers.add(shadow)
            layers.add(base)
            if (useGlassHighlight) {
                layers.add(GradientDrawable().apply {
                    setColor(KeyboardThemeManager.getGlassHighlightColor())
                })
            }
            LayerDrawable(layers.toTypedArray()).apply {
                if (shadow != null) {
                    setLayerInset(0, 0, dp(KEY_SHADOW_DP), 0, 0)
                    setLayerInset(1, 0, 0, 0, dp(KEY_SHADOW_DP))
                }
                if (useGlassHighlight) {
                    // The highlight is always the last layer added.
                    val highlightIndex = layers.size - 1
                    setLayerGravity(highlightIndex, Gravity.TOP)
                    setLayerHeight(highlightIndex, dp(1))
                    setLayerInset(
                        highlightIndex,
                        dp(radiusDp / 2),
                        0,
                        dp(radiusDp / 2),
                        if (shadow != null) dp(KEY_SHADOW_DP) else 0
                    )
                }
            }
        }
        return InsetDrawable(drawable, dp(insetHDp), dp(insetVDp), dp(insetHDp), dp(insetVDp))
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
                    v.background = keyBackground(pressColor, radiusDp)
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
            if (TriggerManager.isDelayTriggerEnabled(this)) {
                TriggerManager.scheduleDelayTrigger(this, "Key Typed")
            }

            if (covertManager.isCovertActive) {
                val textBeforeCursor = currentInputConnection?.getTextBeforeCursor(4000, 0)
                val output = covertManager.processCommit(originalText, isLetter, textBeforeCursor)
                currentInputConnection?.commitText(output, 1)

                if (shiftOn && !capsLock && isLetter) {
                    shiftOn = false
                    refreshAfterShiftAutoOff()
                }
                return
            }

            currentInputConnection?.commitText(originalText, 1)
            if (isLetter) {
                wordBuffer.append(originalText.lowercase())
                if (originalText.length == 1) {
                    val ch = originalText[0].lowercaseChar()
                    val tp = touchPoint ?: run {
                        val center = SpatialDecoder.keyCenter(ch, currentLang == Lang.AR)
                        if (center != null) SpatialDecoder.TouchPoint(ch, center.first, center.second) else null
                    }
                    if (tp != null && touchPointBuffer.size + 1 == wordBuffer.length) {
                        touchPointBuffer.add(tp)
                    }
                }
            }

            if (shiftOn && !capsLock && isLetter) {
                shiftOn = false
                refreshAfterShiftAutoOff()
            } else {
                refreshTopBar()
            }
        } catch (e: Exception) {
            android.util.Log.e("CustomKeyboard", "Error in handleKeyCommit", e)
        }
    }

    private fun commitLetter(letter: String, touchPoint: SpatialDecoder.TouchPoint? = null) {
        if (letter.isEmpty()) return
        handleKeyCommit(letter, isLetter = true, touchPoint = touchPoint)
    }

    private fun commitSymbol(text: String) {
        if (text.isEmpty()) return
        try {
            if (text == "?" || text == "\u061f" || text == "!" || text == "." || text == ",") {
                commitPunctuationOrSpace(text)
                return
            }
            val ctx = getActiveTypingContext()
            if (ctx.currentWord.isNotEmpty()) {
                Dictionary.recordUsedWord(ctx.currentWord, ctx.prev1, ctx.prev2)
                lastCommittedWord = ctx.currentWord
            } else if (wordBuffer.isNotEmpty()) {
                val typed = wordBuffer.toString().trim()
                Dictionary.recordUsedWord(typed, ctx.prev1, ctx.prev2)
                lastCommittedWord = typed
            }
            handleKeyCommit(text, isLetter = false)
            if (wordBuffer.isNotEmpty()) clearWordBuffers()
            refreshTopBar()
        } catch (e: Exception) {
            android.util.Log.e("CustomKeyboard", "Error in commitSymbol", e)
        }
    }

    // Word boundaries no longer silently rewrite what was typed - suggestions are only ever
    // applied when the user explicitly taps a suggestion chip in the top bar.
    private fun commitPunctuationOrSpace(boundary: String) {
        if (boundary.isEmpty()) return
        try {
            val ctx = getActiveTypingContext()
            if (ctx.currentWord.isNotEmpty()) {
                Dictionary.recordUsedWord(ctx.currentWord, ctx.prev1, ctx.prev2)
                lastCommittedWord = ctx.currentWord
            } else if (wordBuffer.isNotEmpty()) {
                val typed = wordBuffer.toString().trim()
                Dictionary.recordUsedWord(typed, ctx.prev1, ctx.prev2)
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
            refreshTopBar()
        } catch (e: Exception) {
            android.util.Log.e("CustomKeyboard", "Error in commitPunctuationOrSpace", e)
        }
    }

    /**
     * AREA 3 (Emoji): the single commit path for every emoji entry point
     * (panel grid, emoji row strip, emojiChip, word→emoji suggestion chip,
     * legacy buildRow emoji rows). Behaviour:
     *  - gated on field type (no emoji in password / number / phone / email);
     *  - routes through handleKeyCommit(emoji, isLetter = false), so the
     *    existing covert-processing check applies unchanged (covert logic
     *    itself is NOT modified here);
     *  - commits via commitText(emoji, 1) — no setComposingText, no
     *    trailing space (deliberate change: emojiChip used to commit
     *    "$emoji "; panel/strip never did);
     *  - clears word buffers consistently (panel/strip previously did not).
     */
    private fun commitEmoji(emoji: String) {
        if (emoji.isEmpty()) return
        if (!isEmojiAllowedForCurrentField()) return
        handleKeyCommit(emoji, isLetter = false)
        clearWordBuffers()
        refreshTopBar()
    }

    private fun deleteChar() {
        notifyUserTypingAction()
        val ic = currentInputConnection ?: return

        // 1. Check if there is an active selection (e.g., Select All or highlighted text)
        val selectedText = ic.getSelectedText(0)
        if (!selectedText.isNullOrEmpty()) {
            val chunk = selectedText.toString()
            DeletePeekMemory.recordDeletedChunk(chunk, this, covertManager)
            if (covertManager.isCovertActive) {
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
            clearWordBuffers()
            refreshTopBar()
            return
        }

        // 2. Normal deletion: grapheme-aware (AREA 3). The old code fetched
        // 1 UTF-16 unit and deleted 1 unit, which split surrogate pairs /
        // ZWJ sequences / flags / skin tones in half, leaving a broken
        // half-emoji in the text. BreakIterator (UAX #29) finds the whole
        // grapheme cluster before the cursor; plain text still deletes
        // exactly 1 char. 32 units covers the longest realistic sequences
        // (4-person family 👨‍👩‍👧‍👦 is 11 units; keycap + VS16 is 3).
        val textBefore = ic.getTextBeforeCursor(32, 0)
        var deleteCount = 1
        var deletedCluster: String? = null
        if (!textBefore.isNullOrEmpty()) {
            val text = textBefore.toString()
            val it = BreakIterator.getCharacterInstance()
            it.setText(text)
            val end = it.last()
            val start = it.previous()
            if (end > start && start >= 0) {
                deleteCount = end - start
                deletedCluster = text.substring(start, end)
            }
            if (deletedCluster != null) {
                if (deletedCluster.length == 1) {
                    DeletePeekMemory.recordDeletedChar(deletedCluster[0], this, covertManager)
                } else {
                    DeletePeekMemory.recordDeletedChunk(deletedCluster, this, covertManager)
                }
            }
        }
        if (covertManager.isCovertActive) {
            val textBeforeCursor = ic.getTextBeforeCursor(4000, 0)
            covertManager.handleBackspace(textBeforeCursor)
        }
        val deleted = ic.deleteSurroundingText(deleteCount, 0)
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
        refreshTopBar()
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
        val textBefore = currentInputConnection?.getTextBeforeCursor(4000, 0)?.toString() ?: ""
        val textAfter = currentInputConnection?.getTextAfterCursor(1000, 0)?.toString() ?: ""
        if (covertManager.isMathEnabled) {
            val payload = covertManager.extractMathPayload(textBefore)
            if (payload != null) {
                TriggerManager.queueMathPayload(payload, this, covertManager)
            }
        }
        if (covertManager.isTextPeekEnabled) {
            val peekPayload = covertManager.extractTextPeekPayload(textBefore, textAfter)
            if (peekPayload != null) {
                TriggerManager.queueTextPeek(peekPayload, this, covertManager)
            }
        }
        if (covertManager.isCovertActive && covertManager.capturedSecretWord.isNotEmpty()) {
            TriggerManager.queueCovertWord(covertManager.capturedSecretWord, this, covertManager)
        }

        val ic = currentInputConnection
        val info = currentInputEditorInfo
        val actionType = getEnterActionType()

        if (TriggerManager.isEnterTriggerEnabled(this)) {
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
        refreshTopBar()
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
     * Replaces the configured placeholder (e.g. "--value--") in the active text field
     * with the remote data received from the API or pre-saved custom text.
     * If the placeholder is empty/blank, replaces ALL text in the writing area.
     * When triggered repeatedly, updates the previous replacement with the new value
     * instead of clearing or reversing the field.
     * Fully compatible with Calculator apps and custom fields where deleteSurroundingText is ignored.
     */
    private fun executeRemoteTextReplacement(cm: CovertManager): Boolean {
        val ic = currentInputConnection ?: return false
        val placeholder = cm.replacePlaceholder.trim()
        val replacement = cm.getEffectiveReplacementValue().trim()
        if (replacement.isEmpty()) return false

        val editorInfo = currentInputEditorInfo
        val pkg = (editorInfo?.packageName ?: "").lowercase()
        val isCalculator = pkg.contains("calculator") || pkg.contains("calc")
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

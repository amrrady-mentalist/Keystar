package com.example.customkeyboard

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import com.google.android.material.materialswitch.MaterialSwitch

/**
 * Dedicated Theme page (Part A).
 * All theme / layout / sizing controls moved here from MainActivity.
 * Pref keys, defaults and Toast messages match MainActivity's originals.
 * New prefs (not yet consumed by the service — see Part B):
 *   custom_theme_color (Int ARGB), keyboard_opacity_percent (Int 50-100),
 *   show_emoji_row (Boolean, default false).
 */
class ThemeActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private var isUpdatingThemeUi = false

    private lateinit var vThemePreview: LinearLayout
    private lateinit var tvPreviewKeyQ: TextView
    private lateinit var tvPreviewKeyW: TextView
    private lateinit var tvPreviewKeyE: TextView
    private lateinit var tvCustomColourPreview: TextView
    private lateinit var etCustomColourHex: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = getSharedPreferences("keyboard_prefs", Context.MODE_PRIVATE)
        // Fix 2 (theme): users who never picked a theme keep the dark
        // keyboard they had before v2 — see ensureStoredTheme().
        KeyboardThemeManager.ensureStoredTheme(prefs)
        val savedTheme = prefs.getString("theme_override", "premium")
        val targetMode = when (savedTheme) {
            "light" -> AppCompatDelegate.MODE_NIGHT_NO
            "pitch_black", "liquid_glass" -> AppCompatDelegate.MODE_NIGHT_YES
            "system", "material_you", "pixel_expressive", "custom", "premium" -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            else -> AppCompatDelegate.MODE_NIGHT_YES
        }
        if (delegate.localNightMode != targetMode) {
            delegate.localNightMode = targetMode
        }

        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_theme)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        vThemePreview = findViewById(R.id.vThemePreview)
        tvPreviewKeyQ = findViewById(R.id.tvPreviewKeyQ)
        tvPreviewKeyW = findViewById(R.id.tvPreviewKeyW)
        tvPreviewKeyE = findViewById(R.id.tvPreviewKeyE)
        tvCustomColourPreview = findViewById(R.id.tvCustomColourPreview)
        etCustomColourHex = findViewById(R.id.etCustomColourHex)

        setupThemeColour()
        setupTransparency()
        setupHeight()
        setupKeySize()
        setupFontStyle()
        setupRows()
        setupKeysAndLayout()
        updatePreview()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    // (1) Keyboard colour -------------------------------------------------
    private fun setupThemeColour() {
        val themeGroup = findViewById<RadioGroup>(R.id.themeRadioGroup)

        isUpdatingThemeUi = true
        val targetRadioId = when (prefs.getString("theme_override", "premium")) {
            "light" -> R.id.radioThemeLight
            "material_you" -> R.id.radioThemeMaterialYou
            "pixel_expressive" -> R.id.radioThemePixelExpressive
            "pitch_black" -> R.id.radioThemePitchBlack
            "liquid_glass" -> R.id.radioThemeLiquidGlass
            "system" -> R.id.radioThemeSystem
            "custom" -> R.id.radioThemeCustom
            "premium" -> R.id.radioThemePremium
            "dark" -> R.id.radioThemeDark
            else -> R.id.radioThemePremium
        }
        themeGroup.check(targetRadioId)
        updateCustomColourViews()
        isUpdatingThemeUi = false

        themeGroup.setOnCheckedChangeListener { _, checkedId ->
            if (isUpdatingThemeUi) return@setOnCheckedChangeListener
            val (value, mode) = when (checkedId) {
                R.id.radioThemeLight -> "light" to AppCompatDelegate.MODE_NIGHT_NO
                R.id.radioThemeDark -> "dark" to AppCompatDelegate.MODE_NIGHT_YES
                R.id.radioThemeMaterialYou -> "material_you" to AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                R.id.radioThemePixelExpressive -> "pixel_expressive" to AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                R.id.radioThemePitchBlack -> "pitch_black" to AppCompatDelegate.MODE_NIGHT_YES
                R.id.radioThemeLiquidGlass -> "liquid_glass" to AppCompatDelegate.MODE_NIGHT_YES
                R.id.radioThemeCustom -> "custom" to AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                R.id.radioThemePremium -> "premium" to AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                else -> "system" to AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
            val currentPref = prefs.getString("theme_override", "premium")
            if (currentPref != value) {
                isUpdatingThemeUi = true
                prefs.edit().putString("theme_override", value).apply()
                CustomKeyboardService.activeInstance?.refreshKeyboardSettings()
                if (delegate.localNightMode != mode) {
                    delegate.localNightMode = mode
                }
                Toast.makeText(this, "Appearance updated", Toast.LENGTH_SHORT).show()
                isUpdatingThemeUi = false
                updateCustomColourViews()
                updatePreview()
            } else {
                updatePreview()
            }
        }

        findViewById<Button>(R.id.btnPickCustomColour).setOnClickListener {
            showCustomColourDialog()
        }
    }

    private fun updateCustomColourViews() {
        val colour = prefs.getInt("custom_theme_color", DEFAULT_CUSTOM_COLOUR)
        tvCustomColourPreview.setBackgroundColor(colour)
        etCustomColourHex.setText(String.format("#%06X", 0xFFFFFF and colour))
    }

    private fun applyCustomColour(colour: Int) {
        prefs.edit()
            .putInt("custom_theme_color", colour)
            .putString("theme_override", "custom")
            .apply()
        CustomKeyboardService.activeInstance?.refreshKeyboardSettings()
        isUpdatingThemeUi = true
        findViewById<RadioGroup>(R.id.themeRadioGroup).check(R.id.radioThemeCustom)
        isUpdatingThemeUi = false
        if (delegate.localNightMode != AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM) {
            delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        updateCustomColourViews()
        updatePreview()
        Toast.makeText(this, "Custom colour saved", Toast.LENGTH_SHORT).show()
    }

    private fun showCustomColourDialog() {
        var selectedColour = prefs.getInt("custom_theme_color", DEFAULT_CUSTOM_COLOUR)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 32, 48, 16)
        }
        val hexInput = EditText(this).apply {
            hint = "#0B57D0"
            setText(String.format("#%06X", 0xFFFFFF and selectedColour))
        }
        val grid = GridLayout(this).apply {
            columnCount = 4
            rowCount = 3
        }
        val swatchViews = mutableListOf<View>()
        for (hex in PRESET_COLOURS) {
            val colour = Color.parseColor(hex)
            val swatch = Button(this).apply {
                text = ""
                setBackgroundColor(colour)
                layoutParams = GridLayout.LayoutParams().apply {
                    width = 120
                    height = 120
                    setMargins(8, 8, 8, 8)
                }
                setOnClickListener {
                    selectedColour = colour
                    for (v in swatchViews) v.alpha = 0.45f
                    alpha = 1.0f
                    hexInput.setText(hex)
                }
            }
            swatchViews.add(swatch)
            grid.addView(swatch)
        }
        container.addView(grid)
        container.addView(hexInput)
        AlertDialog.Builder(this)
            .setTitle("Choose a custom colour")
            .setView(container)
            .setPositiveButton("Use this colour") { _, _ ->
                val typed = hexInput.text.toString().trim()
                val colour = try {
                    Color.parseColor(if (typed.startsWith("#")) typed else "#$typed")
                } catch (_: IllegalArgumentException) {
                    Toast.makeText(this, "Enter a valid hex colour, e.g. #0B57D0", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                applyCustomColour(colour)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // (2) Transparency ----------------------------------------------------
    private fun setupTransparency() {
        val seekBar = findViewById<SeekBar>(R.id.sbKeyboardOpacity)
        val tvValue = findViewById<TextView>(R.id.tvOpacityValue)
        val saved = prefs.getInt("keyboard_opacity_percent", 100).coerceIn(50, 100)
        seekBar.progress = saved
        tvValue.text = "Opacity $saved%"
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val clamped = progress.coerceIn(50, 100)
                tvValue.text = "Opacity $clamped%"
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                val clamped = (seekBar?.progress ?: 100).coerceIn(50, 100)
                seekBar?.progress = clamped
                tvValue.text = "Opacity $clamped%"
                prefs.edit().putInt("keyboard_opacity_percent", clamped).apply()
                CustomKeyboardService.activeInstance?.refreshKeyboardSettings()
            }
        })
    }

    // (3) Height ----------------------------------------------------------
    private fun setupHeight() {
        val heightGroup = findViewById<RadioGroup>(R.id.heightRadioGroup)
        when (prefs.getString("keyboard_height", "normal")) {
            "compact" -> findViewById<RadioButton>(R.id.radioHeightCompact).isChecked = true
            "tall" -> findViewById<RadioButton>(R.id.radioHeightTall).isChecked = true
            "extra_tall" -> findViewById<RadioButton>(R.id.radioHeightExtraTall).isChecked = true
            else -> findViewById<RadioButton>(R.id.radioHeightNormal).isChecked = true
        }
        heightGroup.setOnCheckedChangeListener { _, checkedId ->
            val value = when (checkedId) {
                R.id.radioHeightCompact -> "compact"
                R.id.radioHeightTall -> "tall"
                R.id.radioHeightExtraTall -> "extra_tall"
                else -> "normal"
            }
            prefs.edit().putString("keyboard_height", value).apply()
            CustomKeyboardService.activeInstance?.refreshKeyboardSettings()
            Toast.makeText(this, "Keyboard height saved", Toast.LENGTH_SHORT).show()
        }
    }

    // (4) Key text size ---------------------------------------------------
    private fun setupKeySize() {
        val keySizeGroup = findViewById<RadioGroup>(R.id.keySizeRadioGroup)
        when (prefs.getString("key_font_size", "normal")) {
            "small" -> findViewById<RadioButton>(R.id.radioKeySmall).isChecked = true
            "large" -> findViewById<RadioButton>(R.id.radioKeyLarge).isChecked = true
            "extra_large" -> findViewById<RadioButton>(R.id.radioKeyExtraLarge).isChecked = true
            else -> findViewById<RadioButton>(R.id.radioKeyNormal).isChecked = true
        }
        keySizeGroup.setOnCheckedChangeListener { _, checkedId ->
            val value = when (checkedId) {
                R.id.radioKeySmall -> "small"
                R.id.radioKeyLarge -> "large"
                R.id.radioKeyExtraLarge -> "extra_large"
                else -> "normal"
            }
            prefs.edit().putString("key_font_size", value).apply()
            CustomKeyboardService.activeInstance?.refreshKeyboardSettings()
            Toast.makeText(this, "Key size saved", Toast.LENGTH_SHORT).show()
        }
    }

    // (5) Fonts -----------------------------------------------------------
    private fun setupFontStyle() {
        val fontStyleGroup = findViewById<RadioGroup>(R.id.fontStyleRadioGroup)
        // Premium (AREA 1): when no font was ever picked and the theme is
        // Premium, the effective default is "system" (regular) — mirror
        // CustomKeyboardService.getFontStyle().
        val effectiveFont = if (prefs.contains("font_style")) {
            prefs.getString("font_style", "bold")
        } else if ((prefs.getString("theme_override", "premium") ?: "premium") == "premium") {
            "system"
        } else {
            "bold"
        }
        when (effectiveFont) {
            "system" -> findViewById<RadioButton>(R.id.radioFontSystem).isChecked = true
            "pixel_sans" -> findViewById<RadioButton>(R.id.radioFontPixelSans)?.isChecked = true
            else -> findViewById<RadioButton>(R.id.radioFontBold).isChecked = true
        }
        fontStyleGroup.setOnCheckedChangeListener { _, checkedId ->
            val value = when (checkedId) {
                R.id.radioFontSystem -> "system"
                R.id.radioFontPixelSans -> "pixel_sans"
                else -> "bold"
            }
            prefs.edit().putString("font_style", value).apply()
            CustomKeyboardService.activeInstance?.refreshKeyboardSettings()
            val msg = when (value) {
                "system" -> getString(R.string.font_switched_system)
                "pixel_sans" -> getString(R.string.font_switched_pixel_sans)
                else -> getString(R.string.font_switched_bold)
            }
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }
    }

    // (6) Number row + (7) Emoji row --------------------------------------
    private fun setupRows() {
        val switchShowNumberRow = findViewById<MaterialSwitch>(R.id.switchShowNumberRow)
        switchShowNumberRow?.isChecked = prefs.getBoolean("show_number_row", true)
        switchShowNumberRow?.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("show_number_row", isChecked).apply()
            CustomKeyboardService.activeInstance?.refreshKeyboardSettings()
        }

        val switchShowEmojiRow = findViewById<MaterialSwitch>(R.id.switchShowEmojiRow)
        switchShowEmojiRow?.isChecked = prefs.getBoolean("show_emoji_row", false)
        switchShowEmojiRow?.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("show_emoji_row", isChecked).apply()
            CustomKeyboardService.activeInstance?.refreshKeyboardSettings()
        }
    }

    // (8) Keys & layout ---------------------------------------------------
    private fun setupKeysAndLayout() {
        val layoutStyleGroup = findViewById<RadioGroup>(R.id.layoutStyleRadioGroup)
        when (prefs.getString("keyboard_layout_style", KeyboardThemeManager.LAYOUT_CLASSIC)) {
            KeyboardThemeManager.LAYOUT_PIXEL_EXPRESSIVE ->
                findViewById<RadioButton>(R.id.radioLayoutPixelExpressive)?.isChecked = true
            else ->
                findViewById<RadioButton>(R.id.radioLayoutClassic)?.isChecked = true
        }
        layoutStyleGroup?.setOnCheckedChangeListener { _, checkedId ->
            val value = if (checkedId == R.id.radioLayoutPixelExpressive) {
                KeyboardThemeManager.LAYOUT_PIXEL_EXPRESSIVE
            } else {
                KeyboardThemeManager.LAYOUT_CLASSIC
            }
            prefs.edit().putString("keyboard_layout_style", value).apply()
            CustomKeyboardService.activeInstance?.refreshKeyboardSettings()
            Toast.makeText(this, "Keys layout updated", Toast.LENGTH_SHORT).show()
        }

        val keyShapeGroup = findViewById<RadioGroup>(R.id.keyShapeRadioGroup)
        when (prefs.getString("key_shape", KeyboardThemeManager.SHAPE_ROUNDED)) {
            KeyboardThemeManager.SHAPE_EXPRESSIVE_PILL ->
                findViewById<RadioButton>(R.id.radioShapeExpressivePill)?.isChecked = true
            KeyboardThemeManager.SHAPE_SHARP ->
                findViewById<RadioButton>(R.id.radioShapeSharp)?.isChecked = true
            else ->
                findViewById<RadioButton>(R.id.radioShapeRounded)?.isChecked = true
        }
        keyShapeGroup?.setOnCheckedChangeListener { _, checkedId ->
            val value = when (checkedId) {
                R.id.radioShapeExpressivePill -> KeyboardThemeManager.SHAPE_EXPRESSIVE_PILL
                R.id.radioShapeSharp -> KeyboardThemeManager.SHAPE_SHARP
                else -> KeyboardThemeManager.SHAPE_ROUNDED
            }
            prefs.edit().putString("key_shape", value).apply()
            CustomKeyboardService.activeInstance?.refreshKeyboardSettings()
            Toast.makeText(this, "Key shape updated", Toast.LENGTH_SHORT).show()
        }

        val switchShowKeyBorders = findViewById<MaterialSwitch>(R.id.switchShowKeyBorders)
        switchShowKeyBorders?.isChecked = prefs.getBoolean("show_key_borders", true)
        switchShowKeyBorders?.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("show_key_borders", isChecked).apply()
            CustomKeyboardService.activeInstance?.refreshKeyboardSettings()
        }

        // Premium (AREA 1): optional spacebar language label (default off).
        val switchShowSpacebarLabel = findViewById<MaterialSwitch>(R.id.switchShowSpacebarLabel)
        switchShowSpacebarLabel?.isChecked = prefs.getBoolean("show_spacebar_label", false)
        switchShowSpacebarLabel?.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("show_spacebar_label", isChecked).apply()
            CustomKeyboardService.activeInstance?.refreshKeyboardSettings()
        }

        val widthGroup = findViewById<RadioGroup>(R.id.widthRadioGroup)
        when (prefs.getString("button_width", "wide")) {
            "standard" -> findViewById<RadioButton>(R.id.radioWidthStandard).isChecked = true
            else -> findViewById<RadioButton>(R.id.radioWidthWide).isChecked = true
        }
        widthGroup.setOnCheckedChangeListener { _, checkedId ->
            val value = when (checkedId) {
                R.id.radioWidthStandard -> "standard"
                else -> "wide"
            }
            prefs.edit().putString("button_width", value).apply()
            CustomKeyboardService.activeInstance?.refreshKeyboardSettings()
            Toast.makeText(this, "Button width updated", Toast.LENGTH_SHORT).show()
        }

        val switchKeyPopup = findViewById<MaterialSwitch>(R.id.switchKeyPopupPreview)
        switchKeyPopup?.isChecked = prefs.getBoolean("key_popup_preview", true)
        switchKeyPopup?.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("key_popup_preview", isChecked).apply()
            CustomKeyboardService.activeInstance?.refreshKeyboardSettings()
        }
    }

    // Preview -------------------------------------------------------------
    private fun updatePreview() {
        try {
            val theme = prefs.getString("theme_override", "premium") ?: "premium"
            val palette = KeyboardThemeManager.resolvePalette(this, theme)
            vThemePreview.setBackgroundColor(palette.keyboardBg)
            val customColour = if (theme == "custom") {
                prefs.getInt("custom_theme_color", DEFAULT_CUSTOM_COLOUR)
            } else {
                null
            }
            for (key in listOf(tvPreviewKeyQ, tvPreviewKeyW)) {
                key.setBackgroundColor(palette.keyBg)
                key.setTextColor(palette.textPrimary)
            }
            // Accent sample key: custom colour when theme is "custom".
            tvPreviewKeyE.setBackgroundColor(customColour ?: palette.accentBg)
            tvPreviewKeyE.setTextColor(if (customColour != null) Color.WHITE else palette.accentText)
        } catch (_: Throwable) {
            // Preview must never crash the Theme page.
        }
    }

    companion object {
        private const val DEFAULT_CUSTOM_COLOUR: Int = 0xFF0B57D0.toInt()
        private val PRESET_COLOURS = listOf(
            "#0B57D0", "#A8C7FA", "#EA4335", "#FBBC04",
            "#34A853", "#7C4DFF", "#00ACC1", "#FF6D00",
            "#E91E63", "#212121", "#FFFFFF", "#000000"
        )
    }
}

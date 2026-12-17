package com.amrrady.keystar

import android.Manifest
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var covertManager: CovertManager
    private var versionTapCount = 0
    private var lastVersionTapTime = 0L
    private var isUpdatingThemeUi = false

    private val requestAudioPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { isGranted ->
        updateMicPermissionUi()
        if (isGranted) {
            Toast.makeText(this, "Microphone access granted for voice typing", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(this, "Microphone access denied", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = getSharedPreferences("keyboard_prefs", Context.MODE_PRIVATE)
        val savedTheme = prefs.getString("theme_override", "dark")
        val targetMode = when (savedTheme) {
            "light" -> AppCompatDelegate.MODE_NIGHT_NO
            "pitch_black", "liquid_glass" -> AppCompatDelegate.MODE_NIGHT_YES
            "system", "material_you", "pixel_expressive" -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            else -> AppCompatDelegate.MODE_NIGHT_YES
        }
        if (delegate.localNightMode != targetMode) {
            delegate.localNightMode = targetMode
        }

        super.onCreate(savedInstanceState)
        covertManager = CovertManager.getInstance(this)
        TriggerManager.init(this, covertManager)
        Dictionary.init(this)
        SelfDictionaryManager.init(this)

        setContentView(R.layout.activity_main)

        setupPublicUi()
        setupStealthTriggers()
    }

    override fun onResume() {
        super.onResume()
        TriggerManager.syncTriggersState(this)
        updateMicPermissionUi()
    }

    private fun setupPublicUi() {
        val btnEnable = findViewById<Button>(R.id.btnEnable)
        val btnSwitch = findViewById<Button>(R.id.btnSwitch)
        val themeGroup = findViewById<RadioGroup>(R.id.themeRadioGroup)
        val editSandbox = findViewById<EditText>(R.id.editSandbox)
        val btnClearSandbox = findViewById<Button>(R.id.btnClearSandbox)

        btnEnable.setOnClickListener {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        }

        btnSwitch.setOnClickListener {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.showInputMethodPicker()
        }

        isUpdatingThemeUi = true
        val targetRadioId = when (prefs.getString("theme_override", "dark")) {
            "light" -> R.id.radioThemeLight
            "material_you" -> R.id.radioThemeMaterialYou
            "pixel_expressive" -> R.id.radioThemePixelExpressive
            "pitch_black" -> R.id.radioThemePitchBlack
            "liquid_glass" -> R.id.radioThemeLiquidGlass
            "system" -> R.id.radioThemeSystem
            else -> R.id.radioThemeDark
        }
        themeGroup.check(targetRadioId)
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
                else -> "system" to AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
            val currentPref = prefs.getString("theme_override", "dark")
            if (currentPref != value) {
                isUpdatingThemeUi = true
                prefs.edit().putString("theme_override", value).apply()
                CustomKeyboardService.activeInstance?.refreshKeyboardSettings()
                if (delegate.localNightMode != mode) {
                    delegate.localNightMode = mode
                }
                Toast.makeText(this, "Appearance updated", Toast.LENGTH_SHORT).show()
                isUpdatingThemeUi = false
            }
        }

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

        val switchShowNumberRow = findViewById<MaterialSwitch>(R.id.switchShowNumberRow)
        switchShowNumberRow?.isChecked = prefs.getBoolean("show_number_row", true)
        switchShowNumberRow?.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("show_number_row", isChecked).apply()
            CustomKeyboardService.activeInstance?.refreshKeyboardSettings()
        }

        val switchShowKeyBorders = findViewById<MaterialSwitch>(R.id.switchShowKeyBorders)
        switchShowKeyBorders?.isChecked = prefs.getBoolean("show_key_borders", true)
        switchShowKeyBorders?.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("show_key_borders", isChecked).apply()
            CustomKeyboardService.activeInstance?.refreshKeyboardSettings()
        }

        val switchShowKeyHints = findViewById<MaterialSwitch>(R.id.switchShowKeyHints)
        switchShowKeyHints?.isChecked = prefs.getBoolean("show_key_hints", true)
        switchShowKeyHints?.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("show_key_hints", isChecked).apply()
            CustomKeyboardService.activeInstance?.refreshKeyboardSettings()
        }

        updateMicPermissionUi()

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

        val fontStyleGroup = findViewById<RadioGroup>(R.id.fontStyleRadioGroup)
        when (prefs.getString("font_style", "bold")) {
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

        val switchKeyPopup = findViewById<com.google.android.material.materialswitch.MaterialSwitch>(R.id.switchKeyPopupPreview)
        switchKeyPopup?.isChecked = prefs.getBoolean("key_popup_preview", true)
        switchKeyPopup?.setOnCheckedChangeListener { _, isChecked ->
            prefs.edit().putBoolean("key_popup_preview", isChecked).apply()
            CustomKeyboardService.activeInstance?.refreshKeyboardSettings()
        }

        val voiceTimeoutGroup = findViewById<RadioGroup>(R.id.voiceTimeoutRadioGroup)
        when (prefs.getInt("voice_typing_timeout_sec", 180)) {
            60 -> findViewById<RadioButton>(R.id.radioVoiceTimeout1m)?.isChecked = true
            300 -> findViewById<RadioButton>(R.id.radioVoiceTimeout5m)?.isChecked = true
            600 -> findViewById<RadioButton>(R.id.radioVoiceTimeout10m)?.isChecked = true
            else -> findViewById<RadioButton>(R.id.radioVoiceTimeout3m)?.isChecked = true
        }
        voiceTimeoutGroup?.setOnCheckedChangeListener { _, checkedId ->
            val seconds = when (checkedId) {
                R.id.radioVoiceTimeout1m -> 60
                R.id.radioVoiceTimeout5m -> 300
                R.id.radioVoiceTimeout10m -> 600
                else -> 180
            }
            prefs.edit().putInt("voice_typing_timeout_sec", seconds).apply()
            CustomKeyboardService.activeInstance?.refreshKeyboardSettings()
            Toast.makeText(this, "Voice timeout updated", Toast.LENGTH_SHORT).show()
        }

        btnClearSandbox.setOnClickListener {
            editSandbox.setText("")
        }

        updateMicPermissionUi()

        setupPersonalDictionaryUi()

        // Secret code trigger in public sandbox
        editSandbox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val text = s?.toString() ?: ""
                if (text.endsWith("*#0000#") || text.endsWith("*#covert#") || text.endsWith("..covert")) {
                    editSandbox.setText("")
                    openHiddenCovertMenu()
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })
    }

    private fun setupPersonalDictionaryUi() {
        val tvCount = findViewById<TextView>(R.id.tvPersonalDictCount)
        val btnManage = findViewById<Button>(R.id.btnManagePersonalDict)
        val btnBackup = findViewById<Button>(R.id.btnBackupPersonalDict)
        val btnRestore = findViewById<Button>(R.id.btnRestorePersonalDict)

        val updateCount = {
            val count = SelfDictionaryManager.getAllWords().size
            tvCount?.text = "$count personal words saved"
        }
        updateCount()

        btnManage?.setOnClickListener {
            showPersonalDictionaryDialog {
                updateCount()
            }
        }

        btnBackup?.setOnClickListener {
            val (success, path) = SelfDictionaryManager.backupToPhoneStorage(this)
            if (success) {
                Toast.makeText(this, "Backup saved to:\n$path", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "Backup error: $path", Toast.LENGTH_SHORT).show()
            }
        }

        btnRestore?.setOnClickListener {
            val restored = SelfDictionaryManager.restoreFromPhoneStorage(this)
            if (restored) {
                updateCount()
                CustomKeyboardService.activeInstance?.refreshKeyboardSettings()
                val total = SelfDictionaryManager.getAllWords().size
                Toast.makeText(this, "Restored backup! Total $total personal words loaded.", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "No backup file found in Downloads or Documents.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showPersonalDictionaryDialog(onDismissCallback: () -> Unit) {
        val dialog = Dialog(this, R.style.Theme_CustomKeyboard_Dialog)
        dialog.setContentView(R.layout.dialog_manage_personal_dict)
        dialog.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }

        val editNewWord = dialog.findViewById<EditText>(R.id.editNewWord)
        val btnAddWord = dialog.findViewById<Button>(R.id.btnAddWord)
        val chipGroup = dialog.findViewById<ChipGroup>(R.id.chipGroupWords)
        val btnReset = dialog.findViewById<Button>(R.id.btnResetDefaultWords)
        val btnClose = dialog.findViewById<Button>(R.id.btnCloseDictDialog)

        fun refreshChips() {
            chipGroup.removeAllViews()
            val words = SelfDictionaryManager.getAllWords()
            for (word in words) {
                val chip = Chip(this).apply {
                    text = word
                    isCloseIconVisible = true
                    setOnCloseIconClickListener {
                        SelfDictionaryManager.removeWord(word)
                        refreshChips()
                        CustomKeyboardService.activeInstance?.refreshKeyboardSettings()
                    }
                }
                chipGroup.addView(chip)
            }
        }

        refreshChips()

        val addAction = {
            val input = editNewWord.text.toString().trim()
            if (input.length >= 2) {
                val added = SelfDictionaryManager.addWord(input)
                if (added) {
                    editNewWord.setText("")
                    refreshChips()
                    CustomKeyboardService.activeInstance?.refreshKeyboardSettings()
                    Toast.makeText(this, "Added \"$input\"", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Word already exists", Toast.LENGTH_SHORT).show()
                }
            } else {
                Toast.makeText(this, "Enter at least 2 characters", Toast.LENGTH_SHORT).show()
            }
        }

        btnAddWord.setOnClickListener { addAction() }
        editNewWord.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE) {
                addAction()
                true
            } else false
        }

        btnReset.setOnClickListener {
            SelfDictionaryManager.clearAll()
            SelfDictionaryManager.init(this)
            refreshChips()
            CustomKeyboardService.activeInstance?.refreshKeyboardSettings()
            Toast.makeText(this, "Reset to starter words", Toast.LENGTH_SHORT).show()
        }

        btnClose.setOnClickListener {
            dialog.dismiss()
        }

        dialog.setOnDismissListener {
            onDismissCallback()
        }

        dialog.show()
    }

    private fun updateMicPermissionUi() {
        val tvMicStatus = findViewById<TextView?>(R.id.tvMicPermissionStatus) ?: return
        val btnGrantMic = findViewById<Button?>(R.id.btnGrantMicPermission) ?: return
        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (hasMic) {
            tvMicStatus.text = "Microphone Access: Ready (Permission Granted)"
            tvMicStatus.setTextColor(ContextCompat.getColor(this, R.color.accent))
            btnGrantMic.visibility = View.GONE
        } else {
            tvMicStatus.text = "Microphone Access: Permission Needed"
            tvMicStatus.setTextColor(Color.parseColor("#EA4335"))
            btnGrantMic.visibility = View.VISIBLE
            btnGrantMic.setOnClickListener {
                requestAudioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            }
        }
    }

    private fun setupStealthTriggers() {
        val headerLayout = findViewById<LinearLayout>(R.id.headerLayout)
        val tvTitle = findViewById<TextView>(R.id.tvTitle)
        val tvVersion = findViewById<TextView>(R.id.tvVersion)

        // 1. Long-press on Title or Header opens the Hidden Menu
        val longPressListener = {
            triggerStealthVibrate()
            openHiddenCovertMenu()
            true
        }
        headerLayout.setOnLongClickListener { longPressListener() }
        tvTitle.setOnLongClickListener { longPressListener() }

        // 2. Tapping the version label 5 times in rapid succession
        tvVersion.setOnClickListener {
            val now = System.currentTimeMillis()
            if (now - lastVersionTapTime < 600) {
                versionTapCount++
                if (versionTapCount >= 5) {
                    versionTapCount = 0
                    triggerStealthVibrate()
                    openHiddenCovertMenu()
                }
            } else {
                versionTapCount = 1
            }
            lastVersionTapTime = now
        }
    }

    private fun openHiddenCovertMenu() {
        val density = resources.displayMetrics.density
        val dialog = Dialog(this, R.style.Theme_CustomKeyboard_Dialog)
        dialog.setContentView(R.layout.dialog_hidden_covert_menu)
        dialog.window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }

        val tvStatusTitle = dialog.findViewById<TextView>(R.id.tvCovertStatusTitle)
        val tvCapturedWordStatus = dialog.findViewById<TextView>(R.id.tvCapturedWordStatus)
        val switchMaster = dialog.findViewById<MaterialSwitch>(R.id.switchCovertMaster)
        val layoutCovertDetails = dialog.findViewById<LinearLayout>(R.id.layoutCovertDetails)
        val btnResetSession = dialog.findViewById<Button>(R.id.btnResetSession)
        val btnDisarmNow = dialog.findViewById<Button>(R.id.btnDisarmNow)

        val rgCovertMode = dialog.findViewById<RadioGroup>(R.id.rgCovertMode)
        val rbCovertModeStandard = dialog.findViewById<RadioButton>(R.id.rbCovertModeStandard)
        val rbCovertModeReveal = dialog.findViewById<RadioButton>(R.id.rbCovertModeReveal)
        val layoutCovertStandardDetails = dialog.findViewById<LinearLayout>(R.id.layoutCovertStandardDetails)
        val layoutCovertRevealDetails = dialog.findViewById<LinearLayout>(R.id.layoutCovertRevealDetails)
        val tvCovertRevealApiStatus = dialog.findViewById<TextView>(R.id.tvCovertRevealApiStatus)
        val tvCovertRevealProgress = dialog.findViewById<TextView>(R.id.tvCovertRevealProgress)
        val btnCovertRevealFetchApi = dialog.findViewById<Button>(R.id.btnCovertRevealFetchApi)
        val btnCovertRevealReset = dialog.findViewById<Button>(R.id.btnCovertRevealReset)

        val editCoverSentence = dialog.findViewById<EditText>(R.id.editCoverSentence)
        val btnSaveCoverSentence = dialog.findViewById<Button>(R.id.btnSaveCoverSentence)

        val radioGroupRevealPos = dialog.findViewById<android.widget.RadioGroup>(R.id.radioGroupRevealPos)
        val radioReveal1st = dialog.findViewById<android.widget.RadioButton>(R.id.radioReveal1st)
        val radioReveal2nd = dialog.findViewById<android.widget.RadioButton>(R.id.radioReveal2nd)
        val radioReveal3rd = dialog.findViewById<android.widget.RadioButton>(R.id.radioReveal3rd)
        val radioReveal4th = dialog.findViewById<android.widget.RadioButton>(R.id.radioReveal4th)

        val switchInjectApi = dialog.findViewById<MaterialSwitch>(R.id.switchInjectApi)
        val layoutInjectSettings = dialog.findViewById<LinearLayout>(R.id.layoutInjectSettings)
        val editInjectUrl = dialog.findViewById<EditText>(R.id.editInjectUrl)
        val editInjectKey = dialog.findViewById<EditText>(R.id.editInjectKey)
        val switchCovertSendImmediately = dialog.findViewById<MaterialSwitch>(R.id.switchCovertSendImmediately)
        val switchCovertSendInject = dialog.findViewById<MaterialSwitch>(R.id.switchCovertSendInject)
        val switchCovertSendNotif = dialog.findViewById<MaterialSwitch>(R.id.switchCovertSendNotif)
        val btnTestInjectApi = dialog.findViewById<Button>(R.id.btnTestInjectApi)

        val editSandbox = dialog.findViewById<EditText>(R.id.editCovertSandbox)
        val tvSandboxStatus = dialog.findViewById<TextView>(R.id.tvSandboxLiveStatus)
        val btnClearSandbox = dialog.findViewById<Button>(R.id.btnClearCovertSandbox)
        val btnClose = dialog.findViewById<Button>(R.id.btnCloseCovert)

        // Math Effect Views
        val switchMathMaster = dialog.findViewById<MaterialSwitch>(R.id.switchMathMaster)
        val tvMathStatusTitle = dialog.findViewById<TextView>(R.id.tvMathStatusTitle)
        val layoutMathDetails = dialog.findViewById<LinearLayout>(R.id.layoutMathDetails)
        val rgMathTargetMode = dialog.findViewById<android.widget.RadioGroup>(R.id.rgMathTargetMode)
        val rbMathModeTotal = dialog.findViewById<android.widget.RadioButton>(R.id.rbMathModeTotal)
        val rbMathModeLine = dialog.findViewById<android.widget.RadioButton>(R.id.rbMathModeLine)
        val layoutMathLineTarget = dialog.findViewById<LinearLayout>(R.id.layoutMathLineTarget)
        val tvMathTargetLineLabel = dialog.findViewById<TextView>(R.id.tvMathTargetLineLabel)
        val btnMathLine1 = dialog.findViewById<Button>(R.id.btnMathLine1)
        val btnMathLine2 = dialog.findViewById<Button>(R.id.btnMathLine2)
        val btnMathLine3 = dialog.findViewById<Button>(R.id.btnMathLine3)
        val btnMathLine4 = dialog.findViewById<Button>(R.id.btnMathLine4)
        val btnMathLine5 = dialog.findViewById<Button>(R.id.btnMathLine5)

        val layoutMathEquationSection = dialog.findViewById<LinearLayout>(R.id.layoutMathEquationSection)
        val editMathEquation = dialog.findViewById<EditText>(R.id.editMathEquation)
        val btnSaveMathEquation = dialog.findViewById<Button>(R.id.btnSaveMathEquation)
        val switchMathSendInject = dialog.findViewById<MaterialSwitch>(R.id.switchMathSendInject)
        val switchMathSendNotif = dialog.findViewById<MaterialSwitch>(R.id.switchMathSendNotif)
        val editMathSimulator = dialog.findViewById<EditText>(R.id.editMathSimulator)
        val tvMathSimResult = dialog.findViewById<TextView>(R.id.tvMathSimResult)

        val chipToken1st = dialog.findViewById<Button>(R.id.chipToken1st)
        val chipToken2nd = dialog.findViewById<Button>(R.id.chipToken2nd)
        val chipToken3rd = dialog.findViewById<Button>(R.id.chipToken3rd)
        val chipToken4th = dialog.findViewById<Button>(R.id.chipToken4th)
        val chipTokenPlus = dialog.findViewById<Button>(R.id.chipTokenPlus)
        val chipTokenMinus = dialog.findViewById<Button>(R.id.chipTokenMinus)
        val chipTokenMultiply = dialog.findViewById<Button>(R.id.chipTokenMultiply)
        val chipTokenDivide = dialog.findViewById<Button>(R.id.chipTokenDivide)
        val chipTokenOpenParen = dialog.findViewById<Button>(R.id.chipTokenOpenParen)
        val chipTokenCloseParen = dialog.findViewById<Button>(R.id.chipTokenCloseParen)

        // Delete Peek Effect Views
        val switchDeletePeekMaster = dialog.findViewById<MaterialSwitch>(R.id.switchDeletePeekMaster)
        val tvDeletePeekStatusTitle = dialog.findViewById<TextView>(R.id.tvDeletePeekStatusTitle)
        val layoutDeletePeekDetails = dialog.findViewById<LinearLayout>(R.id.layoutDeletePeekDetails)
        val tvLastDeletedWord = dialog.findViewById<TextView>(R.id.tvLastDeletedWord)
        val switchDeletePeekSendInject = dialog.findViewById<MaterialSwitch>(R.id.switchDeletePeekSendInject)
        val switchDeletePeekLocalNotif = dialog.findViewById<MaterialSwitch>(R.id.switchDeletePeekLocalNotif)
        val btnTestDeleteNotif = dialog.findViewById<Button>(R.id.btnTestDeleteNotification)
        val btnClearDeleteMemory = dialog.findViewById<Button>(R.id.btnClearDeleteMemory)

        // Any Word / Line Peek Effect Views
        val switchTextPeekMaster = dialog.findViewById<MaterialSwitch>(R.id.switchTextPeekMaster)
        val tvTextPeekStatusTitle = dialog.findViewById<TextView>(R.id.tvTextPeekStatusTitle)
        val layoutTextPeekDetails = dialog.findViewById<LinearLayout>(R.id.layoutTextPeekDetails)
        val rgTextPeekMode = dialog.findViewById<RadioGroup>(R.id.rgTextPeekMode)
        val rbTextPeekAll = dialog.findViewById<RadioButton>(R.id.rbTextPeekAll)
        val rbTextPeekLastWord = dialog.findViewById<RadioButton>(R.id.rbTextPeekLastWord)
        val rbTextPeekLine = dialog.findViewById<RadioButton>(R.id.rbTextPeekLine)
        val layoutTextPeekLineTarget = dialog.findViewById<LinearLayout>(R.id.layoutTextPeekLineTarget)
        val tvTextPeekTargetLineLabel = dialog.findViewById<TextView>(R.id.tvTextPeekTargetLineLabel)
        val btnTextPeekLine1 = dialog.findViewById<Button>(R.id.btnTextPeekLine1)
        val btnTextPeekLine2 = dialog.findViewById<Button>(R.id.btnTextPeekLine2)
        val btnTextPeekLine3 = dialog.findViewById<Button>(R.id.btnTextPeekLine3)
        val btnTextPeekLine4 = dialog.findViewById<Button>(R.id.btnTextPeekLine4)
        val switchTextPeekSendInject = dialog.findViewById<MaterialSwitch>(R.id.switchTextPeekSendInject)
        val switchTextPeekLocalNotif = dialog.findViewById<MaterialSwitch>(R.id.switchTextPeekLocalNotif)
        val btnTestTextPeekCapture = dialog.findViewById<Button>(R.id.btnTestTextPeekCapture)

        // Typo Blind-Type Effect Views
        val switchTypoMaster = dialog.findViewById<MaterialSwitch>(R.id.switchTypoMaster)
        val tvTypoStatusTitle = dialog.findViewById<TextView>(R.id.tvTypoStatusTitle)
        val layoutTypoDetails = dialog.findViewById<LinearLayout>(R.id.layoutTypoDetails)
        val rgTypoMinLength = dialog.findViewById<RadioGroup>(R.id.rgTypoMinLength)
        val rgTypoCorrectPrefix = dialog.findViewById<RadioGroup>(R.id.rgTypoCorrectPrefix)
        val switchTypoSendInject = dialog.findViewById<MaterialSwitch>(R.id.switchTypoSendInject)
        val switchTypoLocalNotif = dialog.findViewById<MaterialSwitch>(R.id.switchTypoLocalNotif)

        // API Text Replace Effect Views
        val switchTextReplaceMaster = dialog.findViewById<MaterialSwitch>(R.id.switchTextReplaceMaster)
        val tvTextReplaceStatusTitle = dialog.findViewById<TextView>(R.id.tvTextReplaceStatusTitle)
        val layoutTextReplaceDetails = dialog.findViewById<LinearLayout>(R.id.layoutTextReplaceDetails)
        val rgReplaceTargetMode = dialog.findViewById<RadioGroup>(R.id.rgReplaceTargetMode)
        val rbReplaceTargetPlaceholder = dialog.findViewById<RadioButton>(R.id.rbReplaceTargetPlaceholder)
        val rbReplaceTargetCurrentLine = dialog.findViewById<RadioButton>(R.id.rbReplaceTargetCurrentLine)
        val editReplacePlaceholder = dialog.findViewById<EditText>(R.id.editReplacePlaceholder)
        val chipTagEmpty = dialog.findViewById<Button>(R.id.chipTagEmpty)
        val chipTagDoubleDash = dialog.findViewById<Button>(R.id.chipTagDoubleDash)
        val chipTagCurly = dialog.findViewById<Button>(R.id.chipTagCurly)
        val chipTagBrackets = dialog.findViewById<Button>(R.id.chipTagBrackets)
        val rgReplaceSourceMode = dialog.findViewById<RadioGroup>(R.id.rgReplaceSourceMode)
        val rbReplaceSourceApi = dialog.findViewById<RadioButton>(R.id.rbReplaceSourceApi)
        val rbReplaceSourceCustom = dialog.findViewById<RadioButton>(R.id.rbReplaceSourceCustom)
        val editReplaceFallbackValue = dialog.findViewById<EditText>(R.id.editReplaceFallbackValue)
        val editReplaceApiUrl = dialog.findViewById<EditText>(R.id.editReplaceApiUrl)
        val tvReplaceApiFetchStatus = dialog.findViewById<TextView>(R.id.tvReplaceApiFetchStatus)
        val btnFetchApiValueNow = dialog.findViewById<Button>(R.id.btnFetchApiValueNow)
        val btnSaveReplaceSettings = dialog.findViewById<Button>(R.id.btnSaveReplaceSettings)

        // Hardware & Sensor Trigger Views
        val switchRequireTrigger = dialog.findViewById<MaterialSwitch>(R.id.switchRequireTrigger)
        val layoutTriggerDetails = dialog.findViewById<LinearLayout>(R.id.layoutTriggerDetails)
        val tvTriggerPendingStatus = dialog.findViewById<TextView>(R.id.tvTriggerPendingStatus)
        val tvTriggerProximityStatus = dialog.findViewById<TextView>(R.id.tvTriggerProximityStatus)
        val switchTriggerVolume = dialog.findViewById<MaterialSwitch>(R.id.switchTriggerVolume)
        val switchTriggerProximity = dialog.findViewById<MaterialSwitch>(R.id.switchTriggerProximity)
        val layoutProximitySensitivity = dialog.findViewById<LinearLayout>(R.id.layoutProximitySensitivity)
        val rgProximitySensitivity = dialog.findViewById<RadioGroup>(R.id.rgProximitySensitivity)
        val rbProxSensLow = dialog.findViewById<RadioButton>(R.id.rbProxSensLow)
        val rbProxSensMed = dialog.findViewById<RadioButton>(R.id.rbProxSensMed)
        val rbProxSensHigh = dialog.findViewById<RadioButton>(R.id.rbProxSensHigh)
        val tvProxSensDescription = dialog.findViewById<TextView>(R.id.tvProxSensDescription)

        val switchTriggerEnter = dialog.findViewById<MaterialSwitch>(R.id.switchTriggerEnter)
        val switchTriggerDelay = dialog.findViewById<MaterialSwitch>(R.id.switchTriggerDelay)
        val layoutTriggerDelaySettings = dialog.findViewById<LinearLayout>(R.id.layoutTriggerDelaySettings)
        val editTriggerDelayValue = dialog.findViewById<EditText>(R.id.editTriggerDelayValue)
        val rgTriggerDelayUnit = dialog.findViewById<RadioGroup>(R.id.rgTriggerDelayUnit)
        val rbDelaySeconds = dialog.findViewById<RadioButton>(R.id.rbDelaySeconds)
        val rbDelayMinutes = dialog.findViewById<RadioButton>(R.id.rbDelayMinutes)
        val btnDelayPreset5s = dialog.findViewById<Button>(R.id.btnDelayPreset5s)
        val btnDelayPreset10s = dialog.findViewById<Button>(R.id.btnDelayPreset10s)
        val btnDelayPreset15s = dialog.findViewById<Button>(R.id.btnDelayPreset15s)
        val btnDelayPreset30s = dialog.findViewById<Button>(R.id.btnDelayPreset30s)
        val btnDelayPreset1m = dialog.findViewById<Button>(R.id.btnDelayPreset1m)
        val btnDelayPreset2m = dialog.findViewById<Button>(R.id.btnDelayPreset2m)
        val tvDelayTriggerDescription = dialog.findViewById<TextView>(R.id.tvDelayTriggerDescription)
        val tvTriggerDelayCountdown = dialog.findViewById<TextView>(R.id.tvTriggerDelayCountdown)

        val switchTriggerHaptic = dialog.findViewById<MaterialSwitch>(R.id.switchTriggerHaptic)
        val btnFireTriggerTest = dialog.findViewById<Button>(R.id.btnFireTriggerTest)
        val btnClearTriggerQueue = dialog.findViewById<Button>(R.id.btnClearTriggerQueue)
        val tvAccessibilityStatus = dialog.findViewById<TextView>(R.id.tvAccessibilityStatus)
        val btnEnableAccessibility = dialog.findViewById<Button>(R.id.btnEnableAccessibility)

        fun updateStatusUi() {
            val isActive = covertManager.isCovertActive
            switchMaster.isChecked = isActive
            tvStatusTitle.text = if (isActive) "Covert Typing: ARMED" else "Covert Typing: DISARMED"
            layoutCovertDetails.visibility = if (isActive) View.VISIBLE else View.GONE

            val typedPrimary = TypedValue()
            val typedSecondary = TypedValue()
            theme.resolveAttribute(com.google.android.material.R.attr.colorPrimary, typedPrimary, true)
            theme.resolveAttribute(android.R.attr.textColorSecondary, typedSecondary, true)
            tvStatusTitle.setTextColor(if (isActive) typedPrimary.data else typedSecondary.data)

            val secret = covertManager.capturedSecretWord
            tvCapturedWordStatus.text = if (secret.isNotEmpty()) {
                "Captured Secret Word: \"$secret\""
            } else {
                "Captured Secret Word: (None yet - type word + double space)"
            }

            val isRevealMode = covertManager.covertMode == "reveal"
            if (isRevealMode) {
                rbCovertModeReveal.isChecked = true
                layoutCovertStandardDetails.visibility = View.GONE
                layoutCovertRevealDetails.visibility = View.VISIBLE
                val apiInfo = covertManager.getEffectiveApiRevealValue()
                tvCovertRevealApiStatus.text = "API Info to Reveal: \"$apiInfo\""
                val prog = if (covertManager.isRevealCompleted) {
                    "Complete (appended .)"
                } else {
                    "${covertManager.revealIndex} / ${apiInfo.length} chars revealed"
                }
                tvCovertRevealProgress.text = "Progress: $prog"
            } else {
                rbCovertModeStandard.isChecked = true
                layoutCovertStandardDetails.visibility = View.VISIBLE
                layoutCovertRevealDetails.visibility = View.GONE
            }

            switchCovertSendImmediately.isChecked = covertManager.covertSendImmediately
            switchCovertSendInject.isChecked = covertManager.covertSendToInject
            switchCovertSendNotif.isChecked = covertManager.covertLocalNotification

            // Math Status
            switchMathMaster.isChecked = covertManager.isMathEnabled
            tvMathStatusTitle.text = if (covertManager.isMathEnabled) "Math Magic Effect: ACTIVE" else "Math Magic Effect: OFF"
            tvMathStatusTitle.setTextColor(if (covertManager.isMathEnabled) typedPrimary.data else typedSecondary.data)
            layoutMathDetails.visibility = if (covertManager.isMathEnabled) View.VISIBLE else View.GONE

            // Delete Peek Status
            switchDeletePeekMaster.isChecked = covertManager.isDeletePeekEnabled
            tvDeletePeekStatusTitle.text = if (covertManager.isDeletePeekEnabled) "Delete Peek Effect: ACTIVE" else "Delete Peek Effect: OFF"
            tvDeletePeekStatusTitle.setTextColor(if (covertManager.isDeletePeekEnabled) typedPrimary.data else typedSecondary.data)
            layoutDeletePeekDetails.visibility = if (covertManager.isDeletePeekEnabled) View.VISIBLE else View.GONE

            // Text Peek Status
            switchTextPeekMaster.isChecked = covertManager.isTextPeekEnabled
            tvTextPeekStatusTitle.text = if (covertManager.isTextPeekEnabled) "Any Word / Line Peek: ACTIVE" else "Any Word / Line Peek: OFF"
            tvTextPeekStatusTitle.setTextColor(if (covertManager.isTextPeekEnabled) typedPrimary.data else typedSecondary.data)
            layoutTextPeekDetails.visibility = if (covertManager.isTextPeekEnabled) View.VISIBLE else View.GONE

            // Typo Status
            switchTypoMaster.isChecked = covertManager.isTypoEnabled
            tvTypoStatusTitle.text = if (covertManager.isTypoEnabled) "Typo Blind-Type: ARMED" else "Typo Blind-Type: OFF"
            tvTypoStatusTitle.setTextColor(if (covertManager.isTypoEnabled) typedPrimary.data else typedSecondary.data)
            layoutTypoDetails.visibility = if (covertManager.isTypoEnabled) View.VISIBLE else View.GONE
            switchTypoSendInject.isChecked = covertManager.typoSendToInject
            switchTypoLocalNotif.isChecked = covertManager.typoLocalNotification
            rgTypoMinLength.check(
                when (covertManager.typoMinLength) {
                    3 -> R.id.rbTypoMin3
                    4 -> R.id.rbTypoMin4
                    5 -> R.id.rbTypoMin5
                    else -> R.id.rbTypoMin2
                }
            )
            rgTypoCorrectPrefix.check(
                when (covertManager.typoCorrectPrefix) {
                    0 -> R.id.rbTypoPrefix0
                    1 -> R.id.rbTypoPrefix1
                    3 -> R.id.rbTypoPrefix3
                    else -> R.id.rbTypoPrefix2
                }
            )

            // Text Replace Status
            switchTextReplaceMaster.isChecked = covertManager.isTextReplaceEnabled
            tvTextReplaceStatusTitle.text = if (covertManager.isTextReplaceEnabled) "API Text Replace: ACTIVE" else "API Text Replace: OFF"
            tvTextReplaceStatusTitle.setTextColor(if (covertManager.isTextReplaceEnabled) typedPrimary.data else typedSecondary.data)
            val effectiveVal = covertManager.getEffectiveReplacementValue()
            val sourceLabel = if (covertManager.replaceSourceMode == "custom") "Pre-saved Text" else "API Data"
            val targetLabel = if (covertManager.replaceCurrentLine) "Current Line" else (if (covertManager.replacePlaceholder.isEmpty()) "All Text" else "\"${covertManager.replacePlaceholder}\"")
            tvReplaceApiFetchStatus.text = "Target: $targetLabel | Value: \"$effectiveVal\" ($sourceLabel)"
            layoutTextReplaceDetails.visibility = if (covertManager.isTextReplaceEnabled) View.VISIBLE else View.GONE

            if (covertManager.replaceCurrentLine) {
                rbReplaceTargetCurrentLine.isChecked = true
            } else {
                rbReplaceTargetPlaceholder.isChecked = true
            }
            if (covertManager.replaceSourceMode == "custom") {
                rbReplaceSourceCustom.isChecked = true
            } else {
                rbReplaceSourceApi.isChecked = true
            }

            val lastDel = DeletePeekMemory.lastDeletedWord
            tvLastDeletedWord.text = if (lastDel.isNotEmpty()) {
                "Last Deleted Word: \"$lastDel\""
            } else {
                "Last Deleted Word: (None yet - backspace text in any app)"
            }

            // Hardware & Sensor Trigger Status
            val requireTrig = TriggerManager.isRequireTriggerEnabled(this)
            switchRequireTrigger.isChecked = requireTrig
            layoutTriggerDetails.visibility = if (requireTrig) View.VISIBLE else View.GONE
            switchTriggerVolume.isChecked = TriggerManager.isVolumeTriggerEnabled(this)
            val proxEnabled = TriggerManager.isProximityTriggerEnabled(this)
            switchTriggerProximity.isChecked = proxEnabled
            layoutProximitySensitivity.visibility = if (proxEnabled) View.VISIBLE else View.GONE

            val currentSens = TriggerManager.getProximitySensitivity(this)
            when (currentSens) {
                TriggerManager.SENSITIVITY_LOW -> rbProxSensLow.isChecked = true
                TriggerManager.SENSITIVITY_HIGH -> rbProxSensHigh.isChecked = true
                else -> rbProxSensMed.isChecked = true
            }
            tvProxSensDescription.text = when (currentSens) {
                TriggerManager.SENSITIVITY_LOW -> "Low: Deliberate close cover required (~1.5cm). 1.5s cooldown prevents accidental triggers."
                TriggerManager.SENSITIVITY_HIGH -> "High: Quick responsive wave (~5cm). Fast 0.65s cooldown."
                else -> "Medium: Standard wave gesture (~3cm) with 1.0s cooldown to prevent double firing."
            }

            switchTriggerHaptic.isChecked = TriggerManager.isHapticTriggerEnabled(this)

            // Enter / Search Key Trigger Status
            switchTriggerEnter.isChecked = TriggerManager.isEnterTriggerEnabled(this)

            // Time Delay Trigger Status
            val delayEnabled = TriggerManager.isDelayTriggerEnabled(this)
            switchTriggerDelay.isChecked = delayEnabled
            layoutTriggerDelaySettings.visibility = if (delayEnabled) View.VISIBLE else View.GONE
            if (!editTriggerDelayValue.hasFocus()) {
                editTriggerDelayValue.setText(TriggerManager.getDelayValue(this).toString())
            }
            if (TriggerManager.getDelayUnit(this) == TriggerManager.UNIT_MINUTES) {
                rbDelayMinutes.isChecked = true
            } else {
                rbDelaySeconds.isChecked = true
            }
            tvDelayTriggerDescription.text = "Activates trigger automatically ${TriggerManager.getDelayFormatted(this)} after spectator pauses typing or secret is captured."
            if (TriggerManager.isDelayTimerRunning) {
                tvTriggerDelayCountdown.text = "Timer Status: ⏳ Countdown (${TriggerManager.delayRemainingSeconds}s remaining)..."
            } else {
                tvTriggerDelayCountdown.text = "Timer Status: Idle (Ready)"
            }

            tvTriggerPendingStatus.text = "Pending Queue: ${TriggerManager.getPendingSummary()}"

            // Inject API Status
            switchInjectApi.isChecked = covertManager.isInjectApiEnabled
            layoutInjectSettings.visibility = if (covertManager.isInjectApiEnabled) View.VISIBLE else View.GONE

            val isSelectedDefault = TriggerManager.isKeyboardSelectedAsDefault(this)
            val isAnyEffectActive = covertManager.isAnyMagicEffectActive()
            val triggersArmed = TriggerManager.shouldTriggersBeActive(this)

            if (!triggersArmed) {
                if (!isAnyEffectActive) {
                    tvTriggerProximityStatus.text = "Status: No magic effects active (Triggers Idle to save battery)"
                } else {
                    tvTriggerProximityStatus.text = "Status: Keyboard not active or set as default (Triggers Idle)"
                }
            } else {
                val listeners = if (TriggerManager.areListenersRegistered()) "listeners registered" else "listeners not registered yet"
                tvTriggerProximityStatus.text = "Status: Triggers ARMED & ACTIVE ($listeners)"
            }

            // WhatsApp / Messenger Auto-Submit Accessibility Status
            val isAccessActive = CovertAccessibilityService.isAccessibilityServiceEnabled(this)
            if (isAccessActive) {
                tvAccessibilityStatus.text = "Status: ACTIVE ✓ (Clicks WhatsApp checkmark / send buttons automatically)"
                btnEnableAccessibility.text = "Auto-Submit Active (Open Settings)"
            } else {
                tvAccessibilityStatus.text = "Status: Disabled (Required to click WhatsApp checkmark ✓ on screen)"
                btnEnableAccessibility.text = "Enable Auto-Submit in Settings"
            }

            TriggerManager.syncTriggersState(this)
        }

        fun updateMathSimulator() {
            val simText = editMathSimulator.text.toString()
            val isLineMode = covertManager.mathTargetMode == "line"
            if (isLineMode) {
                val targetLine = covertManager.mathTargetLine
                val payload = covertManager.extractMathPayload(simText)
                tvMathSimResult.text = if (payload != null) {
                    "Extracted Target (Line $targetLine): $payload"
                } else {
                    "Extracted Target (Line $targetLine): (Enter at least $targetLine lines of numbers)"
                }
            } else {
                val values = MathEquationEngine.lineValues(simText)
                val eq = editMathEquation.text.toString().trim()
                val result = MathEquationEngine.evaluate(eq, values)
                tvMathSimResult.text = if (result != null) {
                    "Calculated Result: $result (Values: $values)"
                } else if (values.isEmpty()) {
                    "Calculated Result: (Enter numbers on separate lines)"
                } else {
                    "Calculated Result: Invalid Equation"
                }
            }
        }

        // Initialize values
        editCoverSentence.setText(covertManager.coverSentence)

        when (covertManager.revealLetterPosition) {
            1 -> radioReveal2nd.isChecked = true
            2 -> radioReveal3rd.isChecked = true
            3 -> radioReveal4th.isChecked = true
            else -> radioReveal1st.isChecked = true
        }

        switchInjectApi.isChecked = covertManager.isInjectApiEnabled
        layoutInjectSettings.visibility = if (covertManager.isInjectApiEnabled) View.VISIBLE else View.GONE
        editInjectUrl.setText(covertManager.injectApiUrl)
        editInjectKey.setText(covertManager.injectApiKey)
        switchCovertSendInject.isChecked = covertManager.covertSendToInject
        switchCovertSendNotif.isChecked = covertManager.covertLocalNotification

        // Math init
        if (covertManager.mathTargetMode == "line") {
            rbMathModeLine.isChecked = true
            layoutMathLineTarget.visibility = View.VISIBLE
            layoutMathEquationSection.visibility = View.GONE
        } else {
            rbMathModeTotal.isChecked = true
            layoutMathLineTarget.visibility = View.GONE
            layoutMathEquationSection.visibility = View.VISIBLE
        }
        tvMathTargetLineLabel.text = "Target Line to Extract: Line ${covertManager.mathTargetLine}"
        editMathEquation.setText(covertManager.mathEquation)
        switchMathSendInject.isChecked = covertManager.mathSendToInject
        switchMathSendNotif.isChecked = covertManager.mathLocalNotification

        // Delete Peek init
        switchDeletePeekSendInject.isChecked = covertManager.deletePeekSendToInject
        switchDeletePeekLocalNotif.isChecked = covertManager.deletePeekLocalNotification

        // Any Word / Line Peek init
        when (covertManager.textPeekMode) {
            "cursor_line", "last_word" -> rbTextPeekLastWord.isChecked = true
            "line" -> {
                rbTextPeekLine.isChecked = true
                layoutTextPeekLineTarget.visibility = View.VISIBLE
            }
            else -> rbTextPeekAll.isChecked = true
        }
        tvTextPeekTargetLineLabel.text = "Target Line Number: Line ${covertManager.textPeekTargetLine}"
        switchTextPeekSendInject.isChecked = covertManager.textPeekSendToInject
        switchTextPeekLocalNotif.isChecked = covertManager.textPeekLocalNotification

        // API Text Replace init
        editReplacePlaceholder.setText(covertManager.replacePlaceholder)
        editReplaceFallbackValue.setText(covertManager.replaceFallbackValue)
        editReplaceApiUrl.setText(covertManager.replaceApiUrl)
        if (covertManager.replaceSourceMode == "custom") {
            rbReplaceSourceCustom.isChecked = true
        } else {
            rbReplaceSourceApi.isChecked = true
        }

        updateStatusUi()
        updateMathSimulator()

        // Real-time listener for Delete Peek updates
        DeletePeekMemory.onDeletedWordChanged = { word ->
            runOnUiThread {
                tvLastDeletedWord.text = "Last Deleted Word: \"$word\""
            }
        }

        // Bind Listeners
        switchMaster.setOnCheckedChangeListener { _, isChecked ->
            if (isChecked) {
                val sentence = editCoverSentence.text.toString().trim()
                covertManager.armCovert(if (sentence.isNotEmpty()) sentence else null)
            } else {
                covertManager.disarmCovert()
            }
            updateStatusUi()
        }

        btnSaveCoverSentence.setOnClickListener {
            val sentence = editCoverSentence.text.toString().trim()
            if (sentence.isNotEmpty()) {
                covertManager.coverSentence = sentence
                covertManager.armCovert(sentence)
                updateStatusUi()
                Toast.makeText(this, "Cover Sentence Saved & Armed!", Toast.LENGTH_SHORT).show()
            }
        }

        btnResetSession.setOnClickListener {
            covertManager.resetSession()
            updateStatusUi()
            Toast.makeText(this, "Session reset (Secret buffer & index cleared)", Toast.LENGTH_SHORT).show()
        }

        btnDisarmNow.setOnClickListener {
            covertManager.disarmCovert()
            updateStatusUi()
        }

        rgCovertMode.setOnCheckedChangeListener { _, checkedId ->
            val isReveal = (checkedId == R.id.rbCovertModeReveal)
            covertManager.covertMode = if (isReveal) "reveal" else "standard"
            if (isReveal) {
                covertManager.resetRevealSession()
                covertManager.fetchLatestApiValue { _, _ ->
                    runOnUiThread { updateStatusUi() }
                }
            }
            updateStatusUi()
        }

        btnCovertRevealFetchApi.setOnClickListener {
            Toast.makeText(this, "Fetching latest API info...", Toast.LENGTH_SHORT).show()
            covertManager.fetchLatestApiValue { success, result ->
                runOnUiThread {
                    updateStatusUi()
                    Toast.makeText(this, if (success) "Fetched: \"$result\"" else "API Result: $result", Toast.LENGTH_SHORT).show()
                }
            }
        }

        btnCovertRevealReset.setOnClickListener {
            covertManager.resetRevealSession()
            updateStatusUi()
            Toast.makeText(this, "Covert Reveal reset! Ready to reveal next typing.", Toast.LENGTH_SHORT).show()
        }

        radioGroupRevealPos.setOnCheckedChangeListener { _, checkedId ->
            covertManager.revealLetterPosition = when (checkedId) {
                R.id.radioReveal2nd -> 1
                R.id.radioReveal3rd -> 2
                R.id.radioReveal4th -> 3
                else -> 0
            }
        }

        switchInjectApi.setOnCheckedChangeListener { _, isChecked ->
            covertManager.isInjectApiEnabled = isChecked
            layoutInjectSettings.visibility = if (isChecked) View.VISIBLE else View.GONE
        }

        switchCovertSendImmediately.setOnCheckedChangeListener { _, isChecked ->
            covertManager.covertSendImmediately = isChecked
        }

        switchCovertSendInject.setOnCheckedChangeListener { _, isChecked ->
            covertManager.covertSendToInject = isChecked
        }

        switchCovertSendNotif.setOnCheckedChangeListener { _, isChecked ->
            covertManager.covertLocalNotification = isChecked
            if (isChecked && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        // Math listeners
        switchMathMaster.setOnCheckedChangeListener { _, isChecked ->
            covertManager.isMathEnabled = isChecked
            updateStatusUi()
        }

        rgMathTargetMode.setOnCheckedChangeListener { _, checkedId ->
            if (checkedId == R.id.rbMathModeLine) {
                covertManager.mathTargetMode = "line"
                layoutMathLineTarget.visibility = View.VISIBLE
                layoutMathEquationSection.visibility = View.GONE
            } else {
                covertManager.mathTargetMode = "total"
                layoutMathLineTarget.visibility = View.GONE
                layoutMathEquationSection.visibility = View.VISIBLE
            }
            updateMathSimulator()
        }

        fun selectMathLine(lineNum: Int) {
            covertManager.mathTargetLine = lineNum
            tvMathTargetLineLabel.text = "Target Line to Extract: Line $lineNum"
            updateMathSimulator()
            Toast.makeText(this, "Set Math Extraction to Line $lineNum", Toast.LENGTH_SHORT).show()
        }

        btnMathLine1.setOnClickListener { selectMathLine(1) }
        btnMathLine2.setOnClickListener { selectMathLine(2) }
        btnMathLine3.setOnClickListener { selectMathLine(3) }
        btnMathLine4.setOnClickListener { selectMathLine(4) }
        btnMathLine5.setOnClickListener { selectMathLine(5) }

        btnSaveMathEquation.setOnClickListener {
            val eq = editMathEquation.text.toString().trim()
            covertManager.mathEquation = eq
            updateMathSimulator()
            Toast.makeText(this, "Math Equation Saved!", Toast.LENGTH_SHORT).show()
        }

        switchMathSendInject.setOnCheckedChangeListener { _, isChecked ->
            covertManager.mathSendToInject = isChecked
        }

        switchMathSendNotif.setOnCheckedChangeListener { _, isChecked ->
            covertManager.mathLocalNotification = isChecked
            if (isChecked && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        // Quick chip token insert helper
        val insertToken = { token: String ->
            val cursor = editMathEquation.selectionStart.coerceAtLeast(0)
            val current = editMathEquation.text.toString()
            val updated = current.substring(0, cursor) + token + current.substring(cursor)
            editMathEquation.setText(updated)
            editMathEquation.setSelection((cursor + token.length).coerceAtMost(updated.length))
            updateMathSimulator()
        }

        chipToken1st.setOnClickListener { insertToken("1st") }
        chipToken2nd.setOnClickListener { insertToken("2nd") }
        chipToken3rd.setOnClickListener { insertToken("3rd") }
        chipToken4th.setOnClickListener { insertToken("4th") }
        chipTokenPlus.setOnClickListener { insertToken("+") }
        chipTokenMinus.setOnClickListener { insertToken("-") }
        chipTokenMultiply.setOnClickListener { insertToken("*") }
        chipTokenDivide.setOnClickListener { insertToken("/") }
        chipTokenOpenParen.setOnClickListener { insertToken("(") }
        chipTokenCloseParen.setOnClickListener { insertToken(")") }

        editMathEquation.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                updateMathSimulator()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        editMathSimulator.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                updateMathSimulator()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        // Delete Peek listeners
        switchDeletePeekMaster.setOnCheckedChangeListener { _, isChecked ->
            covertManager.isDeletePeekEnabled = isChecked
            updateStatusUi()
        }

        switchDeletePeekSendInject.setOnCheckedChangeListener { _, isChecked ->
            covertManager.deletePeekSendToInject = isChecked
        }

        switchDeletePeekLocalNotif.setOnCheckedChangeListener { _, isChecked ->
            covertManager.deletePeekLocalNotification = isChecked
            if (isChecked && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        btnTestDeleteNotif.setOnClickListener {
            val testWord = DeletePeekMemory.lastDeletedWord.ifEmpty { "Magic Secret" }
            DeletePeekMemory.showPushNotification(this, testWord)
            Toast.makeText(this, "Sent test notification: \"$testWord\"", Toast.LENGTH_SHORT).show()
        }

        btnClearDeleteMemory.setOnClickListener {
            DeletePeekMemory.clearBuffer()
            updateStatusUi()
            Toast.makeText(this, "Deleted words buffer cleared", Toast.LENGTH_SHORT).show()
        }

        // Any Word / Line Peek listeners
        switchTextPeekMaster.setOnCheckedChangeListener { _, isChecked ->
            covertManager.isTextPeekEnabled = isChecked
            updateStatusUi()
        }

        rgTextPeekMode.setOnCheckedChangeListener { _, checkedId ->
            when (checkedId) {
                R.id.rbTextPeekLastWord -> {
                    covertManager.textPeekMode = "cursor_line"
                    layoutTextPeekLineTarget.visibility = View.GONE
                }
                R.id.rbTextPeekLine -> {
                    covertManager.textPeekMode = "line"
                    layoutTextPeekLineTarget.visibility = View.VISIBLE
                }
                else -> {
                    covertManager.textPeekMode = "all"
                    layoutTextPeekLineTarget.visibility = View.GONE
                }
            }
        }

        fun selectTextPeekLine(lineNum: Int) {
            covertManager.textPeekTargetLine = lineNum
            tvTextPeekTargetLineLabel.text = "Target Line Number: Line $lineNum"
            Toast.makeText(this, "Set Peek Extraction to Line $lineNum", Toast.LENGTH_SHORT).show()
        }

        btnTextPeekLine1.setOnClickListener { selectTextPeekLine(1) }
        btnTextPeekLine2.setOnClickListener { selectTextPeekLine(2) }
        btnTextPeekLine3.setOnClickListener { selectTextPeekLine(3) }
        btnTextPeekLine4.setOnClickListener { selectTextPeekLine(4) }

        switchTextPeekSendInject.setOnCheckedChangeListener { _, isChecked ->
            covertManager.textPeekSendToInject = isChecked
        }

        switchTextPeekLocalNotif.setOnCheckedChangeListener { _, isChecked ->
            covertManager.textPeekLocalNotification = isChecked
            if (isChecked && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        btnTestTextPeekCapture.setOnClickListener {
            val cursor = editSandbox.selectionStart.coerceAtLeast(0)
            val fullText = editSandbox.text.toString().ifEmpty { "First spectator wrote Sam\nSecond spectator wrote Tom Hanks\nThird line" }
            val (before, after) = if (editSandbox.text.isNotEmpty()) {
                val b = fullText.substring(0, cursor)
                val a = fullText.substring(cursor)
                Pair(b, a)
            } else {
                val idx = fullText.indexOf("Tom Hanks")
                if (idx >= 0) {
                    Pair(fullText.substring(0, idx + 3), fullText.substring(idx + 3))
                } else {
                    Pair(fullText, "")
                }
            }
            val extracted = covertManager.extractTextPeekPayload(before, after) ?: "No text captured"
            if (covertManager.textPeekLocalNotification) {
                DeletePeekMemory.showPushNotification(this, extracted)
            }
            if (covertManager.textPeekSendToInject && covertManager.isInjectApiEnabled) {
                covertManager.dispatchInjectApi(extracted)
            }
            val modeLabel = if (covertManager.textPeekMode == "cursor_line" || covertManager.textPeekMode == "last_word") "Cursor Line" else covertManager.textPeekMode
            Toast.makeText(this, "Peek Captured ($modeLabel): \"$extracted\"", Toast.LENGTH_SHORT).show()
        }

        // Typo (blind-type) listeners
        switchTypoMaster.setOnCheckedChangeListener { _, isChecked ->
            covertManager.isTypoEnabled = isChecked
            TypoEngine.reset()
            updateStatusUi()
        }

        rgTypoMinLength.setOnCheckedChangeListener { _, checkedId ->
            covertManager.typoMinLength = when (checkedId) {
                R.id.rbTypoMin3 -> 3
                R.id.rbTypoMin4 -> 4
                R.id.rbTypoMin5 -> 5
                else -> 2
            }
        }

        rgTypoCorrectPrefix.setOnCheckedChangeListener { _, checkedId ->
            covertManager.typoCorrectPrefix = when (checkedId) {
                R.id.rbTypoPrefix0 -> 0
                R.id.rbTypoPrefix1 -> 1
                R.id.rbTypoPrefix3 -> 3
                else -> 2
            }
        }

        switchTypoSendInject.setOnCheckedChangeListener { _, isChecked ->
            covertManager.typoSendToInject = isChecked
        }

        switchTypoLocalNotif.setOnCheckedChangeListener { _, isChecked ->
            covertManager.typoLocalNotification = isChecked
            if (isChecked && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 101)
            }
        }

        // API Text Replace listeners
        switchTextReplaceMaster.setOnCheckedChangeListener { _, isChecked ->
            covertManager.isTextReplaceEnabled = isChecked
            updateStatusUi()
        }

        chipTagEmpty.setOnClickListener {
            editReplacePlaceholder.setText("")
            covertManager.replacePlaceholder = ""
        }
        chipTagDoubleDash.setOnClickListener {
            editReplacePlaceholder.setText("--value--")
            covertManager.replacePlaceholder = "--value--"
        }
        chipTagCurly.setOnClickListener {
            editReplacePlaceholder.setText("{{value}}")
            covertManager.replacePlaceholder = "{{value}}"
        }
        chipTagBrackets.setOnClickListener {
            editReplacePlaceholder.setText("[VALUE]")
            covertManager.replacePlaceholder = "[VALUE]"
        }

        rgReplaceTargetMode.setOnCheckedChangeListener { _, checkedId ->
            covertManager.replaceCurrentLine = (checkedId == R.id.rbReplaceTargetCurrentLine)
            updateStatusUi()
        }

        rgReplaceSourceMode.setOnCheckedChangeListener { _, checkedId ->
            covertManager.replaceSourceMode = if (checkedId == R.id.rbReplaceSourceCustom) "custom" else "api"
            updateStatusUi()
        }

        btnSaveReplaceSettings.setOnClickListener {
            val placeholder = editReplacePlaceholder.text.toString().trim()
            val fallback = editReplaceFallbackValue.text.toString().trim()
            val url = editReplaceApiUrl.text.toString().trim()
            covertManager.replaceCurrentLine = rbReplaceTargetCurrentLine.isChecked
            covertManager.replacePlaceholder = placeholder
            if (fallback.isNotEmpty()) {
                covertManager.replaceFallbackValue = fallback
            }
            covertManager.replaceApiUrl = url
            covertManager.replaceSourceMode = if (rbReplaceSourceCustom.isChecked) "custom" else "api"
            updateStatusUi()
            val sourceLabel = if (covertManager.replaceSourceMode == "custom") "Pre-saved Text" else "API Data"
            val targetDesc = if (covertManager.replaceCurrentLine) {
                "Current Cursor Line"
            } else if (placeholder.isEmpty()) {
                "ALL text in writing area"
            } else {
                "\"$placeholder\""
            }
            Toast.makeText(this, "Replacement saved! Replaces $targetDesc with $sourceLabel (\"${covertManager.getEffectiveReplacementValue()}\")", Toast.LENGTH_LONG).show()
        }

        btnFetchApiValueNow.setOnClickListener {
            Toast.makeText(this, "Fetching latest API value...", Toast.LENGTH_SHORT).show()
            covertManager.fetchLatestApiValue { success, result ->
                runOnUiThread {
                    updateStatusUi()
                    Toast.makeText(this, if (success) "Fetched API Value: \"$result\"" else "API Fetch Result: $result", Toast.LENGTH_LONG).show()
                }
            }
        }

        // Hardware & Sensor Trigger Listeners
        switchRequireTrigger.setOnCheckedChangeListener { _, isChecked ->
            TriggerManager.setRequireTriggerEnabled(this, isChecked)
            layoutTriggerDetails.visibility = if (isChecked) View.VISIBLE else View.GONE
            updateStatusUi()
        }

        switchTriggerVolume.setOnCheckedChangeListener { _, isChecked ->
            TriggerManager.setVolumeTriggerEnabled(this, isChecked)
        }

        switchTriggerProximity.setOnCheckedChangeListener { _, isChecked ->
            TriggerManager.setProximityTriggerEnabled(this, isChecked)
            layoutProximitySensitivity.visibility = if (isChecked) View.VISIBLE else View.GONE
            if (isChecked) {
                tvTriggerProximityStatus.text = "Proximity Sensor: Monitoring Active"
            } else {
                tvTriggerProximityStatus.text = "Proximity Sensor: Disabled"
            }
        }

        rgProximitySensitivity.setOnCheckedChangeListener { _, checkedId ->
            val level = when (checkedId) {
                R.id.rbProxSensLow -> TriggerManager.SENSITIVITY_LOW
                R.id.rbProxSensHigh -> TriggerManager.SENSITIVITY_HIGH
                else -> TriggerManager.SENSITIVITY_MEDIUM
            }
            TriggerManager.setProximitySensitivity(this, level)
            tvProxSensDescription.text = when (level) {
                TriggerManager.SENSITIVITY_LOW -> "Low: Deliberate close cover required (~1.5cm). 1.5s cooldown prevents accidental triggers."
                TriggerManager.SENSITIVITY_HIGH -> "High: Quick responsive wave (~5cm). Fast 0.65s cooldown."
                else -> "Medium: Standard wave gesture (~3cm) with 1.0s cooldown to prevent double firing."
            }
        }

        switchTriggerHaptic.setOnCheckedChangeListener { _, isChecked ->
            TriggerManager.setHapticTriggerEnabled(this, isChecked)
        }

        switchTriggerEnter.setOnCheckedChangeListener { _, isChecked ->
            TriggerManager.setEnterTriggerEnabled(this, isChecked)
        }

        switchTriggerDelay.setOnCheckedChangeListener { _, isChecked ->
            TriggerManager.setDelayTriggerEnabled(this, isChecked)
            layoutTriggerDelaySettings.visibility = if (isChecked) View.VISIBLE else View.GONE
            updateStatusUi()
        }

        editTriggerDelayValue.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val num = s?.toString()?.toIntOrNull()
                if (num != null && num > 0) {
                    TriggerManager.setDelayValue(this@MainActivity, num)
                    tvDelayTriggerDescription.text = "Activates trigger automatically ${TriggerManager.getDelayFormatted(this@MainActivity)} after spectator pauses typing or secret is captured."
                }
            }
        })

        rgTriggerDelayUnit.setOnCheckedChangeListener { _, checkedId ->
            val unit = if (checkedId == R.id.rbDelayMinutes) TriggerManager.UNIT_MINUTES else TriggerManager.UNIT_SECONDS
            TriggerManager.setDelayUnit(this, unit)
            tvDelayTriggerDescription.text = "Activates trigger automatically ${TriggerManager.getDelayFormatted(this)} after spectator pauses typing or secret is captured."
        }

        fun applyDelayPreset(value: Int, unit: String) {
            TriggerManager.setDelayValue(this, value)
            TriggerManager.setDelayUnit(this, unit)
            editTriggerDelayValue.setText(value.toString())
            if (unit == TriggerManager.UNIT_MINUTES) rbDelayMinutes.isChecked = true else rbDelaySeconds.isChecked = true
            tvDelayTriggerDescription.text = "Activates trigger automatically ${TriggerManager.getDelayFormatted(this)} after spectator pauses typing or secret is captured."
            Toast.makeText(this, "Timer delay set to ${TriggerManager.getDelayFormatted(this)}", Toast.LENGTH_SHORT).show()
        }

        btnDelayPreset5s.setOnClickListener { applyDelayPreset(5, TriggerManager.UNIT_SECONDS) }
        btnDelayPreset10s.setOnClickListener { applyDelayPreset(10, TriggerManager.UNIT_SECONDS) }
        btnDelayPreset15s.setOnClickListener { applyDelayPreset(15, TriggerManager.UNIT_SECONDS) }
        btnDelayPreset30s.setOnClickListener { applyDelayPreset(30, TriggerManager.UNIT_SECONDS) }
        btnDelayPreset1m.setOnClickListener { applyDelayPreset(1, TriggerManager.UNIT_MINUTES) }
        btnDelayPreset2m.setOnClickListener { applyDelayPreset(2, TriggerManager.UNIT_MINUTES) }

        btnFireTriggerTest.setOnClickListener {
            TriggerManager.fireTrigger("Manual Test Button", this)
            updateStatusUi()
        }

        btnClearTriggerQueue.setOnClickListener {
            TriggerManager.clearPendingQueue()
            updateStatusUi()
            Toast.makeText(this, "Pending trigger queue cleared", Toast.LENGTH_SHORT).show()
        }

        btnEnableAccessibility.setOnClickListener {
            try {
                val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                startActivity(intent)
            } catch (_: Exception) {
                Toast.makeText(this, "Please open Android Settings > Accessibility", Toast.LENGTH_LONG).show()
            }
        }

        // Real-time callbacks for triggers in dialog
        TriggerManager.onPendingStateChanged = {
            runOnUiThread {
                tvTriggerPendingStatus.text = "Pending Queue: ${TriggerManager.getPendingSummary()}"
            }
        }

        TriggerManager.onProximityChanged = { isNear ->
            runOnUiThread {
                tvTriggerProximityStatus.text = if (isNear) {
                    "Proximity Sensor: NEAR (Hand Wave / Covered!)"
                } else {
                    "Proximity Sensor: FAR (Ready)"
                }
            }
        }

        TriggerManager.onTriggerFired = { source, summary ->
            runOnUiThread {
                updateStatusUi()
            }
        }

        TriggerManager.onDelayTimerTick = { secondsRemaining ->
            runOnUiThread {
                if (secondsRemaining > 0) {
                    tvTriggerDelayCountdown.text = "Timer Status: ⏳ Countdown (${secondsRemaining}s remaining)..."
                } else {
                    tvTriggerDelayCountdown.text = "Timer Status: Idle (Ready)"
                }
            }
        }

        editInjectUrl.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                covertManager.injectApiUrl = s?.toString() ?: ""
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        editInjectKey.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                covertManager.injectApiKey = s?.toString() ?: ""
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        btnTestInjectApi.setOnClickListener {
            val testWord = covertManager.capturedSecretWord.ifEmpty { "elephant" }
            Toast.makeText(this, "Dispatching '$testWord' to Inject API...", Toast.LENGTH_SHORT).show()
            covertManager.dispatchInjectApi(testWord) { success, msg ->
                runOnUiThread {
                    Toast.makeText(this, if (success) "Inject API Success ($msg)" else "Inject API Response: $msg", Toast.LENGTH_LONG).show()
                }
            }
        }

        editSandbox.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val txt = s?.toString() ?: ""
                if (txt.isEmpty()) {
                    covertManager.resetSession()
                }
                val lines = txt.split('\n').filter { it.trim().isNotEmpty() }
                val secret = covertManager.capturedSecretWord
                tvSandboxStatus.text = when {
                    lines.isEmpty() -> "Status: Ready on Line 1"
                    lines.size == 1 -> "Line 1: Covert input (${if (covertManager.isSecretWordCaptured) "Captured '$secret'" else "Typing covert sentence..."})"
                    else -> {
                        val spectatorNum = lines.size - 1
                        val letterIdx = spectatorNum - 1
                        val forcedChar = if (letterIdx < secret.length) "'${secret[letterIdx]}'" else "None (Done)"
                        "Line ${lines.size}: Spectator $spectatorNum (Letter: $forcedChar)"
                    }
                }
                updateStatusUi()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        btnClearSandbox.setOnClickListener {
            editSandbox.setText("")
            covertManager.resetSession()
            updateStatusUi()
        }

        btnClose.setOnClickListener {
            dialog.dismiss()
        }

        dialog.setOnShowListener {
            TriggerManager.startActiveSession(this)
        }

        dialog.setOnDismissListener {
            TriggerManager.onPendingStateChanged = null
            TriggerManager.onProximityChanged = null
            TriggerManager.onTriggerFired = null
            TriggerManager.onDelayTimerTick = null
            DeletePeekMemory.onDeletedWordChanged = null
        }

        dialog.show()
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        if (TriggerManager.isVolumeTriggerEnabled(this) &&
            (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP || keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN)) {
            val fired = TriggerManager.fireTrigger("Volume Hardware Key (Activity)", this)
            if (fired) return true
        } else if (TriggerManager.isEnterTriggerEnabled(this) &&
            (keyCode == android.view.KeyEvent.KEYCODE_ENTER || keyCode == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            val fired = TriggerManager.fireTrigger("Enter Hardware Key (Activity)", this)
            if (fired) return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: android.view.KeyEvent?): Boolean {
        if (TriggerManager.isVolumeTriggerEnabled(this) &&
            (keyCode == android.view.KeyEvent.KEYCODE_VOLUME_UP || keyCode == android.view.KeyEvent.KEYCODE_VOLUME_DOWN)) {
            return true
        } else if (TriggerManager.isEnterTriggerEnabled(this) &&
            (keyCode == android.view.KeyEvent.KEYCODE_ENTER || keyCode == android.view.KeyEvent.KEYCODE_NUMPAD_ENTER)) {
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun triggerStealthVibrate() {
        try {
            val vibrator = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            vibrator?.vibrate(VibrationEffect.createOneShot(50, 200))
        } catch (_: Exception) {}
    }
}

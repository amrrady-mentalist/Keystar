package com.example.customkeyboard

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration
import android.os.Build
import androidx.core.content.ContextCompat

/**
 * Resolves PixelBoard-inspired Material 3 Expressive themes, dynamic Android 12+ Monet
 * wallpaper palettes, keycap shapes, and layout style metrics.
 */
object KeyboardThemeManager {

    const val THEME_SYSTEM = "system"
    const val THEME_LIGHT = "light"
    const val THEME_DARK = "dark"
    const val THEME_MATERIAL_YOU = "material_you"
    const val THEME_PIXEL_EXPRESSIVE = "pixel_expressive"
    const val THEME_PITCH_BLACK = "pitch_black"
    const val THEME_LIQUID_GLASS = "liquid_glass"
    const val THEME_CUSTOM = "custom"
    const val THEME_PREMIUM = "premium"

    // Preference keys for the dedicated Theme page (single source of truth:
    // CustomKeyboardService references these constants, it does not redefine
    // the key strings).
    const val PREF_CUSTOM_THEME_COLOR = "custom_theme_color"
    const val PREF_KEYBOARD_OPACITY = "keyboard_opacity_percent"

    const val SHAPE_ROUNDED = "rounded"
    const val SHAPE_EXPRESSIVE_PILL = "expressive_pill"
    const val SHAPE_SHARP = "sharp"

    const val LAYOUT_CLASSIC = "classic"
    const val LAYOUT_PIXEL_EXPRESSIVE = "pixel_expressive"

    data class ThemePalette(
        val isDark: Boolean,
        val keyboardBg: Int,
        val keyBg: Int,
        val keyStroke: Int?,
        val specialKeyBg: Int,
        val spacebarBg: Int,
        val pressBg: Int,
        val textPrimary: Int,
        val textSecondary: Int,
        val accentBg: Int,
        val accentText: Int,
        val shiftActiveBg: Int,
        val shiftActiveIcon: Int,
        val suggestionChipBg: Int,
        val suggestionPrimaryBg: Int,
        val suggestionPrimaryText: Int,
        // Area 2: solid opaque backgrounds for the toolbar row and the
        // suggestion strip. Both equal keyboardBg in every palette below;
        // they exist as separate fields so applyCustomAndGlass() can leave
        // them opaque while keyboardBg goes translucent below 100% opacity.
        val topBarBg: Int,
        val suggestionBarBg: Int,
        val dividerColor: Int,
        val popupBg: Int,
        val popupStroke: Int?,
        val popupText: Int,
        val popupAccentBg: Int,
        val popupAccentText: Int,
        val popupDots: Int
    )

    data class MonetSystemColors(
        val neutral1_0: Int,
        val neutral1_50: Int,
        val neutral1_100: Int,
        val neutral1_600: Int,
        val neutral1_800: Int,
        val neutral1_900: Int,
        val neutral2_50: Int,
        val neutral2_100: Int,
        val neutral2_200: Int,
        val neutral2_700: Int,
        val neutral2_800: Int,
        val neutral2_900: Int,
        val accent1_100: Int,
        val accent1_200: Int,
        val accent1_600: Int,
        val accent1_700: Int,
        val accent1_900: Int,
        val accent2_50: Int,
        val accent2_100: Int,
        val accent2_700: Int,
        val accent2_800: Int,
        val accent2_900: Int
    )

    fun isSystemDark(context: Context): Boolean {
        return (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    }

    // Fix 2 (theme, 2026-12-01) — one-time migration for users who never
    // picked a theme. Root cause of "themes aren't applied": before v2
    // the fallback default for theme_override was "dark"; v2 changed
    // the fallback to "premium" in the service, ThemeActivity and
    // MainActivity. A user who had never stored a pick therefore went
    // from Dark (the old default) to Premium on the v2 update — and
    // Premium follows the ANDROID SYSTEM night mode, not the host app's
    // dark mode, so with the system in light mode (daytime) the keyboard
    // turned light even while the chat app behind it was dark. Nothing
    // was overriding a stored pick — there simply was no stored pick,
    // and the new default silently re-based the user.
    //
    // This writes "dark" once, ONLY when theme_override was never
    // stored at all, restoring the pre-v2 dark for existing users.
    // A stored pick (any value, including "light" and "premium") is
    // never overwritten — the Theme page selection stays authoritative.
    // New installs (no prefs yet) also get "dark" written here, which
    // is a deliberate change from the v2 "premium" fallback: the
    // keyboard is a dark tool by default, and Premium is still one tap
    // away in the Theme page. Call from CustomKeyboardService.onCreate,
    // ThemeActivity.onCreate and MainActivity.onCreate BEFORE they read
    // the saved theme, so the radio/summary and the activities' night
    // mode agree with what the service will resolve.
    fun ensureStoredTheme(prefs: SharedPreferences) {
        if (!prefs.contains("theme_override")) {
            prefs.edit().putString("theme_override", THEME_DARK).apply()
        }
    }

    fun isThemeDark(themeMode: String, systemDark: Boolean): Boolean {
        return when (themeMode) {
            THEME_PITCH_BLACK, THEME_DARK, THEME_LIQUID_GLASS -> true
            THEME_LIGHT -> false
            THEME_SYSTEM, THEME_MATERIAL_YOU, THEME_PIXEL_EXPRESSIVE, THEME_PREMIUM -> systemDark
            else -> true
        }
    }

    fun resolvePalette(context: Context, themeMode: String): ThemePalette {
        val systemDark = isSystemDark(context)
        val monet = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                MonetSystemColors(
                    neutral1_0 = ContextCompat.getColor(context, android.R.color.system_neutral1_0),
                    neutral1_50 = ContextCompat.getColor(context, android.R.color.system_neutral1_50),
                    neutral1_100 = ContextCompat.getColor(context, android.R.color.system_neutral1_100),
                    neutral1_600 = ContextCompat.getColor(context, android.R.color.system_neutral1_600),
                    neutral1_800 = ContextCompat.getColor(context, android.R.color.system_neutral1_800),
                    neutral1_900 = ContextCompat.getColor(context, android.R.color.system_neutral1_900),
                    neutral2_50 = ContextCompat.getColor(context, android.R.color.system_neutral2_50),
                    neutral2_100 = ContextCompat.getColor(context, android.R.color.system_neutral2_100),
                    neutral2_200 = ContextCompat.getColor(context, android.R.color.system_neutral2_200),
                    neutral2_700 = ContextCompat.getColor(context, android.R.color.system_neutral2_700),
                    neutral2_800 = ContextCompat.getColor(context, android.R.color.system_neutral2_800),
                    neutral2_900 = ContextCompat.getColor(context, android.R.color.system_neutral2_900),
                    accent1_100 = ContextCompat.getColor(context, android.R.color.system_accent1_100),
                    accent1_200 = ContextCompat.getColor(context, android.R.color.system_accent1_200),
                    accent1_600 = ContextCompat.getColor(context, android.R.color.system_accent1_600),
                    accent1_700 = ContextCompat.getColor(context, android.R.color.system_accent1_700),
                    accent1_900 = ContextCompat.getColor(context, android.R.color.system_accent1_900),
                    accent2_50 = ContextCompat.getColor(context, android.R.color.system_accent2_50),
                    accent2_100 = ContextCompat.getColor(context, android.R.color.system_accent2_100),
                    accent2_700 = ContextCompat.getColor(context, android.R.color.system_accent2_700),
                    accent2_800 = ContextCompat.getColor(context, android.R.color.system_accent2_800),
                    accent2_900 = ContextCompat.getColor(context, android.R.color.system_accent2_900)
                )
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }
        return resolvePalettePure(themeMode, systemDark, monet)
    }

    /**
     * Pure palette resolver without Context dependencies for unit tests and consistent theming.
     */
    fun resolvePalettePure(
        themeMode: String,
        systemDark: Boolean,
        monet: MonetSystemColors? = null
    ): ThemePalette {
        val effectiveTheme = if (themeMode == THEME_SYSTEM) {
            if (systemDark) THEME_DARK else THEME_LIGHT
        } else {
            themeMode
        }

        return when (effectiveTheme) {
            THEME_PITCH_BLACK -> ThemePalette(
                isDark = true,
                keyboardBg = 0xFF000000.toInt(),
                keyBg = 0xFF242424.toInt(),
                keyStroke = 0xFF262626.toInt(),
                specialKeyBg = 0xFF2E2E2E.toInt(),
                spacebarBg = 0xFF242424.toInt(),
                pressBg = 0xFF383838.toInt(),
                textPrimary = 0xFFFFFFFF.toInt(),
                textSecondary = 0xFF9E9E9E.toInt(),
                accentBg = 0xFF5A95FF.toInt(),
                accentText = 0xFFFFFFFF.toInt(),
                shiftActiveBg = 0x465A95FF,
                shiftActiveIcon = 0xFF5A95FF.toInt(),
                suggestionChipBg = 0xFF171717.toInt(),
                suggestionPrimaryBg = 0xFF1D2D4D.toInt(),
                suggestionPrimaryText = 0xFFD3E3FD.toInt(),
                topBarBg = 0xFF000000.toInt(),
                suggestionBarBg = 0xFF000000.toInt(),
                dividerColor = 0x2DFFFFFF,
                popupBg = 0xFF262626.toInt(),
                popupStroke = 0xFF383838.toInt(),
                popupText = 0xFFFFFFFF.toInt(),
                popupAccentBg = 0xFF5A95FF.toInt(),
                popupAccentText = 0xFFFFFFFF.toInt(),
                popupDots = 0xFF9E9E9E.toInt()
            )

            THEME_LIGHT -> ThemePalette(
                isDark = false,
                keyboardBg = 0xFFE8EAED.toInt(),
                keyBg = 0xFFFFFFFF.toInt(),
                keyStroke = 0xFFD5D8DF.toInt(),
                specialKeyBg = 0xFFD2D5DA.toInt(),
                spacebarBg = 0xFFFFFFFF.toInt(),
                pressBg = 0xFFD2D5DC.toInt(),
                textPrimary = 0xFF1F1F1F.toInt(),
                textSecondary = 0xFF6B7075.toInt(),
                // V3: solid blue Enter #0B57D0 with white glyph (Gboard
                // light), instead of the pale #A8C7FA Enter Amr saw in
                // v2. The pale blue stays as shiftActiveBg wash and
                // suggestionPrimaryBg tint below.
                accentBg = 0xFF0B57D0.toInt(),
                accentText = 0xFFFFFFFF.toInt(),
                shiftActiveBg = 0x46A8C7FA,
                shiftActiveIcon = 0xFF0B57D0.toInt(),
                suggestionChipBg = 0xFFF7F8FA.toInt(),
                suggestionPrimaryBg = 0xFFD3E3FD.toInt(),
                suggestionPrimaryText = 0xFF041E49.toInt(),
                topBarBg = 0xFFE8EAED.toInt(),
                suggestionBarBg = 0xFFE8EAED.toInt(),
                dividerColor = 0x23000000,
                popupBg = 0xFFFFFFFF.toInt(),
                popupStroke = 0xFFDADCE0.toInt(),
                popupText = 0xFF1F1F1F.toInt(),
                popupAccentBg = 0xFFD3E3FD.toInt(),
                popupAccentText = 0xFF041E49.toInt(),
                popupDots = 0xFF757575.toInt()
            )

            THEME_LIQUID_GLASS -> ThemePalette(
                isDark = true,
                keyboardBg = 0xFF121721.toInt(),
                keyBg = 0xFF2E3849.toInt(),
                keyStroke = 0xFF3D4B63.toInt(),
                specialKeyBg = 0xFF232C3D.toInt(),
                spacebarBg = 0xFF2E3849.toInt(),
                pressBg = 0xFF39465E.toInt(),
                textPrimary = 0xFFF4F7FC.toInt(),
                textSecondary = 0xFF90A0B8.toInt(),
                accentBg = 0xFF0A84FF.toInt(),
                accentText = 0xFFFFFFFF.toInt(),
                shiftActiveBg = 0xFF1F3C63.toInt(),
                shiftActiveIcon = 0xFF64D2FF.toInt(),
                suggestionChipBg = 0xFF1E2636.toInt(),
                suggestionPrimaryBg = 0xFF194270.toInt(),
                suggestionPrimaryText = 0xFFE6F2FF.toInt(),
                topBarBg = 0xFF121721.toInt(),
                suggestionBarBg = 0xFF121721.toInt(),
                dividerColor = 0x336482AD,
                popupBg = 0xFF2A3447.toInt(),
                popupStroke = 0xFF4C5E7D.toInt(),
                popupText = 0xFFF4F7FC.toInt(),
                popupAccentBg = 0xFF0A84FF.toInt(),
                popupAccentText = 0xFFFFFFFF.toInt(),
                popupDots = 0xFF9FB0C9.toInt()
            )

            THEME_MATERIAL_YOU -> {
                if (monet != null) {
                    if (systemDark) {
                        ThemePalette(
                            isDark = true,
                            keyboardBg = monet.neutral2_900,
                            keyBg = monet.neutral1_800,
                            keyStroke = blendWithAlpha(monet.neutral2_200, 0x28),
                            specialKeyBg = monet.neutral2_800,
                            spacebarBg = monet.neutral1_800,
                            pressBg = monet.neutral1_600,
                            textPrimary = monet.neutral1_50,
                            textSecondary = monet.neutral2_200,
                            accentBg = monet.accent1_200,
                            accentText = monet.accent1_900,
                            shiftActiveBg = monet.accent1_700,
                            shiftActiveIcon = monet.accent1_100,
                            suggestionChipBg = monet.neutral2_800,
                            suggestionPrimaryBg = monet.accent1_700,
                            suggestionPrimaryText = monet.accent1_100,
                            topBarBg = monet.neutral2_900,
                            suggestionBarBg = monet.neutral2_900,
                            dividerColor = blendWithAlpha(monet.neutral1_100, 0x2D),
                            popupBg = monet.neutral2_700,
                            popupStroke = blendWithAlpha(monet.neutral1_100, 0x30),
                            popupText = monet.neutral1_50,
                            popupAccentBg = monet.accent1_200,
                            popupAccentText = monet.accent1_900,
                            popupDots = monet.neutral2_200
                        )
                    } else {
                        ThemePalette(
                            isDark = false,
                            keyboardBg = monet.neutral2_100,
                            keyBg = monet.neutral1_0,
                            keyStroke = blendWithAlpha(monet.neutral2_700, 0x26),
                            specialKeyBg = monet.accent2_100,
                            spacebarBg = monet.neutral1_0,
                            pressBg = monet.neutral2_200,
                            textPrimary = monet.neutral1_900,
                            textSecondary = monet.neutral2_700,
                            accentBg = monet.accent1_600,
                            accentText = monet.neutral1_0,
                            shiftActiveBg = monet.accent1_100,
                            shiftActiveIcon = monet.accent1_900,
                            suggestionChipBg = monet.neutral1_0,
                            suggestionPrimaryBg = monet.accent1_100,
                            suggestionPrimaryText = monet.accent1_900,
                            topBarBg = monet.neutral2_100,
                            suggestionBarBg = monet.neutral2_100,
                            dividerColor = blendWithAlpha(monet.neutral1_900, 0x22),
                            popupBg = monet.neutral1_0,
                            popupStroke = blendWithAlpha(monet.neutral2_700, 0x30),
                            popupText = monet.neutral1_900,
                            popupAccentBg = monet.accent1_100,
                            popupAccentText = monet.accent1_900,
                            popupDots = monet.neutral2_700
                        )
                    }
                } else {
                    if (systemDark) {
                        ThemePalette(
                            isDark = true,
                            keyboardBg = 0xFF1F2329.toInt(),
                            keyBg = 0xFF3A4049.toInt(),
                            keyStroke = 0xFF444A57.toInt(),
                            specialKeyBg = 0xFF2E333E.toInt(),
                            spacebarBg = 0xFF3A4049.toInt(),
                            pressBg = 0xFF474E5C.toInt(),
                            textPrimary = 0xFFF2F4F8.toInt(),
                            textSecondary = 0xFFA5AEBC.toInt(),
                            accentBg = 0xFFA8C7FA.toInt(),
                            accentText = 0xFF041E49.toInt(),
                            shiftActiveBg = 0xFF284266.toInt(),
                            shiftActiveIcon = 0xFFD3E3FD.toInt(),
                            suggestionChipBg = 0xFF2B303A.toInt(),
                            suggestionPrimaryBg = 0xFF284266.toInt(),
                            suggestionPrimaryText = 0xFFD3E3FD.toInt(),
                            topBarBg = 0xFF1F2329.toInt(),
                            suggestionBarBg = 0xFF1F2329.toInt(),
                            dividerColor = 0x2DFFFFFF,
                            popupBg = 0xFF3A404D.toInt(),
                            popupStroke = 0xFF4D5566.toInt(),
                            popupText = 0xFFF2F4F8.toInt(),
                            popupAccentBg = 0xFFA8C7FA.toInt(),
                            popupAccentText = 0xFF041E49.toInt(),
                            popupDots = 0xFFA5AEBC.toInt()
                        )
                    } else {
                        ThemePalette(
                            isDark = false,
                            keyboardBg = 0xFFE5EAF2.toInt(),
                            keyBg = 0xFFFFFFFF.toInt(),
                            keyStroke = 0xFFCDD5E3.toInt(),
                            specialKeyBg = 0xFFD5DFED.toInt(),
                            spacebarBg = 0xFFFFFFFF.toInt(),
                            pressBg = 0xFFC5D0E0.toInt(),
                            textPrimary = 0xFF191D24.toInt(),
                            textSecondary = 0xFF596373.toInt(),
                            accentBg = 0xFF0B57D0.toInt(),
                            accentText = 0xFFFFFFFF.toInt(),
                            shiftActiveBg = 0xFFD3E3FD.toInt(),
                            shiftActiveIcon = 0xFF041E49.toInt(),
                            suggestionChipBg = 0xFFF7F9FC.toInt(),
                            suggestionPrimaryBg = 0xFFD3E3FD.toInt(),
                            suggestionPrimaryText = 0xFF041E49.toInt(),
                            topBarBg = 0xFFE5EAF2.toInt(),
                            suggestionBarBg = 0xFFE5EAF2.toInt(),
                            dividerColor = 0x24000000,
                            popupBg = 0xFFFFFFFF.toInt(),
                            popupStroke = 0xFFCCD4E0.toInt(),
                            popupText = 0xFF191D24.toInt(),
                            popupAccentBg = 0xFFD3E3FD.toInt(),
                            popupAccentText = 0xFF041E49.toInt(),
                            popupDots = 0xFF596373.toInt()
                        )
                    }
                }
            }

            THEME_PIXEL_EXPRESSIVE -> {
                if (monet != null) {
                    if (systemDark) {
                        ThemePalette(
                            isDark = true,
                            keyboardBg = monet.accent2_900,
                            keyBg = monet.neutral2_800,
                            keyStroke = blendWithAlpha(monet.accent1_100, 0x2E),
                            specialKeyBg = monet.accent2_800,
                            spacebarBg = monet.neutral1_800,
                            pressBg = monet.accent2_700,
                            textPrimary = monet.neutral1_50,
                            textSecondary = monet.neutral2_200,
                            accentBg = monet.accent1_200,
                            accentText = monet.accent1_900,
                            shiftActiveBg = monet.accent1_700,
                            shiftActiveIcon = monet.accent1_100,
                            suggestionChipBg = monet.neutral2_800,
                            suggestionPrimaryBg = monet.accent1_700,
                            suggestionPrimaryText = monet.accent1_100,
                            topBarBg = monet.accent2_900,
                            suggestionBarBg = monet.accent2_900,
                            dividerColor = blendWithAlpha(monet.accent1_100, 0x28),
                            popupBg = monet.accent2_700,
                            popupStroke = blendWithAlpha(monet.accent1_200, 0x45),
                            popupText = monet.neutral1_50,
                            popupAccentBg = monet.accent1_200,
                            popupAccentText = monet.accent1_900,
                            popupDots = monet.neutral2_200
                        )
                    } else {
                        ThemePalette(
                            isDark = false,
                            keyboardBg = monet.accent2_50,
                            keyBg = monet.neutral1_0,
                            keyStroke = blendWithAlpha(monet.accent2_700, 0x28),
                            specialKeyBg = monet.accent1_100,
                            spacebarBg = monet.neutral1_0,
                            pressBg = monet.accent2_100,
                            textPrimary = monet.neutral1_900,
                            textSecondary = monet.neutral2_700,
                            accentBg = monet.accent1_600,
                            accentText = monet.neutral1_0,
                            shiftActiveBg = monet.accent1_200,
                            shiftActiveIcon = monet.accent1_900,
                            suggestionChipBg = monet.neutral1_0,
                            suggestionPrimaryBg = monet.accent1_100,
                            suggestionPrimaryText = monet.accent1_900,
                            topBarBg = monet.accent2_50,
                            suggestionBarBg = monet.accent2_50,
                            dividerColor = blendWithAlpha(monet.accent2_700, 0x24),
                            popupBg = monet.neutral1_0,
                            popupStroke = blendWithAlpha(monet.accent2_700, 0x38),
                            popupText = monet.neutral1_900,
                            popupAccentBg = monet.accent1_600,
                            popupAccentText = monet.neutral1_0,
                            popupDots = monet.neutral2_700
                        )
                    }
                } else {
                    if (systemDark) {
                        ThemePalette(
                            isDark = true,
                            keyboardBg = 0xFF141821.toInt(),
                            keyBg = 0xFF2E3648.toInt(),
                            keyStroke = 0xFF3A4458.toInt(),
                            specialKeyBg = 0xFF242C3D.toInt(),
                            spacebarBg = 0xFF2E3648.toInt(),
                            pressBg = 0xFF3D485E.toInt(),
                            textPrimary = 0xFFF1F5FC.toInt(),
                            textSecondary = 0xFF9AA7BD.toInt(),
                            accentBg = 0xFFA8C7FA.toInt(),
                            accentText = 0xFF041E49.toInt(),
                            shiftActiveBg = 0xFF004A77.toInt(),
                            shiftActiveIcon = 0xFFC2E7FF.toInt(),
                            suggestionChipBg = 0xFF212836.toInt(),
                            suggestionPrimaryBg = 0xFF004A77.toInt(),
                            suggestionPrimaryText = 0xFFC2E7FF.toInt(),
                            topBarBg = 0xFF141821.toInt(),
                            suggestionBarBg = 0xFF141821.toInt(),
                            dividerColor = 0x2DA8C7FA,
                            popupBg = 0xFF2E3748.toInt(),
                            popupStroke = 0xFF4A5975.toInt(),
                            popupText = 0xFFF1F5FC.toInt(),
                            popupAccentBg = 0xFFA8C7FA.toInt(),
                            popupAccentText = 0xFF041E49.toInt(),
                            popupDots = 0xFF9AA7BD.toInt()
                        )
                    } else {
                        ThemePalette(
                            isDark = false,
                            keyboardBg = 0xFFECF1F9.toInt(),
                            keyBg = 0xFFFFFFFF.toInt(),
                            keyStroke = 0xFFD0DAEA.toInt(),
                            specialKeyBg = 0xFFD3E3FD.toInt(),
                            spacebarBg = 0xFFFFFFFF.toInt(),
                            pressBg = 0xFFC2D5F5.toInt(),
                            textPrimary = 0xFF151B26.toInt(),
                            textSecondary = 0xFF525E73.toInt(),
                            accentBg = 0xFF0B57D0.toInt(),
                            accentText = 0xFFFFFFFF.toInt(),
                            shiftActiveBg = 0xFFA8C7FA.toInt(),
                            shiftActiveIcon = 0xFF041E49.toInt(),
                            suggestionChipBg = 0xFFFFFFFF.toInt(),
                            suggestionPrimaryBg = 0xFFD3E3FD.toInt(),
                            suggestionPrimaryText = 0xFF041E49.toInt(),
                            topBarBg = 0xFFECF1F9.toInt(),
                            suggestionBarBg = 0xFFECF1F9.toInt(),
                            dividerColor = 0x240B57D0,
                            popupBg = 0xFFFFFFFF.toInt(),
                            popupStroke = 0xFFC7D3E6.toInt(),
                            popupText = 0xFF151B26.toInt(),
                            popupAccentBg = 0xFF0B57D0.toInt(),
                            popupAccentText = 0xFFFFFFFF.toInt(),
                            popupDots = 0xFF525E73.toInt()
                        )
                    }
                }
            }

            THEME_PREMIUM -> if (systemDark) {
                // V3-fix1 (PixelBoard/Gboard, exact): Premium dark is now
                // the Gboard dark palette, measured from Amr's screenshot:
                // panel #1E1F21, keys #38393B, specials #454746 (LIGHTER
                // than letters — the v3 darker specials + black panel is
                // what read as "almost all the same and pitch black"),
                // Enter #A8C7FA + dark-navy glyph, labels #E2E3E5. It
                // differs from Dark only by following system night mode.
                ThemePalette(
                    isDark = true,
                    keyboardBg = 0xFF1E1F21.toInt(),
                    keyBg = 0xFF38393B.toInt(),
                    keyStroke = 0xFF48484A.toInt(),
                    specialKeyBg = 0xFF454746.toInt(),
                    spacebarBg = 0xFF38393B.toInt(),
                    pressBg = 0xFF545456.toInt(),
                    textPrimary = 0xFFE2E3E5.toInt(),
                    textSecondary = 0xFFAEAEB2.toInt(),
                    accentBg = 0xFFA8C7FA.toInt(),
                    accentText = 0xFF041E49.toInt(),
                    shiftActiveBg = 0xFFA8C7FA.toInt(),
                    shiftActiveIcon = 0xFF041E49.toInt(),
                    suggestionChipBg = 0xFF2B2D30.toInt(),
                    suggestionPrimaryBg = 0xFF1F3C63.toInt(),
                    suggestionPrimaryText = 0xFFE6F2FF.toInt(),
                    dividerColor = 0x2EFFFFFF,
                    popupBg = 0xFF2A2A2C.toInt(),
                    popupStroke = 0xFF4C4C4E.toInt(),
                    popupText = 0xFFFFFFFF.toInt(),
                    popupAccentBg = 0xFFA8C7FA.toInt(),
                    popupAccentText = 0xFF041E49.toInt(),
                    popupDots = 0xFFAEAEB2.toInt(),
                    topBarBg = 0xFF1E1F21.toInt(),
                    suggestionBarBg = 0xFF1E1F21.toInt()
                )
            } else {
                // Premium light (spec 2.1): #E8EAED panel, white keys,
                // #D2D5DA specials, #0B57D0 accent.
                ThemePalette(
                    isDark = false,
                    keyboardBg = 0xFFE8EAED.toInt(),
                    keyBg = 0xFFFFFFFF.toInt(),
                    keyStroke = 0xFFC9CDD3.toInt(),
                    specialKeyBg = 0xFFD2D5DA.toInt(),
                    spacebarBg = 0xFFFFFFFF.toInt(),
                    pressBg = 0xFFD2D5DC.toInt(),
                    textPrimary = 0xFF1F1F1F.toInt(),
                    textSecondary = 0xFF6B7075.toInt(),
                    accentBg = 0xFF0B57D0.toInt(),
                    accentText = 0xFFFFFFFF.toInt(),
                    shiftActiveBg = 0xFF0B57D0.toInt(),
                    shiftActiveIcon = 0xFFFFFFFF.toInt(),
                    suggestionChipBg = 0xFFF7F8FA.toInt(),
                    suggestionPrimaryBg = 0xFFD3E3FD.toInt(),
                    suggestionPrimaryText = 0xFF041E49.toInt(),
                    dividerColor = 0x23000000,
                    popupBg = 0xFFFFFFFF.toInt(),
                    popupStroke = 0xFFDADCE0.toInt(),
                    popupText = 0xFF1F1F1F.toInt(),
                    popupAccentBg = 0xFF0B57D0.toInt(),
                    popupAccentText = 0xFFFFFFFF.toInt(),
                    popupDots = 0xFF757575.toInt(),
                    topBarBg = 0xFFE8EAED.toInt(),
                    suggestionBarBg = 0xFFE8EAED.toInt()
                )
            }

            // V3-fix1 (PixelBoard/Gboard, exact): measured from Amr's
            // Gboard screenshot — panel #1E1F21 (NOT black), keys #38393B,
            // specials #454746 (lighter than letters), spacebar #38393B,
            // Enter #A8C7FA + #041E49 glyph, labels #E2E3E5 (median glyph
            // colour). The v3 black panel + #2C2C2E specials read as one
            // pitch-black slab; these three distinct greys are the fix.
            else -> ThemePalette(
                isDark = true,
                keyboardBg = 0xFF1E1F21.toInt(),
                keyBg = 0xFF38393B.toInt(),
                keyStroke = 0xFF47494D.toInt(),
                specialKeyBg = 0xFF454746.toInt(),
                spacebarBg = 0xFF38393B.toInt(),
                pressBg = 0xFF4D4E52.toInt(),
                textPrimary = 0xFFE2E3E5.toInt(),
                textSecondary = 0xFF9AA0A6.toInt(),
                accentBg = 0xFFA8C7FA.toInt(),
                accentText = 0xFF041E49.toInt(),
                shiftActiveBg = 0x46A8C7FA,
                shiftActiveIcon = 0xFFA8C7FA.toInt(),
                suggestionChipBg = 0xFF2B2D30.toInt(),
                suggestionPrimaryBg = 0xFF2B4266.toInt(),
                suggestionPrimaryText = 0xFFD3E3FD.toInt(),
                topBarBg = 0xFF000000.toInt(),
                suggestionBarBg = 0xFF000000.toInt(),
                dividerColor = 0x2DFFFFFF,
                popupBg = 0xFF32353A.toInt(),
                popupStroke = null,
                popupText = 0xFFE2E3E5.toInt(),
                popupAccentBg = 0xFFA8C7FA.toInt(),
                popupAccentText = 0xFF041E49.toInt(),
                popupDots = 0xFFB0B0B0.toInt()
            )
        }
    }

    // V3-fix1 (PixelBoard Belka, exact): Rounded and Pill are BOTH the pill
    // radius — 22dp, which is half the visible key height at Normal
    // (60dp row - 2x8dp inset = 44dp). PixelBoard states no dp number;
    // it only forces Gboard's Belka flags (belka_rounded_keyboard,
    // more_pill_keys, enable_rounded_keys), and a pill key's radius is
    // its height / 2 by definition. CustomKeyboardService computes the
    // exact pill per height pref; this 22dp is the Normal-height value
    // for callers without a row height. Sharp stays 2dp. This supersedes
    // v3's 11dp rounded / 20dp pill (which Amr said did not match Gboard).
    fun getKeyRadiusDp(themeMode: String, keyShape: String): Int {
        return when (keyShape) {
            SHAPE_EXPRESSIVE_PILL -> 22
            SHAPE_SHARP -> 2
            else -> 22
        }
    }

    // Premium (AREA 1): special keys share the letter-key radius
    // (was 24dp pill / 5dp sharp). Enter included.
    fun getSpecialKeyRadiusDp(themeMode: String, keyShape: String): Int {
        return getKeyRadiusDp(themeMode, keyShape)
    }

    // V3-fix1 (PixelBoard/Gboard, exact): the stroke is ALWAYS OFF.
    // Gboard / PixelBoard Belka keys have no outline — separation is
    // colour + gap only. All 15 keyBackground() call sites now pass
    // showStroke = false as well; this gate is the second lock, so no
    // code path can paint a key outline. The Theme page "key borders"
    // switch (show_key_borders) is now a no-op and is kept only so the
    // preference does not crash on read; hiding it is a later UI pass.
    // `themeMode` / `showKeyBorders` / `isDark` are kept so callers
    // do not change.
    fun shouldShowKeyStroke(themeMode: String, showKeyBorders: Boolean, isDark: Boolean = true): Boolean {
        return false
    }

    private fun blendWithAlpha(color: Int, alpha: Int): Int {
        return (alpha.coerceIn(0, 255) shl 24) or (color and 0x00FFFFFF)
    }

    /**
     * Theme-page overlay (Part B): applies a user-picked custom colour and/or
     * liquid-glass translucency on top of any resolved base palette.
     *
     * ASSUMPTION — custom colour is ACCENT-FIRST (approved direction: colour
     * choice first). It recolours the accent surfaces only: accentBg,
     * accentText, popupAccentBg, popupAccentText, shiftActiveBg,
     * shiftActiveIcon, suggestionPrimaryBg and suggestionPrimaryText.
     * It deliberately does NOT change keyboardBg / keyBg / specialKeyBg /
     * spacebarBg / text colours: the background and the keys keep the base
     * palette (dark by default for THEME_CUSTOM, see note below), so a loud
     * custom colour cannot wreck key legibility. If Amr later wants the
     * background/keys to derive from the custom colour, that is a one-line
     * change here (tint keyboardBg/keyBg from customColor) — it is not done
     * in this pass.
     *
     * NOTE — THEME_CUSTOM has no palette of its own in resolvePalettePure:
     * it falls through to the existing `else` branch, i.e. the exact
     * THEME_DARK palette, and isThemeDark() likewise treats it as dark
     * (its `else -> true`). The custom colour is then layered on top here.
     *
     * Byte-identical guarantee: when customColor is null or -1 (no colour
     * picked) AND opacityPercent is 100, the returned palette is the base
     * palette unchanged — all 7 existing palettes are untouched.
     *
     * LIQUID GLASS — opacityPercent is clamped to 50..100 (default 100).
     * Below 100 the keyboard/key backgrounds become translucent and the key
     * stroke switches to the liquid-glass stroke colour (#3D4B63, the stroke
     * of the THEME_LIQUID_GLASS palette #121721/#242C3C/#3D4B63), which reads
     * as frosted glass. This is NOT real blur: a true frosted blur needs
     * WindowManager blur (API 31+ setBackgroundBlurRadius on the IME window),
     * which this IME does not use, so no blur is claimed here. Translucency
     * only shows an effect where something is behind the keyboard window;
     * over an opaque app it simply looks like a slightly different solid
     * colour. getGlassHighlightColor() supplies a soft white top highlight
     * (~12% alpha) for key backgrounds that want the glass sheen.
     */
    fun applyCustomAndGlass(
        base: ThemePalette,
        customColor: Int?,
        opacityPercent: Int
    ): ThemePalette {
        var result = base

        if (customColor != null && customColor != -1) {
            val onAccent = contrastingTextOn(customColor)
            result = result.copy(
                accentBg = customColor,
                accentText = onAccent,
                popupAccentBg = customColor,
                popupAccentText = onAccent,
                // 0x46 alpha matches the existing shiftActiveBg convention
                // (e.g. dark palette shiftActiveBg = 0x46A8C7FA).
                shiftActiveBg = blendWithAlpha(customColor, 0x46),
                shiftActiveIcon = customColor,
                // Translucent wash of the custom colour, same 0x46 alpha as
                // the shift wash, so the primary suggestion reads as a tint
                // of the custom colour rather than a solid block of it.
                suggestionPrimaryBg = blendWithAlpha(customColor, 0x46),
                suggestionPrimaryText = onAccent
            )
        }

        // Area 2: topBarBg / suggestionBarBg are deliberately NOT touched
        // here — the toolbar row and suggestion strip stay fully opaque
        // even while the keyboard background goes translucent.
        val opacity = opacityPercent.coerceIn(50, 100)
        if (opacity < 100) {
            val alpha = opacity * 255 / 100
            result = result.copy(
                keyboardBg = blendWithAlpha(result.keyboardBg, alpha),
                // Keys stay slightly more opaque than the background so the
                // key grid still reads over a translucent background.
                keyBg = blendWithAlpha(result.keyBg, minOf(255, alpha + 20)),
                // Liquid-glass stroke, replacing the base stroke while glass
                // mode is active (subtle, lighter than the dark strokes).
                keyStroke = blendWithAlpha(0xFF3D4B63.toInt(), alpha)
            )
        }

        return result
    }

    /**
     * White text on dark colours, dark-navy (#041E49 — the navy already used
     * for accentText in the light/material palettes) on light colours.
     * Uses relative luminance (sRGB, threshold 0.5); the alpha channel of
     * the supplied colour is ignored.
     */
    fun contrastingTextOn(color: Int): Int {
        fun channel(c: Int): Double {
            val s = c / 255.0
            return if (s <= 0.03928) s / 12.92 else Math.pow((s + 0.055) / 1.055, 2.4)
        }
        val r = channel((color shr 16) and 0xFF)
        val g = channel((color shr 8) and 0xFF)
        val b = channel(color and 0xFF)
        val luminance = 0.2126 * r + 0.7152 * g + 0.0722 * b
        return if (luminance > 0.5) 0xFF041E49.toInt() else 0xFFFFFFFF.toInt()
    }

    /**
     * Soft white top highlight for liquid-glass key backgrounds (~12% alpha,
     * i.e. alpha 31/255). Provided for the Theme page / key-rendering pass;
     * not yet consumed by any key background in this pass.
     */
    fun getGlassHighlightColor(): Int {
        return blendWithAlpha(0xFFFFFFFF.toInt(), 31)
    }
}

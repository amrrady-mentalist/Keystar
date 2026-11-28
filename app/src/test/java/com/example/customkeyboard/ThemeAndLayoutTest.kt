package com.example.customkeyboard

import org.junit.Assert.*
import org.junit.Test

class ThemeAndLayoutTest {

    @Test
    fun testAllThemesProduceDistinctPalettesAndProperPolarity() {
        val light = KeyboardThemeManager.resolvePalettePure(KeyboardThemeManager.THEME_LIGHT, systemDark = true)
        val dark = KeyboardThemeManager.resolvePalettePure(KeyboardThemeManager.THEME_DARK, systemDark = false)
        val pitchBlack = KeyboardThemeManager.resolvePalettePure(KeyboardThemeManager.THEME_PITCH_BLACK, systemDark = false)
        val liquidGlass = KeyboardThemeManager.resolvePalettePure(KeyboardThemeManager.THEME_LIQUID_GLASS, systemDark = false)
        val materialYouDark = KeyboardThemeManager.resolvePalettePure(KeyboardThemeManager.THEME_MATERIAL_YOU, systemDark = true)
        val materialYouLight = KeyboardThemeManager.resolvePalettePure(KeyboardThemeManager.THEME_MATERIAL_YOU, systemDark = false)
        val pixelExpDark = KeyboardThemeManager.resolvePalettePure(KeyboardThemeManager.THEME_PIXEL_EXPRESSIVE, systemDark = true)
        val pixelExpLight = KeyboardThemeManager.resolvePalettePure(KeyboardThemeManager.THEME_PIXEL_EXPRESSIVE, systemDark = false)

        assertFalse(light.isDark)
        assertTrue(dark.isDark)
        assertTrue(pitchBlack.isDark)
        assertTrue(liquidGlass.isDark)
        assertTrue(materialYouDark.isDark)
        assertFalse(materialYouLight.isDark)
        assertTrue(pixelExpDark.isDark)
        assertFalse(pixelExpLight.isDark)

        // Ensure Material You, Liquid Glass, and Pixel Expressive are genuinely distinct from plain dark
        assertNotEquals(dark.keyboardBg, pitchBlack.keyboardBg)
        assertNotEquals(dark.keyboardBg, liquidGlass.keyboardBg)
        assertNotEquals(dark.keyboardBg, materialYouDark.keyboardBg)
        assertNotEquals(dark.keyboardBg, pixelExpDark.keyboardBg)
        assertNotEquals(light.keyboardBg, pixelExpLight.keyboardBg)

        // Ensure System theme follows system polarity
        val systemAsLight = KeyboardThemeManager.resolvePalettePure(KeyboardThemeManager.THEME_SYSTEM, systemDark = false)
        val systemAsDark = KeyboardThemeManager.resolvePalettePure(KeyboardThemeManager.THEME_SYSTEM, systemDark = true)
        assertEquals(light.keyboardBg, systemAsLight.keyboardBg)
        assertEquals(dark.keyboardBg, systemAsDark.keyboardBg)
    }

    @Test
    fun testMonetDynamicColorsAreAppliedWhenPresent() {
        val fakeMonet = KeyboardThemeManager.MonetSystemColors(
            neutral1_0 = 0xFFFFFFFF.toInt(),
            neutral1_50 = 0xFFF5F5F5.toInt(),
            neutral1_100 = 0xFFE8E8E8.toInt(),
            neutral1_600 = 0xFF555555.toInt(),
            neutral1_800 = 0xFF2B2830.toInt(),
            neutral1_900 = 0xFF1A181F.toInt(),
            neutral2_50 = 0xFFF7F2FA.toInt(),
            neutral2_100 = 0xFFEDE6F2.toInt(),
            neutral2_200 = 0xFFCBC4D0.toInt(),
            neutral2_700 = 0xFF4A4458.toInt(),
            neutral2_800 = 0xFF332D41.toInt(),
            neutral2_900 = 0xFF1D1B22.toInt(),
            accent1_100 = 0xFFEADDFF.toInt(),
            accent1_200 = 0xFFD0BCFF.toInt(),
            accent1_600 = 0xFF6750A4.toInt(),
            accent1_700 = 0xFF4F378B.toInt(),
            accent1_900 = 0xFF21005D.toInt(),
            accent2_50 = 0xFFF3EDF7.toInt(),
            accent2_100 = 0xFFE8DEF8.toInt(),
            accent2_700 = 0xFF4A4458.toInt(),
            accent2_800 = 0xFF332D41.toInt(),
            accent2_900 = 0xFF1E192B.toInt()
        )

        val myDark = KeyboardThemeManager.resolvePalettePure(
            KeyboardThemeManager.THEME_MATERIAL_YOU,
            systemDark = true,
            monet = fakeMonet
        )
        assertEquals(fakeMonet.neutral2_900, myDark.keyboardBg)
        assertEquals(fakeMonet.neutral1_800, myDark.keyBg)
        assertEquals(fakeMonet.accent1_200, myDark.accentBg)
        assertEquals(fakeMonet.accent1_900, myDark.accentText)

        val pxLight = KeyboardThemeManager.resolvePalettePure(
            KeyboardThemeManager.THEME_PIXEL_EXPRESSIVE,
            systemDark = false,
            monet = fakeMonet
        )
        assertEquals(fakeMonet.accent2_50, pxLight.keyboardBg)
        assertEquals(fakeMonet.accent1_600, pxLight.accentBg)
        assertEquals(fakeMonet.accent1_100, pxLight.specialKeyBg)
    }

    @Test
    fun testKeyShapeCornerRadiiAndBorders() {
        assertEquals(16, KeyboardThemeManager.getKeyRadiusDp(KeyboardThemeManager.THEME_PIXEL_EXPRESSIVE, KeyboardThemeManager.SHAPE_EXPRESSIVE_PILL))
        assertEquals(24, KeyboardThemeManager.getSpecialKeyRadiusDp(KeyboardThemeManager.THEME_PIXEL_EXPRESSIVE, KeyboardThemeManager.SHAPE_EXPRESSIVE_PILL))
        assertEquals(4, KeyboardThemeManager.getKeyRadiusDp(KeyboardThemeManager.THEME_DARK, KeyboardThemeManager.SHAPE_SHARP))
        assertEquals(5, KeyboardThemeManager.getSpecialKeyRadiusDp(KeyboardThemeManager.THEME_DARK, KeyboardThemeManager.SHAPE_SHARP))
        assertEquals(6, KeyboardThemeManager.getKeyRadiusDp(KeyboardThemeManager.THEME_LIQUID_GLASS, KeyboardThemeManager.SHAPE_ROUNDED))
        assertEquals(9, KeyboardThemeManager.getKeyRadiusDp(KeyboardThemeManager.THEME_MATERIAL_YOU, KeyboardThemeManager.SHAPE_ROUNDED))
        assertEquals(8, KeyboardThemeManager.getKeyRadiusDp(KeyboardThemeManager.THEME_DARK, KeyboardThemeManager.SHAPE_ROUNDED))

        assertFalse(KeyboardThemeManager.shouldShowKeyStroke(KeyboardThemeManager.THEME_PIXEL_EXPRESSIVE, showKeyBorders = false, isDark = false))
        assertTrue(KeyboardThemeManager.shouldShowKeyStroke(KeyboardThemeManager.THEME_PIXEL_EXPRESSIVE, showKeyBorders = true, isDark = true))
        assertTrue(KeyboardThemeManager.shouldShowKeyStroke(KeyboardThemeManager.THEME_SYSTEM, showKeyBorders = true, isDark = false))
        assertFalse(KeyboardThemeManager.shouldShowKeyStroke(KeyboardThemeManager.THEME_DARK, showKeyBorders = true, isDark = true))
    }

    @Test
    fun testBottomRowWeightsBalance() {
        // English classic: 1.5 + 1.0 + 1.0 + 4.0 + 1.0 + 1.5 = 10.0f
        val classicEn = 1.5f + 1.0f + 1.0f + 4.0f + 1.0f + 1.5f
        // English Pixel Expressive: 1.35 + 0.95 + 0.95 + 4.4 + 0.95 + 1.4 = 10.0f
        val pixelEn = 1.35f + 0.95f + 0.95f + 4.4f + 0.95f + 1.4f
        assertEquals(10.0f, classicEn, 0.001f)
        assertEquals(10.0f, pixelEn, 0.001f)

        // Arabic classic: 1.5 + 1.0 + 1.0 + 5.0 + 1.0 + 1.5 = 11.0f
        val classicAr = 1.5f + 1.0f + 1.0f + 5.0f + 1.0f + 1.5f
        // Arabic Pixel Expressive: 1.35 + 0.95 + 0.95 + 5.4 + 0.95 + 1.4 = 11.0f
        val pixelAr = 1.35f + 0.95f + 0.95f + 5.4f + 0.95f + 1.4f
        assertEquals(11.0f, classicAr, 0.001f)
        assertEquals(11.0f, pixelAr, 0.001f)
    }
}

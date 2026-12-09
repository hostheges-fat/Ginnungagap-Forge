package com.hoeteam.opendroidchat

import com.hoeteam.opendroidchat.data.FontScale
import com.hoeteam.opendroidchat.data.ThemeMode
import org.junit.Assert.assertEquals
import org.junit.Test

class AppearanceSettingsTest {

    @Test
    fun newInstallFollowsSystemByDefault() {
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromPreferences(null, null))
    }

    @Test
    fun legacyExplicitLightAndDarkChoicesArePreserved() {
        assertEquals(ThemeMode.LIGHT, ThemeMode.fromPreferences(null, false))
        assertEquals(ThemeMode.DARK, ThemeMode.fromPreferences(null, true))
    }

    @Test
    fun newThemeChoiceOverridesLegacyBoolean() {
        assertEquals(ThemeMode.SYSTEM, ThemeMode.fromPreferences("system", true))
        assertEquals(ThemeMode.LIGHT, ThemeMode.fromPreferences("light", true))
        assertEquals(ThemeMode.DARK, ThemeMode.fromPreferences("dark", false))
    }

    @Test
    fun fontScaleIsClampedAndRejectsNonFiniteValues() {
        assertEquals(FontScale.DEFAULT, FontScale.normalize(Float.NaN), 0f)
        assertEquals(FontScale.DEFAULT, FontScale.normalize(Float.POSITIVE_INFINITY), 0f)
        assertEquals(FontScale.MIN, FontScale.normalize(0.1f), 0f)
        assertEquals(FontScale.MAX, FontScale.normalize(2f), 0f)
        assertEquals(1.1f, FontScale.normalize(1.1f), 0f)
    }
}

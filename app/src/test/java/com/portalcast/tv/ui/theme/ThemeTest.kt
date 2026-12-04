package com.portalcast.tv.ui.theme

import com.portalcast.tv.data.model.Preferences
import com.portalcast.tv.data.repo.mergedWith
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ThemeTest {
    @After fun reset() = AppColors.use(ThemeId.Classic)

    @Test fun keysMatchTheWebApp() {
        assertEquals(listOf("classic", "minimal", "console"), ThemeId.entries.map { it.key })
        assertEquals(ThemeId.Minimal, ThemeId.of("minimal"))
        assertNull(ThemeId.of("glitter"))
        assertNull(ThemeId.of(null))
    }

    @Test fun colorsFollowTheTheme() {
        assertEquals(paletteOf(ThemeId.Classic).background, AppColors.Background)
        AppColors.use(ThemeId.Minimal)
        assertEquals(ThemeId.Minimal, AppColors.theme)
        assertEquals(paletteOf(ThemeId.Minimal).background, AppColors.Background)
        assertEquals(paletteOf(ThemeId.Minimal).primaryIdle, AppColors.PrimaryIdle)
        AppColors.use(ThemeId.Console)
        assertEquals(paletteOf(ThemeId.Console).focus, AppColors.Focus)
    }

    @Test fun themeSurvivesAPreferencesMerge() {
        val merged = Preferences(theme = "minimal", favorites = listOf("1")).mergedWith(Preferences(recentSearches = listOf("x")))
        assertEquals("minimal", merged.theme)
        assertEquals("console", merged.mergedWith(Preferences(theme = "console")).theme)
        assertEquals(listOf("1"), merged.favorites)
    }
}

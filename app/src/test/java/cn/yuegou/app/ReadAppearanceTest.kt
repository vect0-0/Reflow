package cn.yuegou.app

import androidx.datastore.preferences.core.*
import org.junit.Assert.*
import org.junit.Test

class ReadAppearanceTest {
    @Test fun newInstallUsesWarmWhiteWithoutLosingExplicitWarmPreference() {
        val prefs = migrateAppearance(emptyPreferences(), true)
        assertNull(prefs[themeKey])
        assertEquals(ReadAppearance(ReadTheme.PROOF, true), prefs.readAppearance())
    }

    @Test fun migratesExplicitDarkAndLightRegardlessOfCurrentSystem() {
        for (dark in listOf(false, true)) for (warm in listOf(false, true)) {
            val prefs = migrateAppearance(preferencesOf(legacyDarkKey to dark), warm)
            assertNull(prefs[legacyDarkKey])
            assertEquals(ReadAppearance(ReadTheme.ORIGINAL, warm), prefs.readAppearance())
        }
    }

    @Test fun newChoicesSurviveRetryAndUnrelatedSettingsArePreserved() {
        val sort = stringPreferencesKey("shelfSort")
        val prefs = preferencesOf(legacyDarkKey to false, themeKey to "QUEST", warmKey to false, sort to "RECENT")
        val result = migrateAppearance(prefs, true)
        assertEquals(ReadAppearance(ReadTheme.QUEST, false), result.readAppearance())
        assertEquals("RECENT", result[sort])
        assertEquals(result, migrateAppearance(result, true))
    }

    @Test fun existingThemeIdsSurviveAndNightHasIndependentWarmth() {
        assertEquals(listOf("ORIGINAL", "PROOF", "QUEST", "PIXEL", "NIGHT"), ReadTheme.entries.map { it.name })
        for (theme in ReadTheme.entries) {
            val prefs = preferencesOf(themeKey to theme.name)
            val original = prefs.readAppearance()
            assertEquals(theme, original.theme)
            val style = original.displayStyle
            assertEquals(0, style.pageOverlay)
            if (theme == ReadTheme.ORIGINAL) assertNull(style.pageTones) else assertNotNull(style.pageTones)
            assertEquals(style.copy(pageOverlay = 0x2effac48), original.copy(warm = true).displayStyle)
        }
    }

    @Test fun retiredSelectionsMigrateToOriginal() {
        for (id in listOf("DIM", "REVIEW")) for (warm in listOf(true, false)) {
            val prefs = migrateAppearance(preferencesOf(themeKey to id, warmKey to warm), !warm)
            assertEquals("ORIGINAL", prefs[themeKey])
            assertEquals(ReadAppearance(ReadTheme.ORIGINAL, warm), prefs.readAppearance())
        }
    }

    @Test fun unknownThemeFallsBackWithoutDiscardingWarmth() {
        val prefs = preferencesOf(themeKey to "unavailable", warmKey to true)
        assertEquals(ReadAppearance(ReadTheme.ORIGINAL, true), prefs.readAppearance())
    }
}

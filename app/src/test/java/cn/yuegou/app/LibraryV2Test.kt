package cn.yuegou.app

import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import cn.yuegou.storage.Book
import cn.yuegou.storage.BookSource
import org.junit.Assert.*
import org.junit.Test

class LibraryV2Test {
    @Test fun sharedTextKeepsValidUrlsAndRejectsCredentialsAndNonWebSchemes() {
        assertEquals(listOf("https://example.org/a?x=1&y=2","http://example.net/b"),
            sharedLinks("链接 https://example.org/a?x=1&y=2。还有 http://example.net/b"))
        assertTrue(sharedLinks("file:///tmp/test https://user@example.com/ https:///a").isEmpty())
    }

    @Test fun hiddenAndOtherFolderAliasesDoNotLeakIntoResults() {
        val b=Book("id","local.pdf",1,2,sources=listOf(BookSource("B","hidden.pdf",null)))
        val row=ShelfDocument("id",b,emptyList())
        assertFalse(row.visibleAliases(setOf("B"),false).matches("hidden"))
        assertFalse(row.visibleAliases(emptySet(),true).matches("hidden"))
        assertTrue(row.visibleAliases(emptySet(),false).matches("hidden"))
    }

    @Test fun appearanceAndSortingSurviveLibraryDecorations() {
        val key=stringPreferencesKey("librarySkin")
        val sort=stringPreferencesKey("shelfSort")
        for (theme in ReadTheme.entries) for (warm in listOf(false,true)) {
            val old=preferencesOf(themeKey to theme.name,warmKey to warm,sort to "MODIFIED")
            assertNull(old.libraryStyle().skin)
            val changed=old.toMutablePreferences().apply { this[key]="CITY" }
            val migrated=migrateAppearance(migrateAppearance(changed,!warm),!warm)
            assertEquals(Skin.CITY,migrated.libraryStyle().skin)
            assertEquals(ReadAppearance(theme,warm),migrated.readAppearance())
            assertEquals("MODIFIED",migrated[sort])
        }
        assertEquals(Skin.PINE,preferencesOf(key to "invalid").libraryStyle().skin)
    }
}

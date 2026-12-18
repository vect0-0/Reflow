package cn.yuegou.app

import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import cn.yuegou.storage.Book
import cn.yuegou.storage.BookSource
import cn.yuegou.storage.PersonalNote
import org.junit.Assert.*
import org.junit.Test

class LibraryV2Test {
    @Test fun lookupAfterIndexRepairOnlyUsesCurrentMappedNote() {
        val book = Book("source", "long.txt", 1, 2443, revision = 1)
        val old = PersonalNote(book.id, 2442, 0)
        val mapped = old.copy(page = 2443, revision = 1)
        assertEquals(mapped, book.lookupNote(old.id, listOf(old, mapped)))
        assertNull(book.lookupNote(old.id, listOf(old, mapped.copy(page = null))))
        assertNull(book.lookupNote(old.id, listOf(mapped.copy(bookId = "other"))))
        assertNull(book.lookupNote(old.id, listOf(mapped.copy(id = "other"))))
    }

    @Test fun sharedTextKeepsValidUrlsAndRejectsCredentialsAndNonWebSchemes() {
        assertEquals(listOf("https://example.org/a?x=1&y=2","http://example.net/b"),
            sharedLinks("链接 https://example.org/a?x=1&y=2。还有 http://example.net/b"))
        assertTrue(sharedLinks("file:///tmp/test https://user@example.com/ https:///a").isEmpty())
    }

    @Test fun sharedLinksTrimSentencePunctuationButKeepBalancedBrackets() {
        assertEquals(listOf("https://example.org/a"), sharedLinks("见 (https://example.org/a)。"))
        assertEquals(listOf("https://en.wikipedia.org/wiki/Foo_(bar)"),
            sharedLinks("详见 https://en.wikipedia.org/wiki/Foo_(bar)。"))
        assertEquals(listOf("https://example.org/b"), sharedLinks("[说明](https://example.org/b)"))
        assertEquals("https://example.org/a", trimSharedUrl("https://example.org/a)"))
        assertEquals("https://example.org/a?x=1&y=2", trimSharedUrl("https://example.org/a?x=1&y=2."))
    }

    @Test fun appearanceAndSortingSurviveLibraryDecorations() {
        val key=stringPreferencesKey("librarySkin")
        val sort=stringPreferencesKey("shelfSort")
        for (theme in ReadTheme.entries) for (warm in listOf(false,true)) {
            val old=preferencesOf(themeKey to theme.name,warmKey to warm,sort to "MODIFIED")
            assertEquals(Skin.PINE,old.libraryStyle().skin)
            val changed=old.toMutablePreferences().apply { this[key]="CITY" }
            val migrated=migrateAppearance(migrateAppearance(changed,!warm),!warm)
            assertEquals(Skin.CITY,migrated.libraryStyle().skin)
            assertEquals(ReadAppearance(theme,warm),migrated.readAppearance())
            assertEquals("MODIFIED",migrated[sort])
        }
        assertEquals(Skin.PINE,preferencesOf(key to "invalid").libraryStyle().skin)
    }
}

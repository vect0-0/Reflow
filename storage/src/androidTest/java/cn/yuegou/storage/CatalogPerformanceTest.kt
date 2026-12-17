package cn.yuegou.storage

import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test

class CatalogPerformanceTest {
    @Test fun indexedLookupAndNoOpWritesAtScale() {
        SQLiteDatabase.create(null).use { db ->
            LibraryCatalog.get(InstrumentationRegistry.getInstrumentation().targetContext).onCreate(db)
            db.transaction {
                db.execSQL("""WITH RECURSIVE n(i) AS (VALUES(1) UNION ALL SELECT i+1 FROM n WHERE i<10000)
                    INSERT INTO books(id,name,pages,opened) SELECT 'b'||i,'sample',5,0 FROM n""")
                db.execSQL("INSERT INTO items(item_id,book_id,title,added) SELECT 'i'||id,id,name,0 FROM books")
                db.execSQL("INSERT INTO items(item_id,url,title,added) VALUES('link','https://example.invalid','link',0)")
                db.execSQL("""INSERT INTO personal_notes(id,book_id,revision,page,quote,body,highlight,version,updated)
                    SELECT id||n,id,0,n,'','',0,1,0 FROM books CROSS JOIN
                    (SELECT 1 n UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5)""")
            }
            fun scalar(sql: String) = db.compileStatement(sql).use { it.simpleQueryForLong() }
            assertEquals(50000L, scalar("SELECT count(*) FROM personal_notes"))
            assertEquals(5, db.notesFor("b9999").size)
            val query = "SELECT i.item_id FROM items i WHERE $ITEM_BY_ID"
            fun item(id: String) = db.rawQuery(query, arrayOf(id)).use { if (it.moveToFirst()) it.getString(0) else null }
            assertEquals("ib9999", item("b9999"))
            assertEquals("link", item("link"))
            assertNull(item("ib9999"))
            db.rawQuery("EXPLAIN QUERY PLAN $query", arrayOf("b9999")).use { plan ->
                val steps = buildList { while (plan.moveToNext()) add(plan.getString(3)) }
                assertTrue(steps.toString(), steps.count { "SEARCH" in it && "INDEX" in it } >= 2)
                assertFalse(steps.toString(), steps.any { "SCAN" in it })
            }
            val book = Book("b9999", "sample", 1, 5)
            val pos = PdfPosition(2, 2f, .5f, .5f, 0f, 0f, 1f, 1f, "free")
            db.savePosition(book, pos)
            val before = scalar("SELECT total_changes()")
            db.savePosition(book, pos)
            db.advance(book, 2, 0)
            assertEquals(before, scalar("SELECT total_changes()"))
            assertThrows(IllegalStateException::class.java) { db.advance(book.copy(revision = 1), 2, 0) }
            db.savePosition(book, pos.copy(x = .7f))
            assertEquals(pos.copy(x = .7f), db.positionFor(book))
        }
    }
}

package cn.yuegou.storage

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

internal class LibraryCatalog private constructor(context: Context) :
    SQLiteOpenHelper(context, NAME, null, 12, {
        // Android 默认处理会删除损坏数据库。书架包含唯一的用户记录，必须保留以便恢复。
        throw IllegalStateException("书架数据库损坏，已保留原数据，请先备份并检查")
    }) {
    override fun onConfigure(db: SQLiteDatabase) = db.setForeignKeyConstraintsEnabled(true)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE books (id TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL, pages INTEGER NOT NULL, opened INTEGER NOT NULL, encrypted INTEGER NOT NULL DEFAULT 0)")
        addReadingMarks(db)
        addHighlights(db)
        addLinkedReading(db)
        addAnnotationColor(db)
        addWorkingState(db)
        addNativeMetadata(db)
        addCleanup(db)
        addItems(db)
        addVersions(db)
        addSnapshotHistory(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion in 10..11 && newVersion == 12) { UNSUPPORTED }
        if (oldVersion == 10) addVersions(db)
        addSnapshotHistory(db)
    }

    private fun addSnapshotHistory(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE unmapped_bookmarks(
            book_id TEXT NOT NULL REFERENCES books(id) ON DELETE CASCADE,
            revision INTEGER NOT NULL,page INTEGER NOT NULL,PRIMARY KEY(book_id,revision,page))""")
        db.execSQL("""CREATE TABLE retired_snapshots(
            book_id TEXT NOT NULL REFERENCES books(id) ON DELETE CASCADE,
            folder TEXT NOT NULL,PRIMARY KEY(book_id,folder))""")
    }

    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        error(UNSUPPORTED)
    }

    private fun addVersions(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE books ADD COLUMN digest TEXT")
        db.execSQL("ALTER TABLE books ADD COLUMN local_length INTEGER")
        db.execSQL("ALTER TABLE books ADD COLUMN local_modified INTEGER")
        db.execSQL("ALTER TABLE personal_notes ADD COLUMN end_page INTEGER")
        db.execSQL("""CREATE TABLE pdf_positions(
            book_id TEXT PRIMARY KEY NOT NULL REFERENCES books(id) ON DELETE CASCADE,
            revision INTEGER NOT NULL, page INTEGER NOT NULL, zoom REAL NOT NULL,
            x REAL NOT NULL,y REAL NOT NULL,l REAL NOT NULL,t REAL NOT NULL,r REAL NOT NULL,b REAL NOT NULL,
            mode TEXT NOT NULL,gap REAL NOT NULL)""")
        db.execSQL("""CREATE TABLE snapshots(
            book_id TEXT PRIMARY KEY NOT NULL REFERENCES books(id) ON DELETE CASCADE,
            folder TEXT NOT NULL, missing TEXT NOT NULL)""")
    }

    private fun addCleanup(db: SQLiteDatabase) =
        db.execSQL("CREATE TABLE pending_cleanup(book_id TEXT NOT NULL PRIMARY KEY)")

    private fun addItems(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE books ADD COLUMN format TEXT NOT NULL DEFAULT 'PDF'")
        db.execSQL("ALTER TABLE books ADD COLUMN encoding TEXT NOT NULL DEFAULT 'UTF-8'")
        db.execSQL("ALTER TABLE books ADD COLUMN text_offset INTEGER NOT NULL DEFAULT 0")
        // Existing book_sources already describes content provenance. Do not rekey it or
        // rewrite any PDF to introduce independently addressable link-only items.
        db.execSQL("""CREATE TABLE items(item_id TEXT NOT NULL PRIMARY KEY,
            book_id TEXT UNIQUE REFERENCES books(id) ON DELETE CASCADE,
            title TEXT NOT NULL, url TEXT UNIQUE, added INTEGER NOT NULL,
            CHECK (book_id IS NOT NULL OR url IS NOT NULL))""")
        db.execSQL("""INSERT INTO items(item_id,book_id,title,added)
            SELECT id,id,name,COALESCE(opened_at,0) FROM books""")
        db.execSQL("CREATE TABLE topics(id TEXT NOT NULL PRIMARY KEY,name TEXT NOT NULL UNIQUE COLLATE NOCASE)")
        db.execSQL("""CREATE TABLE item_topics(item_id TEXT NOT NULL REFERENCES items(item_id) ON DELETE CASCADE,
            topic_id TEXT NOT NULL REFERENCES topics(id) ON DELETE CASCADE,PRIMARY KEY(item_id,topic_id))""")
        db.execSQL("CREATE INDEX topic_items ON item_topics(topic_id,item_id)")
        db.execSQL("""CREATE TABLE personal_notes(id TEXT NOT NULL PRIMARY KEY,
            book_id TEXT NOT NULL REFERENCES books(id) ON DELETE CASCADE, revision INTEGER NOT NULL,
            page INTEGER,start INTEGER,end INTEGER,quote TEXT NOT NULL,body TEXT NOT NULL,
            highlight INTEGER NOT NULL,version INTEGER NOT NULL,updated INTEGER NOT NULL)""")
        db.execSQL("CREATE INDEX personal_anchors ON personal_notes(book_id,revision,page)")
        check(db.compileStatement("SELECT (SELECT COUNT(*) FROM books)=(SELECT COUNT(*) FROM items)").use {
            it.simpleQueryForLong() == 1L
        }) { "书架迁移数量不匹配" }
        check(db.rawQuery("PRAGMA foreign_key_check", null).use { !it.moveToFirst() }) { "书架迁移关联异常" }
    }

    private fun addNativeMetadata(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE annotations ADD COLUMN kind TEXT NOT NULL DEFAULT 'highlight'")
        db.execSQL("ALTER TABLE annotations ADD COLUMN author TEXT")
        db.execSQL("ALTER TABLE annotations ADD COLUMN parent_id TEXT")
    }

    private fun addWorkingState(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE books ADD COLUMN revision INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE books ADD COLUMN working_asset TEXT")
        db.execSQL("ALTER TABLE books ADD COLUMN position INTEGER NOT NULL DEFAULT 1")
    }

    private fun addAnnotationColor(db: SQLiteDatabase) = db.execSQL("ALTER TABLE annotations ADD COLUMN color INTEGER")

    private fun addLinkedReading(db: SQLiteDatabase) {
        db.execSQL("ALTER TABLE books ADD COLUMN opened_at INTEGER")
        db.execSQL("CREATE TABLE book_sources (id TEXT PRIMARY KEY NOT NULL, book_id TEXT NOT NULL REFERENCES books(id) ON DELETE CASCADE, name TEXT NOT NULL, modified INTEGER, size INTEGER)")
        db.execSQL("CREATE INDEX sources_book ON book_sources(book_id)")
        db.execSQL("""CREATE TABLE annotations (book_id TEXT NOT NULL REFERENCES books(id) ON DELETE CASCADE,
            id TEXT NOT NULL, page INTEGER NOT NULL, start INTEGER NOT NULL, end INTEGER NOT NULL, quote TEXT NOT NULL,
            boxes BLOB NOT NULL, body TEXT, created INTEGER NOT NULL, updated INTEGER NOT NULL, PRIMARY KEY(book_id,id))""")
        db.execSQL("CREATE INDEX annotations_page ON annotations(book_id,page)")
    }

    private fun addHighlights(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE highlights (book_id TEXT NOT NULL REFERENCES books(id) ON DELETE CASCADE,
            page INTEGER NOT NULL, mark TEXT NOT NULL, seq INTEGER NOT NULL,
            l REAL NOT NULL,t REAL NOT NULL,r REAL NOT NULL,b REAL NOT NULL,PRIMARY KEY(book_id,mark,seq))""")
        db.execSQL("CREATE INDEX highlights_page ON highlights(book_id,page)")
    }

    private fun addReadingMarks(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE item_flags (id TEXT PRIMARY KEY NOT NULL, hidden INTEGER NOT NULL, favorite INTEGER NOT NULL)")
        db.execSQL("""CREATE TABLE bookmarks (
            book_id TEXT NOT NULL REFERENCES books(id) ON DELETE CASCADE, page INTEGER NOT NULL,
            PRIMARY KEY(book_id, page))""")
        db.execSQL("""CREATE TABLE page_notes (
            book_id TEXT NOT NULL REFERENCES books(id) ON DELETE CASCADE, page INTEGER NOT NULL,
            body TEXT NOT NULL, PRIMARY KEY(book_id, page))""")
    }

    companion object {
        private const val UNSUPPORTED = "不支持此书架版本，已保留原数据，请使用原版本打开"
        private const val NAME = "library.db"
        val lock = Any()
        private val instances = mutableMapOf<String, LibraryCatalog>()

        fun get(context: Context): LibraryCatalog = synchronized(lock) {
            val app = context.applicationContext
            instances.getOrPut(app.getDatabasePath(NAME).path) { LibraryCatalog(app) }
        }
    }
}

internal inline fun <T> SQLiteDatabase.transaction(block: () -> T): T {
    beginTransaction()
    try {
        val result = block()
        setTransactionSuccessful()
        return result
    } finally {
        endTransaction()
    }
}

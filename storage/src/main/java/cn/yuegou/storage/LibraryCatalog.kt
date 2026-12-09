package cn.yuegou.storage

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

internal class LibraryCatalog private constructor(context: Context) : SQLiteOpenHelper(context, NAME, null, 6) {
    override fun onConfigure(db: SQLiteDatabase) = db.setForeignKeyConstraintsEnabled(true)

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE books (id TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL, pages INTEGER NOT NULL, opened INTEGER NOT NULL, encrypted INTEGER NOT NULL DEFAULT 0)")
        addDiscoveryAndMarks(db)
        addHighlights(db)
        addLinkedReading(db)
        addAnnotationColor(db)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        check(oldVersion in 1 until newVersion && newVersion in 5..6) { "不支持的书架版本" }
        if (oldVersion == 1) addDiscoveryAndMarks(db)
        if (oldVersion < 3) addHighlights(db)
        if (oldVersion < 4) db.execSQL("ALTER TABLE books ADD COLUMN encrypted INTEGER NOT NULL DEFAULT 0")
        if (oldVersion < 5) addLinkedReading(db)
        if (newVersion >= 6) addAnnotationColor(db)
    }

    private fun addAnnotationColor(db: SQLiteDatabase) = db.execSQL("ALTER TABLE annotations ADD COLUMN color INTEGER")

    private fun addLinkedReading(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE folders(root TEXT NOT NULL REFERENCES roots(uri) ON DELETE CASCADE, path TEXT NOT NULL, PRIMARY KEY(root,path))")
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

    private fun addDiscoveryAndMarks(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE roots (uri TEXT PRIMARY KEY NOT NULL, name TEXT NOT NULL)")
        db.execSQL("""CREATE TABLE indexed_pdfs (
            root TEXT NOT NULL REFERENCES roots(uri) ON DELETE CASCADE,
            id TEXT NOT NULL, uri TEXT NOT NULL, name TEXT NOT NULL, folder TEXT NOT NULL,
            size INTEGER, modified INTEGER, PRIMARY KEY(root, id))""")
        // Hidden/favorite state belongs to the document identity, not the current scan snapshot.
        db.execSQL("CREATE TABLE item_flags (id TEXT PRIMARY KEY NOT NULL, hidden INTEGER NOT NULL, favorite INTEGER NOT NULL)")
        db.execSQL("""CREATE TABLE bookmarks (
            book_id TEXT NOT NULL REFERENCES books(id) ON DELETE CASCADE, page INTEGER NOT NULL,
            PRIMARY KEY(book_id, page))""")
        db.execSQL("""CREATE TABLE page_notes (
            book_id TEXT NOT NULL REFERENCES books(id) ON DELETE CASCADE, page INTEGER NOT NULL,
            body TEXT NOT NULL, PRIMARY KEY(book_id, page))""")
    }

    companion object {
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

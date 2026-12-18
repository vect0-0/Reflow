package cn.yuegou.app

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.file.Files

/** One private fixture tree per invocation. LibraryCatalog keys its instances by database path. */
internal class HandsetDeliveryContext(base: Context) : ContextWrapper(base) {
    private val root = Files.createTempDirectory(base.cacheDir.canonicalFile.toPath(), "perf-delivery-").toFile()
    private val files = File(root,"files").also { check(it.mkdir()) }
    private val database = File(root,"library.db")

    override fun getApplicationContext(): Context = this
    override fun getFilesDir() = files
    override fun getCacheDir() = root
    override fun getDataDir() = root
    override fun getSharedPreferences(name: String, mode: Int) =
        super.getSharedPreferences("${root.name}-$name", mode)
    override fun getDatabasePath(name: String): File {
        check(name == "library.db" && database.canonicalFile == database)
        return database
    }
    override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?) =
        SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name),factory)
    override fun openOrCreateDatabase(name: String, mode: Int, factory: SQLiteDatabase.CursorFactory?,
                                     handler: DatabaseErrorHandler?) =
        SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name).path,factory,handler)
    override fun deleteDatabase(name: String): Boolean = error("No database deletion in handset checks")
}

internal class HandsetDeliveryCheck {
    fun run() {
        val inst = InstrumentationRegistry.getInstrumentation()
        fun log(message: String) = inst.sendStatus(1,Bundle().apply { putString("a00",message) })
        val sandbox = HandsetDeliveryContext(inst.targetContext)
        val root = sandbox.cacheDir
        val db = sandbox.getDatabasePath("library.db")
        check(root.parentFile == inst.targetContext.cacheDir.canonicalFile && root.canonicalFile == root)
        check(sandbox.applicationContext === sandbox && sandbox.filesDir.parentFile == root)
        check(db.parentFile == root && !db.exists())
        val delivery = DeliveryDeviceTest().apply { context = sandbox }
        delivery.onlyExplicitDownloadsMayRequestAndFailureKeepsLocalSnapshot()
        check(db.isFile)
        log("fixture=A06 loopback_only=true link_requests=0 rejected_refresh_preserved=true")
        delivery.textAndMarkdownToDeliveryFormats()
        delivery.pdfTextLayerAndEmptyPageRange()
        delivery.longLineConversionPreservesTextAndRedactsAcrossFragments()
        delivery.conversionTraversesOnceAndOnlyExtractsSelectedPages()
        delivery.batchOutputChecksLastPageAndDiscardsCancelledWork()
        OutputConversionDeviceTest().apply {
            ctx = sandbox
            sparseRasterKeepsPageNumbersAndHonorsNativeAppearanceToggle()
            exifPreviewAndRotatedPngAgreeWithReorderedPdfPages()
        }
        val outputs = File(root,"v21-output")
        val expected = setOf("PDF.png","PDF.txt","PDF.md","TXT.pdf","TXT.md","MARKDOWN.pdf",
            "MARKDOWN.html","MARKDOWN.txt","WEB.pdf","WEB.md","WEB.txt","IMAGE.pdf")
        check(outputs.list()?.toSet() == expected)
        check(expected.all { File(outputs,it).let { file ->
            file.canonicalFile == file && file.isFile && file.length() > 0
        } })
        log("fixture=A08 synthetic_outputs=12 delivery_directory=cache/${root.name}/v21-output")
    }
}

package cn.yuegou.app

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import cn.yuegou.engine.PdfAnnotations
import cn.yuegou.engine.PdfContentSession
import cn.yuegou.storage.Library
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** 从外部导出件重新入库，不依赖源资料的 SQLite 索引或内存状态。 */
class StageReimportUi {
    @Test fun verifyIndependentCopy() {
        val name = InstrumentationRegistry.getArguments().getString("stageReimport")
        assumeTrue("Requires exported stage PDF", name?.matches(Regex("stage-[a-zA-Z0-9_-]+[.]pdf")) == true)
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val source = File(ctx.cacheDir, "finished-outputs/$name")
        val library = Library(ctx)
        val book = runBlocking { library.importPdf(Uri.fromFile(source)) }
        assertEquals(2, book.pages)
        assertTrue(library.notes(book.id).isEmpty())
        val local = library.file(book)
        val marks = PdfAnnotations.read(ctx, local)
        for (body in listOf("建议改为 15 天", "请核对这一项", "导入样本便签", "导入样本高亮")) {
            assertEquals(2, marks.single { it.body == body }.page)
        }
        assertTrue(marks.none { it.body == "PRIVATE-V21-NOTE" })
        PdfContentSession(ctx, local).use { session ->
            runBlocking {
                val page = session.page(2)
                assertEquals(1, page.search("付款期限 30 天").size)
                assertEquals(2, page.search("275 元").size)
                assertTrue(page.search("PRIVATE-V21-NOTE").isEmpty())
            }
        }
    }
}

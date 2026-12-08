package cn.yuegou.engine

import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.common.*
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.*
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.destination.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream

class ContentNavigationParseTest {
    @Test fun parsesSavedPdfWithNestedOutlineAndCustomPageLabel() {
        val bytes=ByteArrayOutputStream()
        PDDocument().use { doc ->
            val p=PDPage();doc.addPage(PDPage());doc.addPage(p)
            val root=PDDocumentOutline();doc.documentCatalog.documentOutline=root
            val section=PDOutlineItem().apply { title="第一章" };root.addLast(section)
            section.addLast(PDOutlineItem().apply { title="正文"; destination=PDPageFitDestination().apply { page=p } })
            doc.documentCatalog.pageLabels=PDPageLabels(doc).apply { setLabelItem(1,PDPageLabelRange().apply { prefix="正文" }) }
            doc.save(bytes)
        }
        PdfBoxContent(PDDocument.load(bytes.toByteArray())).use { pdf ->
            assertEquals(listOf("1","正文"),pdf.labels());assertEquals(listOf(ContentOutline("第一章",0,null),ContentOutline("正文",1,ContentTarget.Page(2))),pdf.outline())
        }
    }
}

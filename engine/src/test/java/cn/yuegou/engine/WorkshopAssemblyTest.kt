package cn.yuegou.engine

import com.tom_roush.pdfbox.cos.*
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget
import com.tom_roush.pdfbox.pdmodel.interactive.form.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Exercise actual PDF serialization/reparse on the host. No Android graphics calls involved. */
class WorkshopAssemblyTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun source(name: String): File = tmp.newFile("$name.pdf").also { file ->
        PDDocument().use { doc ->
            val form = PDAcroForm(doc)
            doc.documentCatalog.acroForm = form
            val resources = COSDictionary().apply { setItem(COSName.FONT, COSDictionary().apply {
                setItem("Helv", COSDictionary().apply {
                    setItem(COSName.TYPE, COSName.FONT); setItem(COSName.SUBTYPE, COSName.TYPE1); setName(COSName.BASE_FONT, "Helvetica")
                })
            }) }
            form.defaultResources = PDResources(resources)
            form.defaultAppearance = "/Helv 0 Tf 0 g"
            val field = PDTextField(form).apply { partialName = "shared"; cosObject.setString(COSName.V, name) }
            field.widgets = (1..2).map { number ->
                val page = PDPage(PDRectangle(100f, 200f))
                doc.addPage(page)
                page.cosObject.setString("SourceID", "$name-$number")
                PDAnnotationWidget().apply {
                    rectangle = PDRectangle(10f, 10f, 50f, 12f); this.page = page; page.annotations.add(this)
                    val appearance = doc.document.createCOSStream()
                    appearance.setItem(COSName.TYPE, COSName.XOBJECT); appearance.setItem(COSName.SUBTYPE, COSName.FORM)
                    appearance.setItem(COSName.BBOX, PDRectangle(50f, 12f)); appearance.setItem(COSName.RESOURCES, resources)
                    appearance.createOutputStream().use { it.write("BT /Helv 8 Tf 1 2 Td ($name) Tj ET".toByteArray()) }
                    cosObject.setItem(COSName.AP, COSDictionary().apply { setItem(COSName.N, appearance) })
                }
            }
            form.fields = listOf(field)
            doc.save(file)
        }
    }

    @Test fun extractSharedFieldAndMergeIdenticallyNamedFields() {
        val a = source("A"); val b = source("B"); val out = tmp.newFile()
        assembleWorkshop(tmp.root, listOf(Sheet(a, 2, 90), Sheet(b, 1, -90), Sheet(a, 1, 180)), out)
        PDDocument.load(out).use { doc ->
            assertEquals(listOf("A-2", "B-1", "A-1"), doc.pages.map { it.cosObject.getString("SourceID") })
            assertEquals(listOf(90, 270, 180), doc.pages.map { it.rotation })
            val fields = doc.documentCatalog.getAcroForm(null).fieldTree.filterIsInstance<PDTextField>().associateBy { it.value }
            assertEquals(setOf("A", "B"), fields.keys)
            assertNotEquals(fields.getValue("A").fullyQualifiedName, fields.getValue("B").fullyQualifiedName)
            val aWidgets = fields.getValue("A").widgets
            assertEquals(setOf(doc.getPage(0), doc.getPage(2)), aWidgets.map { it.page }.toSet())
            val widget = fields.getValue("B").widgets.single()
            assertSame(doc.getPage(1).annotations.single().cosObject, widget.cosObject)
            assertTrue(widget.isPrinted)
            assertTrue(fields.getValue("B").defaultAppearance.contains("W2_1_Helv"))
        }
    }

    @Test fun reorderAllPagesRetainsNativeFieldAndPageReferences() {
        val a = source("A"); val out = tmp.newFile()
        assembleWorkshop(tmp.root, listOf(Sheet(a, 2), Sheet(a, 1)), out)
        PDDocument.load(out).use { doc ->
            val widgets = doc.documentCatalog.getAcroForm(null).getField("shared").widgets
            assertSame(doc.getPage(1).cosObject, widgets[0].page.cosObject)
            assertSame(doc.getPage(0).cosObject, widgets[1].page.cosObject)
        }
    }
}

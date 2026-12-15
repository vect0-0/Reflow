package cn.yuegou.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.media.ExifInterface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.*
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationWidget
import com.tom_roush.pdfbox.pdmodel.interactive.form.*
import com.tom_roush.pdfbox.rendering.PDFRenderer
import com.tom_roush.pdfbox.text.PDFTextStripper
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files

@RunWith(AndroidJUnit4::class)
class PdfWorkshopTest {
    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var dir: File
    private fun file(name: String) = File(dir, name)

    @Before fun setup() {
        PDFBoxResourceLoader.init(ctx.applicationContext)
        dir = Files.createTempDirectory(ctx.cacheDir.toPath(), "workshop-test-").toFile()
    }
    @After fun cleanup() { dir.deleteRecursively() }

    /** Include both a merged field/widget and a field with two separate widgets. */
    private fun formFile(id: String, mono: Boolean = false): File = file("$id.pdf").also { file ->
        PDDocument().use { doc ->
            val pages = List(2) { i ->
                PDPage(PDRectangle(240f, 180f)).also { p ->
                    doc.addPage(p)
                    PDPageContentStream(doc, p).use { out ->
                        out.beginText(); out.setFont(PDType1Font.HELVETICA, 12f); out.newLineAtOffset(10f, 160f)
                        out.showText("$id-page-${i + 1}"); out.endText()
                    }
                }
            }
            val form = PDAcroForm(doc).apply {
                defaultResources = PDResources().apply { put(COSName.getPDFName("Body"), if (mono) PDType1Font.COURIER else PDType1Font.HELVETICA) }
                defaultAppearance = "/Body 0 Tf 0 g"
            }
            doc.documentCatalog.acroForm = form
            val text = PDTextField(form).apply { partialName = "person"; alternateFieldName = "姓名" }
            text.widgets = pages.map { page -> PDAnnotationWidget().apply {
                rectangle = PDRectangle(15f, 90f, 110f, 26f); this.page = page; page.annotations.add(this)
            } }
            val check = PDCheckBox(form).apply { partialName = "consent" }
            check.widgets.single().apply { rectangle = PDRectangle(140f, 90f, 24f, 24f); page = pages[0]; pages[0].annotations.add(this) }
            val choice = PDComboBox(form).apply { partialName = "county"; setOptions(listOf("a", "b"), listOf("东区", "西区")) }
            choice.widgets.single().apply { rectangle = PDRectangle(15f, 48f, 60f, 22f); page = pages[1]; pages[1].annotations.add(this) }
            form.fields = listOf(text, check, choice)
            doc.save(file)
        }
    }

    @Test fun interleavedMergeAndSplitKeepNativeControlsAndOriginalBytes() {
        val a = formFile("A"); val b = formFile("B", mono = true)
        val original = a.readBytes(); val originalB = b.readBytes()
        val merged = file("merged.pdf")
        PdfWorkshop.assemble(ctx, listOf(Sheet(b, 2, 90), Sheet(a, 2), Sheet(b, 1, -90)), merged)
        PDDocument.load(merged).use { doc ->
            assertEquals(listOf(90, 0, 270), doc.pages.map { it.rotation })
            // PDFBox treats rotated glyph advances as line breaks. Rotation was asserted above;
            // read each page in its original direction and never write this in-memory change back.
            val labels = doc.pages.mapIndexed { index, page ->
                page.rotation = 0
                PDFTextStripper().apply { startPage = index + 1; endPage = index + 1 }.getText(doc).trim()
            }
            assertEquals(listOf("B-page-2", "A-page-2", "B-page-1"), labels)
            val names = doc.documentCatalog.getAcroForm(null).fieldTree.filterIsInstance<PDTextField>().toList()
            assertEquals(2, names.size)
            assertNotEquals(names[0].fullyQualifiedName, names[1].fullyQualifiedName)
            assertEquals(listOf(1, 2), names.map { it.widgets.size }.sorted())
        }
        val split = file("split.pdf")
        PdfWorkshop.assemble(ctx, listOf(Sheet(merged, 3)), split)
        PDDocument.load(split).use { doc ->
            assertEquals(1, doc.numberOfPages)
            val text = doc.documentCatalog.getAcroForm(null).fieldTree.filterIsInstance<PDTextField>().single()
            assertEquals(doc.getPage(0), text.widgets.single().page)
        }
        assertArrayEquals(original, a.readBytes())
        assertArrayEquals(originalB, b.readBytes())
    }

    @Test fun wholeDocumentReorderKeepsCatalogAndNativePages() {
        val a = formFile("sheets"); val out = file("reordered.pdf")
        PdfWorkshop.assemble(ctx, listOf(Sheet(a, 2, 180), Sheet(a, 1)), out)
        PDDocument.load(out).use { doc ->
            assertEquals(listOf(180, 0), doc.pages.map { it.rotation })
            val text = doc.documentCatalog.getAcroForm(null).getField("person") as PDTextField
            assertEquals(doc.getPage(0), text.widgets.last().page)
            assertEquals(doc.getPage(1), text.widgets.first().page)
        }
    }

    @Test fun displayedCropAndExifOrientationAreCorrectAtEveryPageQuarterTurn() {
        val photo = file("camera.jpg")
        val stripes = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888)
        for (y in 0 until 40) for (x in 0 until 80) stripes.setPixel(x, y, if (x < 40) Color.RED else Color.BLUE)
        photo.outputStream().use { assertTrue(stripes.compress(Bitmap.CompressFormat.JPEG, 100, it)) }; stripes.recycle()
        // The API 26 platform EXIF writer cannot reliably tag newly encoded JPEGs.
            // Use a fixed APP1 segment, identical to the orientation tag emitted by a camera.
            val pixels = photo.readBytes()
            assertEquals(0xff, pixels[0].toInt() and 255)
            assertEquals(0xd8, pixels[1].toInt() and 255)
            val orientation = byteArrayOf(-1, -31, 0, 34, 69, 120, 105, 102, 0, 0,
                77, 77, 0, 42, 0, 0, 0, 8, 0, 1, 1, 18, 0, 3, 0, 0, 0, 1, 0, 6, 0, 0, 0, 0, 0, 0)
            photo.writeBytes(pixels.copyOfRange(0, 2) + orientation + pixels.copyOfRange(2, pixels.size))
            assertEquals(6, cn.yuegou.engine.PhotoOrientation.read(photo))
        val input = file("cropped.pdf"); val out = file("stamps.pdf")
        PDDocument().use { doc ->
            for (r in listOf(0, 90, 180, 270)) doc.addPage(PDPage(PDRectangle(160f, 180f)).apply { cropBox = PDRectangle(17f, 29f, 100f, 120f); rotation = r })
            doc.save(input)
        }
        PdfWorkshop.assemble(ctx, (1..4).map { Sheet(input, it, 90) }, out)
        PDDocument.load(out).use { doc ->
            assertEquals(listOf(90, 180, 270, 0), doc.pages.map { it.rotation })
            for (page in doc.pages) {
                assertEquals(17f, page.cropBox.lowerLeftX, 0f)
                assertEquals(29f, page.cropBox.lowerLeftY, 0f)
                assertEquals(100f, page.cropBox.width, 0f)
                assertEquals(120f, page.cropBox.height, 0f)
            }
        }
    }

    @Test fun rejectedRewritesPreserveEveryByteOfSourceAndExistingDestination() {
        val a = formFile("source"); val encrypted = file("encrypted.pdf"); val dest = file("keep.pdf").apply { writeText("existing") }
        PDDocument.load(a).use { doc -> doc.protect(StandardProtectionPolicy("owner", "", AccessPermission())); doc.save(encrypted) }
        val oldInput = a.readBytes(); val oldEncrypted = encrypted.readBytes(); val oldOutput = dest.readBytes()
        fun reject(word: String, action: () -> Unit) {
            try { action(); fail("Expected refusal containing $word") } catch (e: IllegalArgumentException) { assertTrue(e.message.orEmpty(), word in e.message.orEmpty()) }
            assertArrayEquals(oldInput, a.readBytes()); assertArrayEquals(oldEncrypted, encrypted.readBytes()); assertArrayEquals(oldOutput, dest.readBytes())
        }
        reject("加密") { PdfWorkshop.validateSource(ctx, encrypted) }
        reject("加密") { PdfWorkshop.assemble(ctx, listOf(Sheet(encrypted, 1)), dest) }
        reject("原件") { PdfWorkshop.assemble(ctx, listOf(Sheet(a, 1)), a) }
        reject("越界") { PdfWorkshop.assemble(ctx, listOf(Sheet(a, 9)), dest) }
        reject("旋转") { PdfWorkshop.assemble(ctx, listOf(Sheet(a, 1, 45)), dest) }
        reject("重复") { PdfWorkshop.assemble(ctx, listOf(Sheet(a, 1), Sheet(a, 1)), dest) }
        assertFalse(dir.listFiles().orEmpty().any { it.name.startsWith(".pdf-workshop-") })
    }
}

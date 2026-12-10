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

    @Test fun fillChineseTextChoiceAndCheckboxCreatesPrintableNativeWidgets() {
        val input = formFile("first")
        val original = input.readBytes()
        val output = file("filled.pdf")
        val fields = PdfWorkshop.fields(ctx, input).associateBy { it.name }
        assertEquals("姓名", fields.getValue("person").label)
        assertEquals(listOf("a", "b"), fields.getValue("county").options)
        val values = mapOf("person" to "顾文", "county" to "b", "consent" to "true")
        PdfWorkshop.decorate(ctx, input, output, values, emptyList())
        assertArrayEquals(original, input.readBytes())
        assertEquals(values, PdfWorkshop.fields(ctx, output).associate { it.name to it.value })
        PDDocument.load(output).use { doc ->
            val form = doc.documentCatalog.getAcroForm(null)
            assertFalse(form.needAppearances)
            for (field in form.fieldTree.filterIsInstance<PDTerminalField>()) for (widget in field.widgets) {
                assertTrue(widget.isPrinted); assertNotNull(widget.normalAppearanceStream)
                if (field is PDVariableText) {
                    val appearance = widget.normalAppearanceStream
                    assertFalse(appearance.resources.xObjectNames.any())
                    val font = appearance.resources.getFont(appearance.resources.fontNames.single())
                    assertTrue(font.isEmbedded)
                    assertNotNull(font.cosObject.getDictionaryObject(COSName.TO_UNICODE))
                    val expected = if (field is PDChoice) "西区" else "顾文"
                    val tokens = com.tom_roush.pdfbox.pdfparser.PDFStreamParser(appearance).apply { parse() }.tokens
                    val show = tokens.indexOfFirst { (it as? com.tom_roush.pdfbox.contentstream.operator.Operator)?.name == "Tj" }
                    assertTrue(show > 0)
                    val encoded = (tokens[show - 1] as com.tom_roush.pdfbox.cos.COSString).bytes.inputStream()
                    assertEquals(expected, buildString { while (encoded.available() > 0) append(font.toUnicode(font.readCode(encoded))) })
                }
            }
            val on = (form.getField("consent") as PDCheckBox).widgets.single()
            assertEquals("Yes", on.appearanceState.name)
            assertEquals(setOf("Off", "Yes"), on.appearance.normalAppearance.subDictionary.keys.map { it.name }.toSet())
            assertTrue(PDFTextStripper().getText(doc).contains("first-page-1"))
        }
    }

    @Test fun interleavedMergeSplitAndRefillKeepSharedWidgetIdentitiesAndFonts() {
        val a = formFile("one"); val b = formFile("two", true)
        val merged = file("merged.pdf")
        PdfWorkshop.assemble(ctx, listOf(Sheet(b, 2, 90), Sheet(a, 2), Sheet(b, 1, -90)), merged)
        val fields = PdfWorkshop.fields(ctx, merged)
        val names = fields.filter { it.label == "姓名" }.map { it.name }
        assertEquals(2, names.distinct().size)
        val filled = file("filled.pdf")
        PdfWorkshop.decorate(ctx, merged, filled, mapOf(names[0] to "张", names[1] to "吴"), emptyList())
        PDDocument.load(filled).use { doc ->
            val form = doc.documentCatalog.getAcroForm(null)
            val expected = listOf("two-page-2", "one-page-2", "two-page-1")
            assertEquals(listOf(90, 0, 270), doc.pages.map { it.rotation })
            for ((i, page) in doc.pages.withIndex()) {
                val native = PDFTextStripper().apply { startPage = i + 1; endPage = i + 1 }.getText(doc).filterNot(Char::isWhitespace)
                assertTrue(native, expected[i] in native)
                val field = form.getField(if (i == 1) names[1] else names[0]) as PDTextField
                assertTrue(field.widgets.any { w -> w.page == page && page.annotations.any { it.cosObject === w.cosObject } })
                val font = Regex("/([^ ]+)\\s+0\\s+Tf").find(field.defaultAppearance)!!.groupValues[1]
                assertEquals(if (i == 1) "Helvetica" else "Courier", form.defaultResources.getFont(COSName.getPDFName(font)).name)
            }
        }
        val split = file("split.pdf")
        PdfWorkshop.assemble(ctx, listOf(Sheet(filled, 3)), split)
        PDDocument.load(split).use { doc ->
            assertEquals(1, doc.numberOfPages)
            val form = doc.documentCatalog.getAcroForm(null)
            assertEquals(setOf(names[0], "consent"), form.fields.map { it.fullyQualifiedName }.toSet())
            val widget = form.getField(names[0]).widgets.single()
            assertTrue(widget.page == doc.getPage(0)); assertNotNull(widget.normalAppearanceStream)
        }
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
        val path = listOf(listOf(.1f to .15f, .8f to .85f))
        val additions = (1..4).flatMap { n -> listOf(
            PageAddition(n, "image", .1f, .1f, .25f, .40f, image = photo),
            PageAddition(n, "check", .6f, .1f, .25f, .22f),
            PageAddition(n, "signature", .5f, .45f, .3f, .15f, lines = path),
            PageAddition(n, "drawing", .1f, .7f, .32f, .2f, rotation = 90, lines = path),
            PageAddition(n, "text", .5f, .7f, .4f, .2f, text = "原位")
        ) }
        PdfWorkshop.decorate(ctx, input, out, emptyMap(), additions)
        PDDocument.load(out).use { doc ->
            val renderer = PDFRenderer(doc)
            for (i in 0 until 4) {
                val image = renderer.renderImage(i, 2f)
                try {
                    fun pixel(x: Float, y: Float) = image.getPixel((x * image.width).toInt(), (y * image.height).toInt())
                    val up = pixel(.225f, .23f); val down = pixel(.225f, .37f)
                    assertTrue("red top at ${90*i}", Color.red(up) > Color.blue(up) + 140)
                    assertTrue("blue bottom at ${90*i}", Color.blue(down) > Color.red(down) + 140)
                    fun hasInk(left: Float, top: Float, right: Float, bottom: Float) =
                        ((image.height * top).toInt() until (image.height * bottom).toInt()).any { y ->
                            ((image.width * left).toInt() until (image.width * right).toInt()).any { x -> Color.red(image.getPixel(x, y)) < 150 } }
                    assertTrue(hasInk(.6f,.1f,.86f,.33f)); assertTrue(hasInk(.5f,.45f,.8f,.6f))
                    assertTrue(hasInk(.1f,.7f,.42f,.9f)); assertTrue(hasInk(.5f,.7f,.9f,.9f))
                    assertEquals(Color.WHITE, pixel(.98f, .98f))
                } finally { image.recycle() }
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
        reject("加密") { PdfWorkshop.decorate(ctx, encrypted, dest, emptyMap(), emptyList()) }
        reject("加密") { PdfWorkshop.assemble(ctx, listOf(Sheet(encrypted, 1)), dest) }
        reject("原件") { PdfWorkshop.decorate(ctx, a, a, emptyMap(), emptyList()) }
        reject("越界") { PdfWorkshop.assemble(ctx, listOf(Sheet(a, 9)), dest) }
        reject("选项") { PdfWorkshop.decorate(ctx, a, dest, mapOf("county" to "invalid"), emptyList()) }
        reject("范围") { PdfWorkshop.decorate(ctx, a, dest, emptyMap(), listOf(PageAddition(1, "check", .9f, 0f, .3f, .1f))) }
        assertFalse(dir.listFiles().orEmpty().any { it.name.startsWith(".pdf-workshop-") })
    }
}

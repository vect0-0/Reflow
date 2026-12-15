package cn.yuegou.engine;

import com.tom_roush.pdfbox.cos.COSName;
import com.tom_roush.pdfbox.cos.COSStream;
import com.tom_roush.pdfbox.io.MemoryUsageSetting;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.pdmodel.PDPage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.security.MessageDigest;
import java.util.zip.DeflaterOutputStream;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import static org.junit.Assert.*;

public class PdfBoxSourceTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private byte[] digest(InputStream in) throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (InputStream source = in) {
            byte[] block = new byte[8192];
            for (int n; (n = source.read(block)) != -1;) hash.update(block, 0, n);
        }
        return hash.digest();
    }

    @Test public void compressedLengthAndMultipleFiltersReuseScratch() throws Exception {
        File file = temp.newFile();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        try (DeflaterOutputStream encoder = new DeflaterOutputStream(body)) {
            byte[] block = new byte[8192];
            java.util.Arrays.fill(block, (byte) '0');
            for (int i = 0; i < 256; i++) encoder.write(block);
            encoder.write('>');
        }
        // PDFBox's writer emits direct stream lengths. Build a PDF 1.5 fixture with /Length
        // stored in object stream 6 and addressed by a type-2 cross-reference entry.
        try (RandomAccessFile pdf = new RandomAccessFile(file, "rw")) {
            int[] offsets = new int[8];
            pdf.writeBytes("%PDF-1.5\n");
            pdf.seek(32L << 20);
            offsets[1] = (int) pdf.getFilePointer();
            pdf.writeBytes("1 0 obj << /Type /Catalog /Pages 2 0 R >> endobj\n");
            offsets[2] = (int) pdf.getFilePointer();
            pdf.writeBytes("2 0 obj << /Type /Pages /Kids [3 0 R] /Count 1 >> endobj\n");
            offsets[3] = (int) pdf.getFilePointer();
            pdf.writeBytes("3 0 obj << /Type /Page /Parent 2 0 R /MediaBox [0 0 72 72] /Contents 4 0 R >> endobj\n");
            offsets[4] = (int) pdf.getFilePointer();
            pdf.writeBytes("4 0 obj << /Length 5 0 R /Filter [/FlateDecode /ASCIIHexDecode] >>\nstream\n");
            pdf.write(body.toByteArray());
            pdf.writeBytes("\nendstream\nendobj\n");
            offsets[5] = 6;
            offsets[6] = (int) pdf.getFilePointer();
            String length = "5 0 " + body.size();
            pdf.writeBytes("6 0 obj << /Type /ObjStm /N 1 /First 4 /Length " + length.length() +
                    " >>\nstream\n" + length + "\nendstream\nendobj\n");
            offsets[7] = (int) pdf.getFilePointer();
            pdf.writeBytes("7 0 obj << /Type /XRef /Size 8 /W [1 4 2] /Root 1 0 R /Length 56 >>\nstream\n");
            for (int i = 0; i < offsets.length; i++) {
                pdf.writeByte(i == 0 ? 0 : i == 5 ? 2 : 1);
                pdf.writeInt(offsets[i]);
                pdf.writeShort(i == 0 ? 65535 : 0);
            }
            pdf.writeBytes("\nendstream\nendobj\nstartxref\n" + offsets[7] + "\n%%EOF\n");
        }
        byte[] zeros = MessageDigest.getInstance("SHA-256").digest(new byte[1 << 20]);
        try (PDDocument doc = PdfBoxSource.open(file, "")) {
            for (int i = 0; i < 18; i++) assertArrayEquals(zeros, digest(doc.getPage(0).getContents()));
        }
    }

    @Test public void bigStreamSurvivesRepeatedReadAndSavingACopy() throws Exception {
        File original = temp.newFile();
        File copy = temp.newFile();
        MessageDigest expected = MessageDigest.getInstance("SHA-256");
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            COSStream stream = doc.getDocument().createCOSStream();
            page.getCOSObject().setItem(COSName.CONTENTS, stream);
            try (OutputStream out = stream.createRawOutputStream()) {
                byte[] block = new byte[8192];
                java.util.Arrays.fill(block, (byte) ' ');
                for (int i = 0; i <= 4096; i++) {
                    block[i] = (byte) '\n';
                    out.write(block);
                    expected.update(block);
                }
            }
            doc.save(original);
        }
        byte[] originalHash = digest(new FileInputStream(original));
        byte[] bodyHash = expected.digest();
        assertThrows(IOException.class, () -> {
            try (PDDocument ignored = PDDocument.load(original, MemoryUsageSetting.setupMainMemoryOnly(32L << 20))) {
                fail("An eager copy should exceed the scratch budget");
            }
        });
        try (PDDocument doc = PdfBoxSource.open(original, "")) {
            assertEquals(1, doc.getNumberOfPages());
            assertArrayEquals(bodyHash, digest(doc.getPage(0).getContents()));
            assertArrayEquals(bodyHash, digest(doc.getPage(0).getContents()));
            doc.addPage(new PDPage());
            doc.save(copy);
        }
        try (PDDocument doc = PdfBoxSource.open(copy, "")) {
            assertEquals(2, doc.getNumberOfPages());
            assertArrayEquals(bodyHash, digest(doc.getPage(0).getContents()));
        }
        assertArrayEquals(originalHash, digest(new FileInputStream(original)));
    }
}

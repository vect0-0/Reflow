package cn.yuegou.engine;

import com.tom_roush.pdfbox.cos.COSBase;
import com.tom_roush.pdfbox.cos.COSDictionary;
import com.tom_roush.pdfbox.cos.COSInputStream;
import com.tom_roush.pdfbox.cos.COSName;
import com.tom_roush.pdfbox.cos.COSNumber;
import com.tom_roush.pdfbox.cos.COSObject;
import com.tom_roush.pdfbox.cos.COSStream;
import com.tom_roush.pdfbox.filter.DecodeOptions;
import com.tom_roush.pdfbox.io.MemoryUsageSetting;
import com.tom_roush.pdfbox.io.RandomAccess;
import com.tom_roush.pdfbox.io.RandomAccessBufferedFileInputStream;
import com.tom_roush.pdfbox.io.RandomAccessRead;
import com.tom_roush.pdfbox.io.ScratchFile;
import com.tom_roush.pdfbox.pdfparser.PDFParser;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Keep validated stream bodies in the immutable source rather than copying them into PDFBox scratch. */
final class PdfBoxSource extends PDFParser {
    private static final long BUDGET = 32L << 20;
    private final Buffers buffers;

    static PDDocument open(File file, String password) throws IOException {
        if (file.length() <= BUDGET || !password.isEmpty()) {
            return PDDocument.load(file, password, MemoryUsageSetting.setupMainMemoryOnly(BUDGET));
        }
        return open(new RandomAccessBufferedFileInputStream(file));
    }

    static PDDocument open(RandomAccessRead input) throws IOException {
        try {
            Buffers buffers = new Buffers();
            try {
                PdfBoxSource parser = new PdfBoxSource(input, buffers);
                parser.parse();
                return parser.getPDDocument();
            } catch (IOException | RuntimeException | Error e) {
                buffers.close();
                throw e;
            }
        } catch (IOException | RuntimeException | Error e) {
            input.close();
            throw e;
        }
    }

    private PdfBoxSource(RandomAccessRead input, Buffers buffers) throws IOException {
        super(input, buffers);
        this.buffers = buffers;
    }

    @Override protected COSStream parseCOSStream(COSDictionary dictionary) throws IOException {
        // Encrypted streams require PDFBox's normal decryption path. Never map decrypted data.
        if (securityHandler != null || COSName.XREF.equals(dictionary.getCOSName(COSName.TYPE))) {
            return super.parseCOSStream(dictionary);
        }
        long saved = source.getPosition();
        COSBase length = dictionary.getItem(COSName.LENGTH);
        if (length instanceof COSObject) {
            COSObject reference = (COSObject) length;
            if (reference.getObject() == null) {
                try {
                    parseObjectDynamically(reference, COSName.OBJ_STM.equals(dictionary.getCOSName(COSName.TYPE)));
                } finally {
                    source.seek(saved);
                }
            }
            length = reference.getObject();
        }
        if (length instanceof COSNumber && ((COSNumber) length).longValue() > 0) {
            long size = ((COSNumber) length).longValue();
            if (STREAM_STRING.equals(readString(7))) {
                skipWhiteSpaces();
                long start = source.getPosition();
                if (size <= source.length() - start) {
                    source.seek(start + size);
                    if (ENDSTREAM_STRING.equals(readString(10))) {
                        COSStream stream = new SourceStream(buffers);
                        stream.addAll(dictionary);
                        stream.setItem(COSName.LENGTH, length);
                        buffers.bind(stream, new Slice(source, start, size));
                        return stream;
                    }
                }
            }
            source.seek(saved);
        }
        // Preserve the existing bounded recovery for damaged or absent length metadata.
        return super.parseCOSStream(dictionary);
    }

    private static final class SourceStream extends COSStream {
        private final Buffers buffers;

        SourceStream(Buffers buffers) {
            super(buffers);
            this.buffers = buffers;
        }

        @Override public COSInputStream createInputStream(DecodeOptions options) throws IOException {
            // In PDFBox Android 2.0.27 only the last filter buffer is closed by COSInputStream.
            // Earlier stages of chains such as ASCII85 + Flate must be reclaimed per stream.
            List<RandomAccess> outer = buffers.decoding;
            List<RandomAccess> steps = new ArrayList<>();
            buffers.decoding = steps;
            try {
                COSInputStream result = super.createInputStream(options);
                if (!steps.isEmpty()) steps.remove(steps.size() - 1);
                return result;
            } finally {
                buffers.decoding = outer;
                for (RandomAccess step : steps) step.close();
            }
        }
    }

    private static final class Buffers extends ScratchFile {
        private Slice pending;
        private List<RandomAccess> decoding;

        Buffers() throws IOException {
            super(MemoryUsageSetting.setupMainMemoryOnly(BUDGET));
        }

        // PDFBox 2.x allocates the backing store on first open. Subsequent decoded streams
        // and edits must use the normal bounded scratch buffers, never the original bytes.
        void bind(COSStream stream, Slice slice) throws IOException {
            pending = slice;
            try {
                stream.createRawInputStream().close();
                if (pending != null) throw new IOException("PDF stream was not bound");
            } finally {
                pending = null;
            }
        }

        @Override public RandomAccess createBuffer() throws IOException {
            if (pending == null) {
                RandomAccess buffer = super.createBuffer();
                if (decoding != null) decoding.add(buffer);
                return buffer;
            }
            Slice slice = pending;
            pending = null;
            return slice;
        }
    }

    private static final class Slice implements RandomAccess {
        private final RandomAccessRead input;
        private final long start;
        private final long size;
        private long cursor;
        private boolean closed;

        Slice(RandomAccessRead input, long start, long size) {
            this.input = input;
            this.start = start;
            this.size = size;
        }

        @Override public int read(byte[] data, int offset, int count) throws IOException {
            if (isClosed()) throw new IOException("PDF stream closed");
            if (count == 0) return 0;
            if (isEOF()) return -1;
            // The parser and all streams share one document-owned file descriptor.
            synchronized (input) {
                long saved = input.getPosition();
                try {
                    input.seek(start + cursor);
                    int n = input.read(data, offset, Math.min(count, available()));
                    if (n <= 0) throw new EOFException();
                    cursor += n;
                    return n;
                } finally {
                    input.seek(saved);
                }
            }
        }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one) == -1 ? -1 : one[0] & 255;
        }
        @Override public int read(byte[] b) throws IOException { return read(b, 0, b.length); }
        @Override public int peek() throws IOException {
            int next = read();
            if (next >= 0) cursor--;
            return next;
        }
        @Override public byte[] readFully(int n) throws IOException {
            if (n < 0 || n > available()) throw new EOFException();
            byte[] bytes = new byte[n];
            for (int pos = 0; pos < n;) pos += read(bytes, pos, n - pos);
            return bytes;
        }
        @Override public void seek(long offset) throws IOException {
            if (offset < 0 || offset > size) throw new EOFException();
            cursor = offset;
        }
        @Override public void rewind(int bytes) throws IOException { seek(cursor - bytes); }
        @Override public long getPosition() { return cursor; }
        @Override public long length() { return size; }
        @Override public int available() { return (int) Math.min(Integer.MAX_VALUE, size - cursor); }
        @Override public boolean isEOF() { return cursor == size; }
        @Override public boolean isClosed() { return closed || input.isClosed(); }
        @Override public void close() { closed = true; }
        @Override public void write(int b) throws IOException { throw new IOException("Read-only PDF"); }
        @Override public void write(byte[] b) throws IOException { throw new IOException("Read-only PDF"); }
        @Override public void write(byte[] b, int start, int count) throws IOException { throw new IOException("Read-only PDF"); }
        @Override public void clear() throws IOException { throw new IOException("Read-only PDF"); }
    }
}

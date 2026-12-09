package cn.yuegou.app;

import android.database.Cursor;
import android.database.MatrixCursor;
import android.os.CancellationSignal;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract.Document;
import android.provider.DocumentsContract.Root;
import android.provider.DocumentsProvider;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;

/** 只读 SAF 根目录仅提供内置 PDF，不使用调用方输入作为文件路径。 */
public final class AcceptanceDocumentsProvider extends DocumentsProvider {
    private static final String ROOT = "fixtures";
    private static final String PDF = "fifteen-pages";
    private static final String SAMPLES = "selection-fixtures";
    private static final String LOCKED = "password-required";
    private static String asset(String id) throws FileNotFoundException {
        if ("selection".equals(id)) return "reflow-selection.pdf";
        if (PDF.equals(id)) return "reflow-acceptance-15.pdf";
        if (LOCKED.equals(id)) return "reflow-acceptance-locked.pdf";
        throw new FileNotFoundException();
    }
    private static final String[] ROOT_COLUMNS = {Root.COLUMN_ROOT_ID, Root.COLUMN_DOCUMENT_ID,
            Root.COLUMN_TITLE, Root.COLUMN_FLAGS, Root.COLUMN_MIME_TYPES, Root.COLUMN_ICON};
    private static final String[] DOC_COLUMNS = {Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME,
            Document.COLUMN_MIME_TYPE, Document.COLUMN_FLAGS, Document.COLUMN_SIZE};

    @Override public boolean onCreate() { return true; }

    @Override public Cursor queryRoots(String[] projection) {
        MatrixCursor result = new MatrixCursor(projection == null ? ROOT_COLUMNS : projection);
        result.newRow().add(Root.COLUMN_ROOT_ID, ROOT).add(Root.COLUMN_DOCUMENT_ID, ROOT)
                .add(Root.COLUMN_TITLE, "Reflow fixtures").add(Root.COLUMN_FLAGS, Root.FLAG_LOCAL_ONLY)
                .add(Root.COLUMN_MIME_TYPES, "application/pdf").add(Root.COLUMN_ICON, android.R.drawable.ic_menu_agenda);
        return result;
    }

    @Override public Cursor queryDocument(String id, String[] projection) throws FileNotFoundException {
        MatrixCursor result = new MatrixCursor(projection == null ? DOC_COLUMNS : projection);
        addDocument(result, id);
        return result;
    }

    private void addDocument(MatrixCursor result, String id) throws FileNotFoundException {
        boolean dir = ROOT.equals(id) || SAMPLES.equals(id);
        result.newRow().add(Document.COLUMN_DOCUMENT_ID, id)
                .add(Document.COLUMN_DISPLAY_NAME, dir ? (ROOT.equals(id) ? "Reflow fixtures" : "Selection samples") : asset(id))
                .add(Document.COLUMN_MIME_TYPE, dir ? Document.MIME_TYPE_DIR : "application/pdf")
                .add(Document.COLUMN_FLAGS, 0).add(Document.COLUMN_SIZE, dir ? null : source(id).length());
    }

    @Override public Cursor queryChildDocuments(String parent, String[] projection, String sortOrder)
            throws FileNotFoundException {
        MatrixCursor result = new MatrixCursor(projection == null ? DOC_COLUMNS : projection);
        if (SAMPLES.equals(parent)) { addDocument(result, "selection"); return result; }
        if (!ROOT.equals(parent)) throw new FileNotFoundException();
        addDocument(result, PDF);
        addDocument(result, LOCKED);
        addDocument(result, SAMPLES);
        return result;
    }

    @Override public boolean isChildDocument(String parent, String child) {
        return (ROOT.equals(parent) && (PDF.equals(child) || LOCKED.equals(child) || SAMPLES.equals(child) || "selection".equals(child)))
                || (SAMPLES.equals(parent) && "selection".equals(child));
    }

    @Override public synchronized ParcelFileDescriptor openDocument(String id, String mode, CancellationSignal signal)
            throws FileNotFoundException {
        if (!"r".equals(mode)) throw new FileNotFoundException();
        return ParcelFileDescriptor.open(source(id), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    private synchronized File source(String id) throws FileNotFoundException {
        String name = asset(id);
        File file = new File(getContext().getCacheDir(), name);
        if (!file.isFile()) {
            try (InputStream in = getContext().getAssets().open(name); FileOutputStream out = new FileOutputStream(file)) {
                byte[] buffer = new byte[4096];
                int n;
                while ((n = in.read(buffer)) != -1) out.write(buffer, 0, n);
            } catch (IOException e) {
                file.delete();
                throw new FileNotFoundException(e.toString());
            }
        }
        return file;
    }
}

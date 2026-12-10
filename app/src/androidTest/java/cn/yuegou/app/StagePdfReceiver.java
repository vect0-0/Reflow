package cn.yuegou.app;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import java.io.*;

/** Distinct test-APK package receives the real temporary Sharesheet grant, writes only its private QA files. */
public class StagePdfReceiver extends Activity {
    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        try {
            Uri uri = getIntent().getParcelableExtra(Intent.EXTRA_STREAM);
            if (!Intent.ACTION_SEND.equals(getIntent().getAction()) || uri == null || !"content".equals(uri.getScheme()) || !"cn.yuegou.app.originals".equals(uri.getAuthority())) return;
            File temp = File.createTempFile("stage-", ".tmp", getFilesDir());
            try (InputStream in = getContentResolver().openInputStream(uri); OutputStream out = new FileOutputStream(temp)) {
                byte[] buffer = new byte[8192]; int n, total = 0;
                while ((n = in.read(buffer)) != -1) { total += n; if (total > 1024*1024) throw new IOException("Oversize test fixture"); out.write(buffer,0,n); }
                if (!temp.renameTo(new File(getFilesDir(),"stage-received.pdf"))) throw new IOException("Cannot save received fixture");
            } finally { temp.delete(); }
        } catch (Exception ex) { android.util.Log.e("StagePdfReceiver", "Cannot receive", ex); }
        finally { finish(); }
    }
}

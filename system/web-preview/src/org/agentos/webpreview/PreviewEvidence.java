package org.agentos.webpreview;

import android.content.Context;
import android.os.Bundle;
import android.util.AtomicFile;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.util.Arrays;
import java.util.Comparator;
import org.json.JSONObject;

/** Last test per revision, bounded across all projects. No user Activity frames or account data. */
final class PreviewEvidence {
    private static final int KEEP = 12;

    private static File directory(Context context) { return new File(context.getCacheDir(), "previews"); }

    static synchronized boolean save(Context context, String key, JSONObject diagnostic, byte[] jpeg) {
        File dir = directory(context);
        if (!dir.isDirectory() && !dir.mkdir()) return false;
        AtomicFile file = new AtomicFile(new File(dir, key));
        try {
            var stream = file.startWrite();
            try {
                DataOutputStream out = new DataOutputStream(stream);
                out.writeUTF(diagnostic.toString());
                out.write(jpeg);
                out.flush();
                file.finishWrite(stream);
            } catch (IOException failure) {
                file.failWrite(stream);
                return false;
            }
            File[] entries = dir.listFiles();
            if (entries != null && entries.length > KEEP) {
                Arrays.sort(entries, Comparator.comparingLong(File::lastModified).reversed());
                for (int i = KEEP; i < entries.length; i++) entries[i].delete();
            }
            return true;
        } catch (IOException failure) {
            return false;
        }
    }

    static synchronized JSONObject read(Context context, String key, Bundle result) throws IOException {
        AtomicFile file = new AtomicFile(new File(directory(context), key));
        try (DataInputStream in = new DataInputStream(file.openRead())) {
            JSONObject diagnostic = new JSONObject(in.readUTF());
            byte[] jpeg = in.readNBytes(480 * 1024);
            if (jpeg.length == 0 || jpeg.length == 480 * 1024) throw new IOException();
            result.putByteArray("jpeg", jpeg);
            return diagnostic;
        } catch (IOException | org.json.JSONException failure) {
            throw new IOException("EVIDENCE_UNAVAILABLE");
        }
    }
}

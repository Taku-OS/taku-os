// SPDX-License-Identifier: Apache-2.0
package org.agentos.shopping;

import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Binder;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.taku.tryon.contract.LiveTryOnContract;

/** Private, immutable JPEG handoff. Tokens and expiry do not survive process death. */
final class ReferenceStore {
    static final String AUTHORITY = "org.agentos.shopping.reference";
    static final int MAX_BYTES = 3 * 1024 * 1024;
    private static final int MAX_ENTRIES = 4;
    private static final Map<String, Entry> entries = new LinkedHashMap<>();
    private static Handler cleanup;

    record Entry(File file, File portraitFile, long expiresAt, int readerUid) {}
    private ReferenceStore() {}

    static synchronized String put(Context context, byte[] jpeg, byte[] portrait) throws IOException {
        if (!validJpeg(jpeg) || (portrait != null && !validJpeg(portrait)))
            throw new IOException("Invalid JPEG reference");
        Context app = context.getApplicationContext();
        purge(app);
        File directory = directory(app);
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("Reference cache unavailable");
        String token = UUID.randomUUID().toString();
        File file = new File(directory, token + ".jpg");
        File portraitFile = portrait == null ? null : new File(directory, token + ".portrait.jpg");
        boolean stored = false;
        try {
            freeze(file, jpeg);
            if (portraitFile != null) freeze(portraitFile, portrait);
            while (entries.size() >= MAX_ENTRIES) {
                String first = entries.keySet().iterator().next();
                drop(app, first, entries.remove(first));
            }
            entries.put(token, new Entry(file, portraitFile,
                SystemClock.elapsedRealtime() + LiveTryOnContract.REFERENCE_TTL_MS, -1));
            if (cleanup == null) cleanup = new Handler(Looper.getMainLooper());
            cleanup.postDelayed(() -> purge(app), LiveTryOnContract.REFERENCE_TTL_MS + 1);
            stored = true;
            return token;
        } finally {
            if (!stored) {
                entries.remove(token);
                file.delete();
                if (portraitFile != null) portraitFile.delete();
            }
        }
    }

    private static boolean validJpeg(byte[] jpeg) {
        return jpeg != null && jpeg.length >= 4 && jpeg.length <= MAX_BYTES
            && (jpeg[0] & 255) == 255 && (jpeg[1] & 255) == 216
            && (jpeg[jpeg.length - 2] & 255) == 255 && (jpeg[jpeg.length - 1] & 255) == 217;
    }

    private static void freeze(File file, byte[] jpeg) throws IOException {
        File temporary = File.createTempFile("capture-", ".part", file.getParentFile());
        try {
            try (FileOutputStream output = new FileOutputStream(temporary)) {
                output.write(jpeg);
                output.getFD().sync();
            }
            if (!temporary.renameTo(file)) throw new IOException("Cannot freeze reference");
        } finally {
            temporary.delete();
        }
    }

    static synchronized Entry get(Context context, String token) {
        if (!validToken(token)) return null;
        purge(context.getApplicationContext());
        Entry entry = entries.get(token);
        if (entry == null) return null;
        if (!validFile(entry.file()) || (entry.portraitFile() != null && !validFile(entry.portraitFile()))) {
            drop(context, token, entries.remove(token));
            return null;
        }
        return entry;
    }

    static synchronized Entry grant(Context context, String token, int callerUid) {
        Entry entry = get(context, token);
        if (entry == null || entry.readerUid() != -1) return null;
        long identity = Binder.clearCallingIdentity();
        try {
            context.grantUriPermission(LiveTryOnContract.TARGET_PACKAGE, uri(token), Intent.FLAG_GRANT_READ_URI_PERMISSION);
            if (entry.portraitFile() != null)
                context.grantUriPermission(LiveTryOnContract.TARGET_PACKAGE, portraitUri(token), Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Entry granted = new Entry(entry.file(), entry.portraitFile(), entry.expiresAt(), callerUid);
            entries.put(token, granted);
            return granted;
        } catch (RuntimeException unavailable) {
            discard(context, token);
            return null;
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private static boolean validFile(File file) {
        return file.isFile() && file.length() >= 4 && file.length() <= MAX_BYTES;
    }

    static Uri uri(String token) {
        if (!validToken(token)) throw new IllegalArgumentException("Invalid reference token");
        return new Uri.Builder().scheme("content").authority(AUTHORITY).appendPath(token).build();
    }

    static Uri portraitUri(String token) {
        return uri(token).buildUpon().appendPath("portrait").build();
    }

    static synchronized void discard(Context context, String token) {
        if (validToken(token)) drop(context.getApplicationContext(), token, entries.remove(token));
    }

    static synchronized void purge(Context context) {
        long now = SystemClock.elapsedRealtime();
        Iterator<Map.Entry<String, Entry>> iterator = entries.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, Entry> item = iterator.next();
            if (item.getValue().expiresAt() <= now) {
                iterator.remove();
                drop(context, item.getKey(), item.getValue());
            }
        }
        // A restarted process cannot redeem old tokens, so remove its orphaned cache files too.
        Set<String> kept = new HashSet<>();
        for (Entry entry : entries.values()) {
            kept.add(entry.file().getName());
            if (entry.portraitFile() != null) kept.add(entry.portraitFile().getName());
        }
        File[] files = directory(context).listFiles();
        if (files != null) for (File file : files) if (!kept.contains(file.getName())) {
            String name = file.getName();
            if (name.endsWith(".jpg")) {
                int suffixLength = name.endsWith(".portrait.jpg") ? ".portrait.jpg".length() : ".jpg".length();
                String token = name.substring(0, name.length() - suffixLength);
                if (validToken(token)) revoke(context, token);
            }
            file.delete();
        }
    }

    static boolean validToken(String token) {
        return token != null && token.matches("[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}");
    }

    private static File directory(Context context) { return new File(context.getCacheDir(), "live-references"); }
    private static void drop(Context context, String token, Entry entry) {
        revoke(context, token);
        if (entry != null) {
            // An already-open descriptor remains valid after unlink.
            entry.file().delete();
            if (entry.portraitFile() != null) entry.portraitFile().delete();
        }
    }
    private static void revoke(Context context, String token) {
        try { context.revokeUriPermission(uri(token), Intent.FLAG_GRANT_READ_URI_PERMISSION); }
        catch (RuntimeException unavailable) { }
        try { context.revokeUriPermission(portraitUri(token), Intent.FLAG_GRANT_READ_URI_PERMISSION); }
        catch (RuntimeException unavailable) { }
    }
}

// SPDX-License-Identifier: Apache-2.0
package org.agentos.shopping;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.provider.OpenableColumns;
import java.io.File;
import java.io.FileNotFoundException;
import org.taku.tryon.contract.LiveTryOnContract;

/** A single-token read grant, not a filesystem or directory API. */
public final class ReferenceProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }

    private File referenceFile(Uri uri) throws FileNotFoundException {
        if (!"content".equals(uri.getScheme()) || !ReferenceStore.AUTHORITY.equals(uri.getAuthority())
                || uri.getPathSegments().isEmpty() || uri.getPathSegments().size() > 2)
            throw new FileNotFoundException("Unknown reference");
        String token = uri.getPathSegments().get(0);
        if (!ReferenceStore.validToken(token)) throw new FileNotFoundException("Unknown reference");
        boolean portrait = uri.getPathSegments().size() == 2;
        Uri expected = portrait ? ReferenceStore.portraitUri(token) : ReferenceStore.uri(token);
        if (!expected.equals(uri)) throw new FileNotFoundException("Unknown reference");
        int caller = Binder.getCallingUid();
        if (caller != Process.myUid()) {
            if (getContext().checkUriPermission(uri, Binder.getCallingPid(), caller,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION) != PackageManager.PERMISSION_GRANTED)
                throw new SecurityException("A read grant is required");
            if (portrait) {
                try {
                    if (getContext().getPackageManager().getPackageUid(LiveTryOnContract.TARGET_PACKAGE, 0) != caller)
                        throw new SecurityException("Unexpected portrait reader");
                } catch (PackageManager.NameNotFoundException unavailable) {
                    throw new SecurityException("Unexpected portrait reader");
                }
            }
        }
        ReferenceStore.Entry entry = ReferenceStore.get(getContext(), token);
        if (entry == null) throw new FileNotFoundException("Reference expired");
        File file = portrait ? entry.portraitFile() : entry.file();
        if (file == null) throw new FileNotFoundException("Portrait unavailable");
        return file;
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (!"r".equals(mode)) throw new SecurityException("Read-only reference");
        return ParcelFileDescriptor.open(referenceFile(uri), ParcelFileDescriptor.MODE_READ_ONLY);
    }

    @Override public String getType(Uri uri) {
        try { referenceFile(uri); return "image/jpeg"; }
        catch (FileNotFoundException unavailable) { throw new IllegalArgumentException("Reference unavailable"); }
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) {
        if (selection != null || args != null || sort != null) throw new IllegalArgumentException("No reference search");
        try {
            File file = referenceFile(uri);
            String[] columns = projection == null
                ? new String[] {OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE} : projection;
            Object[] values = new Object[columns.length];
            for (int i = 0; i < columns.length; i++) {
                if (OpenableColumns.DISPLAY_NAME.equals(columns[i])) values[i] = "try-on-reference.jpg";
                else if (OpenableColumns.SIZE.equals(columns[i])) values[i] = file.length();
                else throw new IllegalArgumentException("Unknown reference column");
            }
            MatrixCursor cursor = new MatrixCursor(columns, 1);
            cursor.addRow(values);
            return cursor;
        } catch (FileNotFoundException unavailable) { throw new IllegalArgumentException("Reference unavailable"); }
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException("Read only"); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { throw new UnsupportedOperationException("Read only"); }
    @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException("Read only"); }
}

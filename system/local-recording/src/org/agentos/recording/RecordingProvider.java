// SPDX-License-Identifier: Apache-2.0
package org.agentos.recording;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.Process;
import android.os.UserHandle;
import java.util.Locale;

/** Control only. Starting goes through the activity's human confirmation, never Binder. */
public final class RecordingProvider extends ContentProvider {
    @Override public boolean onCreate() { return true; }

    private boolean trusted(int uid) {
        if (uid == 0 || uid == Process.SYSTEM_UID || uid == Process.SHELL_UID) return true;
        return UserHandle.getUserHandleForUid(uid).equals(Process.myUserHandle())
                && getContext().getPackageManager().checkSignatures(Process.SYSTEM_UID, uid)
                        == PackageManager.SIGNATURE_MATCH;
    }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        if (!trusted(Binder.getCallingUid())) throw new SecurityException("PERMISSION_DENIED");
        if (arg != null || extras != null && !extras.isEmpty()) throw new IllegalArgumentException("INVALID_ARGUMENT");
        if ("stop".equals(method)) {
            long token = Binder.clearCallingIdentity();
            try { RecordingService.agentStop(); }
            finally { Binder.restoreCallingIdentity(token); }
        } else if (!"status".equals(method)) {
            throw new UnsupportedOperationException("UNSUPPORTED_OPERATION");
        }
        Bundle response = new Bundle();
        response.putString("state", RecordingService.RUN.state().name().toLowerCase(Locale.ROOT));
        return response;
    }

    @Override public String getType(Uri uri) { return null; }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String order) {
        throw new UnsupportedOperationException();
    }
    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
}

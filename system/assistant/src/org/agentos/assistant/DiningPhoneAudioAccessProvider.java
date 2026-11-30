package org.agentos.assistant;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;

/** Audio Engine can check the in-memory lease for one exact live call. */
public final class DiningPhoneAudioAccessProvider extends ContentProvider {
    private static final String AUDIO_PACKAGE = "org.agentos.audio";

    @Override public boolean onCreate() { return true; }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        Context context = getContext();
        PackageManager packages = context.getPackageManager();
        String[] callers = packages.getPackagesForUid(Binder.getCallingUid());
        boolean audio = callers != null && callers.length == 1 && AUDIO_PACKAGE.equals(callers[0])
                && AUDIO_PACKAGE.equals(getCallingPackage())
                && packages.checkSignatures(AUDIO_PACKAGE, context.getPackageName())
                        == PackageManager.SIGNATURE_MATCH;
        Bundle result = new Bundle();
        result.putBoolean("allowed", audio && "audio-access".equals(method)
                && DiningPhoneCallService.audioAllowed(arg));
        return result;
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] arguments, String order) {
        throw new UnsupportedOperationException();
    }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String selection, String[] arguments) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] arguments) {
        throw new UnsupportedOperationException();
    }
}

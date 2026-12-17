package org.agentos.assistant;

import android.content.Context;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import java.util.Set;

/** The worker may call Assistant, but cannot call an ordinary app domain directly. */
final class WebPreviewGateway {
    static final String PREFIX = "webPreview/";
    private static final String HOST = "org.agentos.webpreview";
    private static final Set<String> METHODS = Set.of("check", "list", "history", "begin", "append", "commit",
            "files", "read", "preview", "evidence", "deliver", "restore", "receipt");

    static Bundle call(Context context, int caller, String method, String project, Bundle extras) {
        if (caller != 0 && caller != 1000 && caller != 2000) throw new SecurityException("TRUSTED_CLI_REQUIRED");
        if (!method.startsWith(PREFIX) || !METHODS.contains(method.substring(PREFIX.length())))
            throw new IllegalArgumentException("INVALID_WEB_METHOD");
        long identity = Binder.clearCallingIdentity();
        try {
            var provider = context.getPackageManager().resolveContentProvider(HOST, PackageManager.MATCH_SYSTEM_ONLY);
            if (provider == null || !HOST.equals(provider.packageName) || !HOST.equals(provider.authority))
                throw new SecurityException("TRUSTED_WEB_PREVIEW_UNAVAILABLE");
            return context.getContentResolver().call(Uri.parse("content://" + HOST),
                    method.substring(PREFIX.length()), project, extras);
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }
}

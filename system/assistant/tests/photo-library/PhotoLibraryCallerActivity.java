package org.agentos.photos.tests;

import android.app.Activity;
import android.net.Uri;
import android.os.Bundle;
import java.nio.charset.StandardCharsets;

/** Disposable caller: sign with an unrelated key to test denial, platform key to test direct access.
 * No requested permissions; no gallery metadata is saved or displayed.
 */
public final class PhotoLibraryCallerActivity extends Activity {
    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);
        String result;
        try (var cursor = getContentResolver().query(
                Uri.parse("content://org.agentos.assistant.photos/images?limit=1"), null, null, null, null)) {
            result = cursor == null ? "SOURCE_UNAVAILABLE" : "ACCESS_GRANTED";
        } catch (SecurityException denied) {
            result = String.valueOf(denied.getMessage()).contains("PHOTO_TRUSTED_CALLER_REQUIRED")
                    ? "UNTRUSTED_CALLER_REJECTED" : "OTHER_PERMISSION_DENIAL";
        }
        try (var output = openFileOutput("result.txt", MODE_PRIVATE)) {
            output.write(result.getBytes(StandardCharsets.UTF_8));
        } catch (Exception error) { throw new IllegalStateException(error); }
        finish();
    }
}

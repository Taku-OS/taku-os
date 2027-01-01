package org.agentos.notebook;

import android.net.Uri;
import android.view.accessibility.AccessibilityNodeInfo;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** The address of the page a browser is showing, as opposed to what is being typed into the same field. */
public final class BrowserAddress {
    private static final Map<String, String> BARS = Map.of("com.android.chrome", "url_bar", "com.chrome.beta", "url_bar",
            "com.chrome.dev", "url_bar", "com.chrome.canary", "url_bar", "org.chromium.chrome", "url_bar",
            "org.lineageos.jelly", "autoCompleteTextView");
    /** A search, a shortened address or one without its scheme is not a link to the page. */
    private static final Pattern COMPLETE = Pattern.compile("(?i)https?://[^\\s\u2026]+");

    private BrowserAddress() {}

    /** The address field's view id without its package; null for an app that is no known browser. */
    public static String viewId(String packageName) { return BARS.get(packageName); }

    /** @return the complete http or https address, or null while the field is focused, hidden or holds anything else */
    public static String committed(List<AccessibilityNodeInfo> bars) {
        for (AccessibilityNodeInfo bar : bars) {
            if (!bar.isVisibleToUser() || bar.isPassword() || bar.isAccessibilityDataSensitive() || bar.isFocused()
                    || bar.isShowingHintText() || bar.getText() == null) continue;
            String text = bar.getText().toString().strip();
            if (COMPLETE.matcher(text).matches() && Uri.parse(text).getHost() != null) return text;
        }
        return null;
    }
}

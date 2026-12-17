package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.time.ZoneId;
import java.util.Locale;
import org.json.JSONObject;

/**
 * {@link ConnectorFeed} on the phone: the Home Feed's provider, reached as every caller of it is
 * ({@code content call}; the task service is a trusted caller), the system language and the
 * device's time zone. Kept apart so that the cards themselves are tested off the device.
 */
final class ConnectorFeedOnDevice {
    private static final String FEED = "content://org.agentos.agent.home-feed";

    private ConnectorFeedOnDevice() {}

    static ConnectorFeed create() {
        return new ConnectorFeed(new File("/data/local/agentos/connectors"), ConnectorFeedOnDevice::call, System::currentTimeMillis,
                ConnectorFeedOnDevice::language, ZoneId.systemDefault());
    }

    /** One Home Feed method. {@link ConnectorFeed.Refused} when the Feed answered and said no; any other failure means it was not reached. */
    private static void call(String method, JSONObject argument) throws Exception {
        String output = MemoryBridge.command("/system/bin/content", "call", "--user", "0", "--uri", FEED, "--method", method, "--arg", argument.toString());
        JSONObject answer = MemoryBridge.contentResult(output);
        if (answer == null) throw new IOException("Home Feed is unavailable");
        if (!answer.optBoolean("ok")) throw new ConnectorFeed.Refused(answer.optString("code", "FEED_ERROR"), answer.optString("message", "Home Feed refused the request"));
    }

    /** The system language: the one the user picked in Settings, else the product's, else the process default. */
    private static String language() {
        for (String key : new String[] {"persist.sys.locale", "ro.product.locale"})
            try {
                String tag = TaskBroker.command("/system/bin/getprop", key).trim();
                if (!tag.isEmpty()) return Locale.forLanguageTag(tag).getLanguage();
            } catch (Exception unavailable) {
                break;
            }
        return Locale.getDefault().getLanguage();
    }
}

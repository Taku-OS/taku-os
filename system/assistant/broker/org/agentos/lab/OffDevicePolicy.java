package org.agentos.lab;

import java.io.IOException;
import java.util.Iterator;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Which phone tools may run as observations: in read-only conversations, and without the approval card
 * in ask conversations.
 *
 * <p>A conversation always holds the user's data: every turn carries the memory card and board, buffered
 * events (texts, notifications) and the screen in front of the user. So a tool that sends something the
 * model wrote or chose to a server (a search query, a question, a web address) can carry that data away,
 * and it is never an observation, whatever it returns. Only the tools in {@link #CONTAINED} can be
 * observations; any other tool is an action, so a new tool that contacts a server asks first (ask) or is
 * refused (read-only) until its author decides it sends nothing out.
 */
final class OffDevicePolicy {
    /**
     * Reads whose calls send nothing the model wrote or chose off the device. {@code notebook_read_video}
     * downloads the saved item's own source video; calendar, Surf, Shortcut, events, matter and audio
     * calls are reads only where their own classifier says so (a FreeBusy lookup, for one, is not).
     */
    private static final Set<String> CONTAINED = Set.of("inspect_ui", "vault_list", "list_shortcuts", "device_info",
            "crop_card_image", "card_layout_guide", "screen_status", "inspect_uber_upcoming", "observe_background",
            "memory_search", "memory_get", "notebook_recall", "notebook_read_video", "video_provider_status",
            "notebook_lists", "notebook_query", "apps", "matter", "events", "audio", "calendar", "location",
            "travel_plan", "surf", "run_shortcut", "payment_split", "media_playback", "slack", "mail",
            "app_usage", "content_assess", "content_wellbeing", "feed");
    /**
     * Tools that can send their arguments to a server, including searches via Taku Workers or a
     * food delivery app. Their approval card shows every argument in full.
     */
    private static final Set<String> SENDS_ARGUMENTS = Set.of("understand_video", "fetch_card_image",
            "public_discussion", "shopping_compare", "food_delivery");
    /** The approval card shows at most this many detail blocks of at most this many characters. */
    static final int DETAILS = 8, DETAIL_CHARS = 2000;
    private static final int PART_CHARS = 1900, KEY_CHARS = 80;

    private OffDevicePolicy() {}

    /** Whether this tool may be an observation; any tool not declared contained is an action. */
    static boolean contained(String tool) { return matches(tool, CONTAINED); }

    static boolean sendsArguments(String tool) { return matches(tool, SENDS_ARGUMENTS); }

    private static boolean matches(String tool, Set<String> names) {
        for (String name : names) if (NativeBridge.matchesTool(tool, name)) return true;
        return false;
    }

    /**
     * The approval card's details for a tool that sends its arguments off the device: every argument
     * with a value, in full. A long value continues in the next block. Arguments that do not fit the card
     * are refused ({@code TOO_LARGE_TO_CONFIRM}) rather than shown in part, as connector cards are.
     */
    static JSONArray approvalDetails(JSONObject args) throws IOException {
        JSONArray details = new JSONArray();
        if (args == null) return details;
        for (Iterator<String> keys = args.keys(); keys.hasNext();) {
            String key = keys.next();
            Object value = args.opt(key);
            String text = value instanceof String ? (String) value : String.valueOf(value);
            if (value == null || value == JSONObject.NULL || text.isEmpty()) continue;
            if (key.length() > KEY_CHARS) throw new IOException("TOO_LARGE_TO_CONFIRM");
            for (int start = 0, part = 1; start < text.length(); start += PART_CHARS, part++) {
                if (details.length() == DETAILS) throw new IOException("TOO_LARGE_TO_CONFIRM");
                details.put(key + (part == 1 ? "" : " (" + part + ")") + ": "
                        + text.substring(start, Math.min(text.length(), start + PART_CHARS)));
            }
        }
        return details;
    }
}

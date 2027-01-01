package org.agentos.lab;

import java.io.IOException;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import org.json.JSONObject;

/** The Agent's changes to the merged library: what each one is called, which of them only the user may decide, and what the card asks. */
final class LibraryChanges {
    /** Tool name to the Memory method that carries it out. */
    private static final Map<String, String> METHODS = Map.of("library_write", "libraryWrite", "library_restore", "libraryRestore",
            "library_import_plans", "planImport", "library_profile_set", "profileSet", "library_person_allow", "personAllow",
            "library_clear_captures", "clearCaptures", "library_configure", "configure");
    private static final Set<String> SAVED_SETTINGS = Set.of("screenshots", "placeReminders", "aiFiling", "appearance");
    private static final Set<String> SETTINGS = Set.of("enabled", "takuChats", "queryEnabled", "agentProfile", "agentBoard", "nudges",
            "autoOrganize", "retentionDays", "userName", "library",
            "saveSyncBrowser", "saveSyncXiaohongshu", "saveSyncInstagram", "saveSyncYoutube");

    private LibraryChanges() {}

    static String method(String tool) {
        for (var change : METHODS.entrySet()) if (NativeBridge.matchesTool(tool, change.getKey())) return change.getValue();
        return null;
    }

    static boolean is(String tool) { return method(tool) != null; }

    /**
     * Letting the Agent use something, switching something on and erasing every record are the user's decision in every
     * permission mode. Taking a permission back or switching something off follows the conversation's mode.
     */
    static boolean needsUser(String tool, JSONObject args) {
        String method = method(tool);
        if (method == null) return false;
        return switch (method) {
            case "clearCaptures" -> true;
            case "profileSet" -> args != null && args.optBoolean("allowUse");
            case "personAllow" -> args != null && args.optBoolean("allowed");
            case "configure" -> args != null && !onlyOff(args);
            default -> false;
        };
    }

    private static boolean onlyOff(JSONObject settings) {
        for (Iterator<String> keys = settings.keys(); keys.hasNext();) {
            Object value = settings.opt(keys.next());
            if (!(value instanceof JSONObject saved ? onlyOff(saved) : Boolean.FALSE.equals(value))) return false;
        }
        return true;
    }

    /** Refuses a setting this tool does not offer before the user is asked about it. */
    static void check(String tool, JSONObject args) throws IOException {
        if (!"configure".equals(method(tool))) return;
        if (!only(args, SETTINGS) || args.has("library") && !only(args.optJSONObject("library"), SAVED_SETTINGS))
            throw new IOException("INVALID_LIBRARY_SETTING");
    }

    private static boolean only(JSONObject settings, Set<String> offered) {
        if (settings == null || settings.length() == 0) return false;
        for (Iterator<String> keys = settings.keys(); keys.hasNext();) if (!offered.contains(keys.next())) return false;
        return true;
    }

    static String question(String tool, JSONObject args) {
        return switch (method(tool)) {
            case "libraryWrite" -> "Allow this change to your Taku Memory library?";
            case "libraryRestore" -> "Allow restoring this deleted item?";
            case "planImport" -> "Allow saving these events to your Taku Memory library?";
            case "profileSet" -> needsUser(tool, args) ? "Save this personal detail and let Taku use it in relevant replies?"
                    : "Allow changing this personal detail in Taku Memory?";
            case "personAllow" -> needsUser(tool, args) ? "Let Taku use what Memory knows about this person?"
                    : "Stop Taku using what Memory knows about this person?";
            case "clearCaptures" -> "Delete every automatic screen, notification and conversation record, and what was derived from them? "
                    + "This cannot be undone. Saved items, memories and plans stay.";
            default -> "Allow changing these Taku Memory settings?";
        };
    }

    /** A grant goes through the confirmed route and only after the user's answer; everything else through the ordinary one. */
    static JSONObject run(int user, String tool, JSONObject args, boolean approved) throws Exception {
        check(tool, args);
        String method = method(tool);
        boolean decided = needsUser(tool, args);
        if (decided && !approved) throw new IOException("LIBRARY_CONFIRMATION_REQUIRED");
        if (decided && Set.of("profileSet", "personAllow").contains(method))
            return NotebookBridge.provider(user, NotebookBridge.CONFIRMED, new JSONObject().put("method", method).put("arguments", args));
        return NotebookBridge.provider(user, method, args);
    }
}

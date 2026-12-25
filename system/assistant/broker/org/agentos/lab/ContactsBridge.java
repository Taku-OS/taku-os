package org.agentos.lab;

import java.io.IOException;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Authoritative contacts with mandatory native approval for every mutation. */
final class ContactsBridge {
    private static final Set<String> READS = Set.of("search", "get");
    private static final Set<String> WRITES = Set.of("create", "update", "delete");
    private static final List<String> FIELDS = List.of("displayName", "phones", "emails", "organization", "title", "note", "starred");

    static boolean observation(JSONObject args) { return args != null && READS.contains(args.optString("action")); }
    static boolean requiresApproval(JSONObject args) { return args != null && WRITES.contains(args.optString("action")); }

    static String approvalReason(JSONObject args) {
        return switch (args == null ? "" : args.optString("action")) {
            case "create" -> "Allow saving this new contact?";
            case "update" -> "Allow updating contact #" + args.optLong("contactId") + " with these changes?";
            case "delete" -> "Allow deleting contact #" + args.optLong("contactId") + " and its contact data?";
            default -> "Allow this contacts operation?";
        };
    }

    record Approval(JSONObject arguments, JSONArray details) {}

    static Approval prepareApproval(JSONObject input) throws Exception {
        int user = PhoneAppCatalog.currentUser();
        JSONObject args = new JSONObject(input.toString()).put("approvedUser", user);
        args.remove("expectedRevision");
        if (!requiresApproval(args)) throw new IOException("CONTACTS_ACTION_UNSUPPORTED");
        JSONArray details = new JSONArray();
        String action = args.getString("action");
        if (!action.equals("create")) {
            Object id = args.opt("contactId");
            if (!(id instanceof Integer || id instanceof Long) || ((Number) id).longValue() <= 0)
                throw new IOException("INVALID_CONTACT_ID");
            JSONObject current;
            try { current = callProvider(user, "get", new JSONObject().put("contactId", id)); }
            catch (IOException error) { throw error; }
            catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt(); throw new IOException("CONTACTS_PROVIDER_UNAVAILABLE", interrupted);
            } catch (Exception unavailable) { throw new IOException("CONTACTS_PROVIDER_UNAVAILABLE", unavailable); }
            if (current.optLong("contactId") != ((Number) id).longValue() || current.optString("revision").isBlank())
                throw new IOException("CONTACT_CHANGED");
            args.put("expectedRevision", current.getString("revision"));
            JSONArray suffixes = new JSONArray();
            JSONArray phones = current.getJSONArray("phones");
            for (int i = 0; i < phones.length(); i++) suffixes.put(phones.getJSONObject(i).getString("suffix"));
            append(details, "Current contact: " + new JSONObject().put("contactId", id)
                    .put("displayName", current.getString("displayName")).put("phoneSuffixes", suffixes));
        }
        if (action.equals("delete")) append(details, "Delete this contact and all of its raw contact records.");
        else {
            JSONObject proposed = new JSONObject();
            for (String field : FIELDS) if (args.has(field)) proposed.put(field, args.get(field));
            if (proposed.length() == 0) throw new IOException("INVALID_ARGUMENT");
            // JSON keeps empty strings/arrays and line breaks explicit; no hidden clearing or truncation.
            append(details, (action.equals("create") ? "New contact: " : "Proposed changes: ") + proposed.toString(2));
        }
        return new Approval(args, details);
    }

    private static void append(JSONArray details, String value) throws IOException {
        // Escape formatting controls in untrusted contact data rather than letting them reorder the card.
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (Character.getType(c) == Character.FORMAT) text.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) c));
            else text.append(c);
        }
        for (int start = 0; start < text.length();) {
            if (details.length() >= OffDevicePolicy.DETAILS) throw new IOException("TOO_LARGE_TO_CONFIRM");
            int end = Math.min(text.length(), start + 1900);
            if (end < text.length() && Character.isHighSurrogate(text.charAt(end - 1)) && Character.isLowSurrogate(text.charAt(end))) end--;
            details.put(text.substring(start, end));
            start = end;
        }
    }

    static JSONObject control(JSONObject input) throws Exception {
        if (input == null) throw new IOException("CONTACTS_ACTION_UNSUPPORTED");
        JSONObject args = new JSONObject(input.toString());
        String action = args.optString("action");
        if (!READS.contains(action) && !WRITES.contains(action)) throw new IOException("CONTACTS_ACTION_UNSUPPORTED");
        int user = PhoneAppCatalog.currentUser();
        if (WRITES.contains(action) && (args.optInt("approvedUser", -1) != user ||
                !action.equals("create") && args.optString("expectedRevision").isBlank()))
            throw new IOException("CONTACT_CHANGED");
        args.remove("action");
        args.remove("approvedUser");
        return callProvider(user, action, args);
    }

    private static JSONObject callProvider(int user, String method, JSONObject args) throws Exception {
        String output = MemoryBridge.command("/system/bin/content", "call", "--user", Integer.toString(user),
                "--uri", "content://org.agentos.assistant.contacts", "--method", method, "--arg", args.toString());
        JSONObject envelope = MemoryBridge.contentResult(output);
        if (envelope == null) throw new IOException("CONTACTS_PROVIDER_UNAVAILABLE");
        if (!envelope.optBoolean("ok")) throw new IOException(envelope.optString("code", "CONTACTS_PROVIDER_ERROR"));
        return envelope.getJSONObject("result");
    }

    private static JSONObject entries(String value, int max, String... types) throws Exception {
        JSONObject fields = new JSONObject().put(value, PhoneNativeTools.string(max))
                .put("type", new JSONObject().put("type", "string").put("enum", new JSONArray(types)).put("default", "other"));
        return new JSONObject().put("type", "array").put("maxItems", 20).put("items", new JSONObject().put("type", "object")
                .put("properties", fields).put("required", new JSONArray().put(value)).put("additionalProperties", false));
    }

    static JSONObject definition() throws Exception {
        JSONObject fields = new JSONObject()
                .put("action", new JSONObject().put("type", "string").put("enum", new JSONArray(new String[]{"search", "get", "create", "update", "delete"})))
                .put("query", PhoneNativeTools.string(256))
                .put("contactId", new JSONObject().put("type", "integer").put("minimum", 1))
                .put("limit", new JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 50).put("default", 20))
                .put("offset", new JSONObject().put("type", "integer").put("minimum", 0).put("maximum", Integer.MAX_VALUE).put("default", 0))
                .put("displayName", PhoneNativeTools.string(200).put("minLength", 1))
                .put("phones", entries("number", 128, "mobile", "home", "work", "main", "other"))
                .put("emails", entries("address", 320, "home", "work", "other"))
                .put("organization", PhoneNativeTools.string(200)).put("title", PhoneNativeTools.string(200))
                .put("note", PhoneNativeTools.string(2000)).put("starred", new JSONObject().put("type", "boolean"));
        return new JSONObject().put("type", "function").put("name", "contacts")
                .put("description", "Search, view, save, edit or delete the real Android contacts. ALWAYS use this tool or its CLI; NEVER open the Contacts UI to tap or screenshot. search matches normalized names, phone digits, emails and organization; query defaults empty, limit 20 (1..50), offset 0. Returns items, total, nextOffset and duplicateNames across all matches. If ambiguousName is true or duplicateNames is nonempty, ask the user to choose using contactId, phone suffix, email or organization before mutating or dialing; never guess from a name. get needs contactId and includes note and rawContactCount. create requires displayName and returns possibleDuplicates; phones/emails are optional arrays of at most 20 typed values. update needs contactId and at least one mutable field; only supplied fields change, empty arrays/strings clear them. delete needs contactId. All mutations ALWAYS require native approval, including full mode, and are blocked in read-only conversations; do not call confirm_action separately. Approvals show current authoritative identity and proposed changes. On CONTACT_CHANGED, re-read and request fresh approval. Permission failures are errors, never empty results.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties", fields)
                        .put("required", new JSONArray().put("action")).put("additionalProperties", false));
    }

    private ContactsBridge() {}
}

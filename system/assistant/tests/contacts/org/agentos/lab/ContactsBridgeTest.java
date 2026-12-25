package org.agentos.lab;

import java.io.IOException;
import java.util.Arrays;
import org.json.JSONArray;
import org.json.JSONObject;

public final class ContactsBridgeTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Action { void run() throws Exception; }
    private static void fails(String code, Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (IOException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }

    public static void main(String[] args) throws Exception {
        for (String action : new String[]{"search", "get", "create", "update", "delete", "unknown", ""}) {
            JSONObject input = new JSONObject().put("action", action);
            check(ContactsBridge.observation(input) == Arrays.asList("search", "get").contains(action), "Observation " + action);
            check(ContactsBridge.requiresApproval(input) == Arrays.asList("create", "update", "delete").contains(action), "Mandatory approval " + action);
        }
        check(!ContactsBridge.observation(null) && !ContactsBridge.requiresApproval(null), "Null fails closed");
        for (String tool : new String[]{"contacts", "taku_phone.contacts", "taku_phone/contacts", "taku_phone__contacts"})
            check(OffDevicePolicy.contained(tool), "Contained alias " + tool);
        check(!OffDevicePolicy.contained("contacts_fake"), "No prefix trust");
        JSONObject definition = ContactsBridge.definition(), schema = definition.getJSONObject("inputSchema"), fields = schema.getJSONObject("properties");
        check(definition.getString("name").equals("contacts") && !schema.getBoolean("additionalProperties"), "Tool definition");
        check(fields.getJSONObject("action").getJSONArray("enum").length() == 5, "Five actions");
        check(fields.getJSONObject("limit").getInt("maximum") == 50 && fields.getJSONObject("phones").getInt("maxItems") == 20
                && fields.getJSONObject("emails").getJSONObject("items").getJSONArray("required").getString(0).equals("address"), "Bounded nested schema");
        JSONObject input = new JSONObject().put("action", "search").put("query", "Alice");
        MemoryBridge.result = new JSONObject().put("ok", true).put("result", new JSONObject().put("items", new JSONArray()));
        ContactsBridge.control(input);
        check(input.has("action"), "Arguments remain untouched");
        check(Arrays.equals(Arrays.copyOf(MemoryBridge.command, 9), new String[]{"/system/bin/content", "call", "--user", "10", "--uri",
                "content://org.agentos.assistant.contacts", "--method", "search", "--arg"}), "Exact current-user CLI");
        check(new JSONObject(MemoryBridge.command[9]).getString("query").equals("Alice") && !new JSONObject(MemoryBridge.command[9]).has("action"), "Method split from payload");
        JSONObject current = new JSONObject().put("contactId", 42).put("revision", "42:5@7").put("displayName", "Alice\n\u202eExample")
                .put("phones", new JSONArray().put(new JSONObject().put("number", "+12025550123").put("suffix", "0123")));
        MemoryBridge.result.put("result", current);
        for (String action : new String[]{"update", "delete"}) {
            JSONObject mutation = new JSONObject().put("action", action).put("contactId", 42).put("organization", "");
            mutation.put("expectedRevision", "forged").put("approvedUser", 99);
            var approval = ContactsBridge.prepareApproval(mutation);
            String details = approval.details().toString();
            check(details.contains("Alice") && details.contains("0123") && !details.contains("12025550123") && !details.contains("\u202e"), "Authoritative safe identity preview");
            check(MemoryBridge.command[7].equals("get") && new JSONObject(MemoryBridge.command[9]).length() == 1, "Lookup strictly by ID");
            check(ContactsBridge.approvalReason(mutation).contains("42"), "ID in reason");
            ContactsBridge.control(approval.arguments());
            JSONObject write = new JSONObject(MemoryBridge.command[9]);
            check(write.getString("expectedRevision").equals("42:5@7") && !write.has("approvedUser"), "Dispatch binds the provider revision");
            check(mutation.getString("expectedRevision").equals("forged"), "Do not mutate model arguments");
            fails("CONTACT_CHANGED", () -> ContactsBridge.control(mutation));
            fails("CONTACT_CHANGED", () -> ContactsBridge.control(approval.arguments().put("approvedUser", 11)));
            if (action.equals("update")) check(details.contains("organization") && details.contains("Proposed changes"), "Explicit clearing preview");
            else check(details.contains("all of its raw contact"), "Deletion scope");
        }
        JSONObject create = new JSONObject().put("action", "create").put("displayName", "Alice")
                .put("phones", new JSONArray().put(new JSONObject().put("number", "+12025550123").put("type", "mobile")))
                .put("emails", new JSONArray().put(new JSONObject().put("address", "a@example.com")))
                .put("organization", "Example").put("title", "Manager").put("note", "😀".repeat(1000)).put("starred", false);
        MemoryBridge.command = null;
        JSONArray details = ContactsBridge.prepareApproval(create).details();
        String joined = ""; for (int i = 0; i < details.length(); i++) {
            String block = details.getString(i);
            check(block.length() <= 2000 && !Character.isHighSurrogate(block.charAt(block.length() - 1)), "Card block bound and complete Unicode characters");
            joined += block;
        }
        JSONObject preview = new JSONObject(joined.substring("New contact: ".length()));
        check(preview.getString("note").length() == 2000 && preview.getJSONArray("phones").getJSONObject(0).getString("number").equals("+12025550123")
                && preview.getJSONArray("emails").getJSONObject(0).getString("address").equals("a@example.com") && !preview.getBoolean("starred"), "Exact complete create values");
        check(MemoryBridge.command == null, "Create preview needs no provider read");
        fails("TOO_LARGE_TO_CONFIRM", () -> ContactsBridge.prepareApproval(new JSONObject().put("action", "create").put("note", "x".repeat(16000))));
        fails("INVALID_ARGUMENT", () -> ContactsBridge.prepareApproval(new JSONObject().put("action", "create")));
        fails("INVALID_CONTACT_ID", () -> ContactsBridge.prepareApproval(new JSONObject().put("action", "delete").put("contactId", "42")));
        MemoryBridge.result = new JSONObject().put("ok", false).put("code", "CONTACTS_PERMISSION_DENIED");
        fails("CONTACTS_PERMISSION_DENIED", () -> ContactsBridge.control(input));
        fails("CONTACTS_PERMISSION_DENIED", () -> ContactsBridge.prepareApproval(new JSONObject().put("action", "delete").put("contactId", 42)));
        MemoryBridge.result = null;
        fails("CONTACTS_PROVIDER_UNAVAILABLE", () -> ContactsBridge.control(input));
        fails("CONTACTS_ACTION_UNSUPPORTED", () -> ContactsBridge.control(new JSONObject().put("action", "dial")));
        fails("CONTACTS_ACTION_UNSUPPORTED", () -> ContactsBridge.control(null));
        System.out.println("ContactsBridgeTest: " + checks + " checks passed");
    }
}

final class MemoryBridge {
    static String[] command; static JSONObject result;
    static String command(String... args) { command = args; return "provider reply"; }
    static JSONObject contentResult(String output) { return result; }
}
final class PhoneAppCatalog { static int currentUser() { return 10; } }
final class PhoneNativeTools { static JSONObject string(int max) { return new JSONObject().put("type", "string").put("maxLength", max); } }
final class NativeBridge {
    static boolean matchesTool(String tool, String name) {
        return tool.equals(name) || tool.equals("taku_phone." + name) || tool.equals("taku_phone/" + name) || tool.equals("taku_phone__" + name);
    }
}

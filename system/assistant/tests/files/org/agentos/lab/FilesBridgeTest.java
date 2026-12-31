package org.agentos.lab;

import java.io.IOException;
import java.util.Arrays;
import java.util.Set;
import org.json.JSONObject;

public final class FilesBridgeTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Action { void run() throws Exception; }
    private static void fails(String code, Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (IOException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }

    public static void main(String[] args) throws Exception {
        MemoryBridge.result = new JSONObject().put("ok", true).put("result", new JSONObject().put("marker", "authoritative"));
        for (String action : new String[]{"list", "get", "read_text", "trash", "restore", "rename", "move", "copy"}) {
            JSONObject input = new JSONObject().put("action", action).put("fileId", 42);
            check(FilesBridge.observation(input) == Set.of("list", "get", "read_text").contains(action), "Observation " + action);
            check(FilesBridge.requiresApproval(input) == action.equals("trash"), "Mandatory approval " + action);
            if (action.equals("trash")) {
                fails("FILE_CHANGED", () -> FilesBridge.control(input));
                continue;
            }
            check(FilesBridge.control(input).getString("marker").equals("authoritative"), "Provider result preserved");
            check(input.has("action"), "Caller input unchanged");
            check(Arrays.equals(Arrays.copyOf(MemoryBridge.command, 9), new String[]{"/system/bin/content", "call", "--user", "10", "--uri",
                    "content://org.agentos.assistant.files", "--method", action, "--arg"}), "Exact action/current-user CLI");
            check(new JSONObject(MemoryBridge.command[9]).length() == 1, "Clean provider payload");
        }
        MemoryBridge.ticket = true;
        FilesBridge.control(new JSONObject().put("action", "copy").put("fileId", 42));
        check(MemoryBridge.command[7].equals("operation/status") && new JSONObject(MemoryBridge.command[9])
                .getString("operationId").equals("copy-1") && MemoryBridge.submissions == 1, "Poll one copy ticket");
        MemoryBridge.ticket = false;
        check(!FilesBridge.observation(null) && !FilesBridge.requiresApproval(null), "Null fails closed");
        check(!FilesBridge.observation(new JSONObject().put("action", "unknown")), "Unknown action is not a read");
        for (String name : new String[]{"files", "taku_phone.files", "taku_phone/files", "taku_phone__files"}) check(OffDevicePolicy.contained(name), "Exact contained alias");
        check(!OffDevicePolicy.contained("files_fake"), "No prefix trust");
        JSONObject definition = FilesBridge.definition(), schema = definition.getJSONObject("inputSchema"), fields = schema.getJSONObject("properties");
        check(definition.getString("name").equals("files") && !schema.getBoolean("additionalProperties"), "Definition");
        check(fields.getJSONObject("action").getJSONArray("enum").length() == 8, "Eight actions");
        check(fields.getJSONObject("limit").getInt("maximum") == 50 && fields.getJSONObject("maxBytes").getInt("maximum") == 131072, "Bounds advertised");
        check(definition.getString("description").contains("NEVER open the Files app") && definition.getString("description").contains("1..32 MiB"), "CLI-first route and bounded binary access");
        JSONObject current = new JSONObject().put("fileId", 42).put("revision", "external_primary:42:17:0").put("displayName", "Invoice\n\u202e.PDF")
                .put("relativePath", "Download/Receipts/").put("mimeType", "application/pdf").put("sizeBytes", 12345);
        MemoryBridge.result.put("result", current);
        for (String action : new String[]{"trash", "restore"}) {
            JSONObject mutation = new JSONObject().put("action", action).put("fileId", 42).put("displayName", "forged")
                    .put("approvedUser", 99).put("expectedRevision", "forged");
            var approval = FilesBridge.prepareApproval(mutation);
            String details = approval.details().toString();
            check(details.contains("Invoice") && details.contains("Download/Receipts/") && details.contains("application/pdf") && details.contains("12345"), "Authoritative filename/path/MIME/size");
            check(!details.contains("forged") && !details.contains("\u202e"), "Untrusted arguments and bidi cannot alter preview");
            JSONObject query = new JSONObject(MemoryBridge.command[9]);
            check(MemoryBridge.command[7].equals("get") && query.getLong("fileId") == 42 && query.getBoolean("includeTrashed") && query.length() == 2, "Approval read includes trash by ID");
            FilesBridge.control(approval.arguments());
            JSONObject write = new JSONObject(MemoryBridge.command[9]);
            check(write.getString("expectedRevision").equals("external_primary:42:17:0") && !write.has("approvedUser"),
                    "Use the revision of the approved file");
            check(mutation.getString("expectedRevision").equals("forged"), "Do not mutate model arguments");
            fails("FILE_CHANGED", () -> FilesBridge.control(approval.arguments().put("approvedUser", 11)));
        }
        JSONObject target = new JSONObject().put("fileId", 99).put("displayName", "Target.pdf").put("relativePath", "Documents/")
                .put("mimeType", "application/pdf").put("sizeBytes", 77);
        for (String action : new String[]{"rename", "move", "copy"}) {
            JSONObject request = new JSONObject().put("action", action).put("fileId", 42).put("overwrite", true).put("expectedState", "forged");
            MemoryBridge.result.put("result", new JSONObject().put("source", current).put("collisions", new org.json.JSONArray().put(target))
                    .put("targetPath", "Documents/").put("newName", "Target.pdf").put("state", "provider-snapshot"));
            FilesBridge.Approval approval = FilesBridge.prepareApproval(request);
            check(FilesBridge.requiresApproval(request), "Overwrite always asks: " + action);
            check(approval.details().toString().contains("Invoice") && approval.details().toString().contains("Target.pdf")
                    && approval.details().toString().contains("77"), "Exact source AND collision details");
            check(approval.arguments().getString("expectedState").equals("provider-snapshot") && request.getString("expectedState").equals("forged"), "Provider snapshot replaces untrusted state without mutating input");
            check(MemoryBridge.command[7].equals("prepare") && new JSONObject(MemoryBridge.command[9]).getString("operation").equals(action), "Provider prepares exact operation");
        }
        MemoryBridge.result.put("result", current);
        fails("INVALID_FILE_ID", () -> FilesBridge.prepareApproval(new JSONObject().put("action", "trash").put("fileId", "42")));
        current.put("displayName", "x".repeat(16000));
        fails("TOO_LARGE_TO_CONFIRM", () -> FilesBridge.prepareApproval(new JSONObject().put("action", "trash").put("fileId", 42)));
        MemoryBridge.result = new JSONObject().put("ok", false).put("code", "FILES_PERMISSION_DENIED");
        fails("FILES_PERMISSION_DENIED", () -> FilesBridge.control(new JSONObject().put("action", "list")));
        fails("FILES_PERMISSION_DENIED", () -> FilesBridge.prepareApproval(new JSONObject().put("action", "trash").put("fileId", 42)));
        MemoryBridge.result = null;
        fails("FILES_SOURCE_UNAVAILABLE", () -> FilesBridge.control(new JSONObject().put("action", "list")));
        fails("FILES_ACTION_UNSUPPORTED", () -> FilesBridge.control(new JSONObject().put("action", "delete")));
        fails("FILES_ACTION_UNSUPPORTED", () -> FilesBridge.control(null));
        System.out.println("FilesBridgeTest: " + checks + " checks passed");
    }
}

final class MemoryBridge {
    static String[] command; static JSONObject result;
    static String command(String... args) { command = args; return "provider reply"; }
    static boolean ticket;
    static int submissions;
    static JSONObject contentResult(String output) {
        if (ticket && command[7].equals("copy")) {
            if (++submissions != 1) throw new AssertionError("Copy submitted twice");
            return new JSONObject().put("ok", true).put("result",
                    new JSONObject().put("pending", true).put("operationId", "copy-1"));
        }
        return result;
    }
}
final class PhoneAppCatalog { static int currentUser() { return 10; } }
final class PhoneNativeTools { static JSONObject string(int max) { return new JSONObject().put("type", "string").put("maxLength", max); } }
final class NativeBridge {
    static boolean matchesTool(String tool, String name) {
        return tool.equals(name) || tool.equals("taku_phone." + name) || tool.equals("taku_phone/" + name) || tool.equals("taku_phone__" + name);
    }
}

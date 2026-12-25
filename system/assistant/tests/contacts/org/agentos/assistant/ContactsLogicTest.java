package org.agentos.assistant;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;

public final class ContactsLogicTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Action { void run() throws Exception; }
    private static void fails(String code, Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (IllegalArgumentException | IllegalStateException | SecurityException expected) {
            check(code.equals(expected.getMessage()), expected.toString());
        }
    }
    private static Map<String, Object> patch(String json, boolean create) throws Exception { return ContactsStore.patch(new JSONObject(json), create); }
    private static ContactsLogic.Contact contact(long id, String name, boolean starred) {
        return new ContactsLogic.Contact(id, name, starred, List.of(new ContactsLogic.Phone("+1 (202) 555-0123", 2)),
                List.of(new ContactsLogic.Email("Alice@Example.com", 2)), "Example Labs", "Engineer", "Notes", 2);
    }

    public static void main(String[] args) throws Exception {
        check(patch("{\"displayName\":\" Alice \"}", true).get("displayName").equals("Alice"), "Trimmed required name");
        for (String json : new String[]{"{}", "{\"displayName\":null}", "{\"displayName\":3}", "{\"displayName\":\" \"}"})
            fails("INVALID_CONTACT_NAME", () -> patch(json, true));
        for (String name : new String[]{"A\u0000B", "A\nB", "A\tB", "A\u007f", "A\u202e", "x".repeat(201)})
            fails("INVALID_CONTACT_NAME", () -> ContactsLogic.patch(Map.of("displayName", name), true));
        check(ContactsLogic.patch(Map.of("displayName", "x".repeat(200)), true).size() == 1, "200-char name accepted");
        fails("INVALID_ARGUMENT", () -> patch("{}", false));
        fails("INVALID_ARGUMENT", () -> patch("{\"contactId\":1}", false));
        for (String field : new String[]{"organization", "title", "note"}) {
            int max = field.equals("note") ? 2000 : 200;
            check(ContactsLogic.patch(Map.of(field, "x".repeat(max)), false).size() == 1, field + " boundary");
            fails("INVALID_ARGUMENT", () -> ContactsLogic.patch(Map.of(field, "x".repeat(max + 1)), false));
            fails("INVALID_ARGUMENT", () -> patch("{\"" + field + "\":null}", false));
            fails("INVALID_ARGUMENT", () -> ContactsLogic.patch(Map.of(field, 1), false));
        }
        check(patch("{\"note\":\"line 1\\nline 2\"}", false).get("note").equals("line 1\nline 2"), "Multiline notes");
        check(patch("{\"organization\":\"\"}", false).equals(Map.of("organization", "")), "Clearing one shared-row column preserves absent title");
        check(patch("{\"title\":\"Manager\"}", false).equals(Map.of("title", "Manager")), "Title update does not synthesize company");
        for (Object value : new Object[]{"true", 1, JSONObject.NULL})
            fails("INVALID_ARGUMENT", () -> ContactsStore.patch(new JSONObject().put("starred", value), false));
        check(patch("{\"starred\":false}", false).equals(Map.of("starred", false)), "Explicit false preserved");

        String[] phoneTypes = {"mobile", "home", "work", "main", "other"}; int[] phoneIds = {2, 1, 3, 12, 7};
        for (int i = 0; i < phoneTypes.length; i++) {
            check(ContactsLogic.phoneType(phoneTypes[i]) == phoneIds[i], "Phone input mapping");
            check(ContactsLogic.phoneTypeName(phoneIds[i]).equals(phoneTypes[i]), "Phone output mapping");
        }
        check(ContactsLogic.phoneType(" MOBILE ") == 2 && ContactsLogic.phoneTypeName(0).equals("other"), "Phone type normalization/custom fallback");
        check(ContactsLogic.phone(" +1 (202) 555-0123 ").equals("+12025550123"), "Dialable normalization");
        check(ContactsLogic.phone("1".repeat(32)).length() == 32, "Phone digit boundary");
        for (Object phone : new Object[]{"", "-1", "tel:123", "abc", "12+34", "*123#", "123;4", "123,4", "+", "1\n2", "123\u0000", "1".repeat(33), 123})
            fails("INVALID_PHONE_NUMBER", () -> ContactsLogic.phone(phone));
        for (Object type : new Object[]{"fax", 2, JSONObject.NULL}) fails("INVALID_PHONE_NUMBER", () -> ContactsLogic.phoneType(type));
        var phones = patch("{\"phones\":[{\"number\":\"123 456\"}]}", false);
        check(phones.get("phones").equals(List.of(new ContactsLogic.Phone("123456", 7))), "Default phone type");
        check(patch("{\"phones\":[],\"emails\":[]}", false).equals(Map.of("phones", List.of(), "emails", List.of())), "Explicit array clearing");
        for (String json : new String[]{"{\"phones\":null}", "{\"phones\":{}}", "{\"phones\":[123]}", "{\"phones\":[{}]}", "{\"phones\":[{\"number\":\"123\",\"type\":null}]}"})
            fails("INVALID_PHONE_NUMBER", () -> patch(json, false));
        for (int i = 0; i < 3; i++) {
            String type = new String[]{"home", "work", "other"}[i];
            check(ContactsLogic.emailType(type) == i + 1 && ContactsLogic.emailTypeName(i + 1).equals(type), "Email type roundtrip");
        }
        check(ContactsLogic.email(" Alice+tag@EXAMPLE.COM ").equals("Alice+tag@example.com"), "Preserve local part, normalize domain");
        for (Object address : new Object[]{"", "a@b", "a b@example.com", "a@@example.com", ".a@example.com", "a..b@example.com",
                "a.@example.com", "a@-example.com", "a@example-.com", "a@example..com", "a@example.com.", "a\n@example.com",
                "a".repeat(65) + "@example.com", "a@" + "x".repeat(64) + ".com", "x".repeat(321), 1})
            fails("INVALID_EMAIL", () -> ContactsLogic.email(address));
        for (Object type : new Object[]{"mobile", 1, JSONObject.NULL}) fails("INVALID_EMAIL", () -> ContactsLogic.emailType(type));
        check(patch("{\"emails\":[{\"address\":\"a@example.com\"}]}", false).get("emails").equals(List.of(new ContactsLogic.Email("a@example.com", 3))), "Default email type");
        for (String json : new String[]{"{\"emails\":null}", "{\"emails\":\"a@b.com\"}", "{\"emails\":[{}]}", "{\"emails\":[\"a@b.com\"]}"})
            fails("INVALID_EMAIL", () -> patch(json, false));
        for (String field : new String[]{"phones", "emails"}) {
            List<Object> entries = new ArrayList<>();
            for (int i = 0; i < 20; i++) entries.add(field.equals("phones") ? Map.of("number", "123") : Map.of("address", "a@example.com"));
            check(((List<?>) ContactsLogic.patch(Map.of(field, entries), false).get(field)).size() == 20, "20 " + field);
            entries.add(entries.get(0));
            fails(field.equals("phones") ? "INVALID_PHONE_NUMBER" : "INVALID_EMAIL", () -> ContactsLogic.patch(Map.of(field, entries), false));
        }

        var alice = contact(2, "Alice", false); var alice2 = contact(1, "ALICE", false); var bob = contact(3, "Bob", true);
        check(ContactsLogic.normalized("  ＡＬＩＣＥ  ").equals("alice"), "Unicode duplicate-name normalization");
        check(ContactsLogic.search(List.of(alice, contact(6, "ＡＬＩＣＥ", false)), "", 20, 0).duplicateNames().equals(List.of("alice")), "Unicode names disambiguated together");
        for (String query : new String[]{"ALICE", " alice ", "202 555", "(555)-0123", "ALICE@EXAMPLE", "example labs"})
            check(ContactsLogic.matches(alice, query), "Normalized search: " + query);
        for (String query : new String[]{"missing", "no match 0123", "+", "---", "Engineer", "Notes"})
            check(!ContactsLogic.matches(alice, query), "No false phone/title/note match: " + query);
        var page = ContactsLogic.search(List.of(alice, bob, alice2, contact(4, "", false), contact(5, null, false)), "", 1, 0);
        check(page.total() == 5 && page.items().get(0).contactId() == 3 && page.nextOffset() == 1, "Starred first and pagination total");
        check(page.duplicateNames().equals(List.of("alice")), "Duplicates across all matched pages, blank names excluded");
        check(page.ambiguous(alice) && page.ambiguous(alice2) && !page.ambiguous(bob), "Duplicate flags");
        page = ContactsLogic.search(List.of(alice, bob, alice2), "alice", 1, 0);
        // Bob's email also matches, so the starred record remains first.
        check(page.items().get(0).contactId() == 3 && page.total() == 3, "Search applies to email too");
        page = ContactsLogic.search(List.of(alice, bob, alice2), "", 50, 0);
        check(page.items().stream().map(ContactsLogic.Contact::contactId).toList().equals(List.of(3L, 1L, 2L)), "Stable case-insensitive name and ID tie break");
        check(page.nextOffset() == null, "Last page");
        check(ContactsLogic.search(List.of(alice), "", 20, Integer.MAX_VALUE).items().isEmpty(), "Large offset without overflow");
        check(ContactsLogic.search(List.of(alice), "missing", 20, 0).total() == 0, "Empty search");
        fails("INVALID_LIMIT", () -> ContactsLogic.search(List.of(alice), "", 51, 0));
        fails("INVALID_OFFSET", () -> ContactsLogic.search(List.of(alice), "", 20, -1));
        for (Object value : new Object[]{0, -1L, 1.5, "1", JSONObject.NULL}) fails("INVALID_CONTACT_ID", () -> ContactsStore.contactId(value));
        check(ContactsStore.contactId(Long.MAX_VALUE) == Long.MAX_VALUE, "64-bit IDs");
        JSONObject item = ContactsStore.item(alice, true);
        check(item.getInt("rawContactCount") == 2 && item.getString("note").equals("Notes"), "Full details");
        check(item.getJSONArray("phones").getJSONObject(0).getString("suffix").equals("0123"), "Phone suffix");
        check(!ContactsStore.item(alice, false).has("note") && !ContactsStore.item(alice, false).has("rawContactCount"), "Search omits full fields");
        ContactsStore.verify(alice, Map.of("title", "Engineer"), "CONTACT_UPDATE_NOT_VERIFIED");
        fails("CONTACT_UPDATE_NOT_VERIFIED", () -> ContactsStore.verify(alice, Map.of("title", "Manager"), "CONTACT_UPDATE_NOT_VERIFIED"));
        fails("CONTACT_CREATE_NOT_VERIFIED", () -> ContactsStore.verify(alice, Map.of("phones", List.of()), "CONTACT_CREATE_NOT_VERIFIED"));
        ContactsStore.verify(alice, Map.of("phones", alice.phones(), "emails", alice.emails()), "CONTACT_UPDATE_NOT_VERIFIED");
        for (int uid : new int[]{0, 1000, 2000, 10042}) NativeAppAccess.enforceTrustedCaller(null, uid, "CONTACTS_PERMISSION_DENIED");
        for (int uid : new int[]{-1, 10001, 11000}) fails("CONTACTS_PERMISSION_DENIED", () -> NativeAppAccess.enforceTrustedCaller(null, uid, "CONTACTS_PERMISSION_DENIED"));
        System.out.println("ContactsLogicTest: " + checks + " checks passed");
    }
}

package org.agentos.assistant;

import android.content.ContentProviderOperation;
import android.content.ContentProviderResult;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.Context;
import android.content.OperationApplicationException;
import android.database.Cursor;
import android.provider.ContactsContract;
import android.provider.ContactsContract.Contacts;
import android.provider.ContactsContract.Data;
import android.provider.ContactsContract.RawContacts;
import android.provider.ContactsContract.CommonDataKinds.Email;
import android.provider.ContactsContract.CommonDataKinds.Note;
import android.provider.ContactsContract.CommonDataKinds.Organization;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.provider.ContactsContract.CommonDataKinds.StructuredName;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/** The Contacts app's authoritative store. No private address book or sync-adapter impersonation. */
final class ContactsStore {
    private static final String DATA_ORDER = Data.IS_SUPER_PRIMARY + " DESC, " + Data.IS_PRIMARY + " DESC, " + Data._ID + " ASC";
    private record Raw(long id, long version, String accountType, String accountName, boolean readOnly) {}

    static JSONObject call(Context context, String method, JSONObject input) throws Exception {
        try {
            ContentResolver resolver = context.getContentResolver();
            return switch (method == null ? "" : method) {
                case "search" -> search(resolver, input);
                case "get" -> preview(resolver, contactId(input.opt("contactId")));
                case "create" -> create(resolver, patch(input, true));
                case "update" -> update(resolver, contactId(input.opt("contactId")), input.opt("expectedRevision"), patch(input, false));
                case "delete" -> delete(resolver, contactId(input.opt("contactId")), input.opt("expectedRevision"));
                default -> throw new IllegalArgumentException("CONTACTS_ACTION_UNSUPPORTED");
            };
        } catch (SecurityException denied) { throw new SecurityException("CONTACTS_PERMISSION_DENIED"); }
    }

    private static JSONObject search(ContentResolver resolver, JSONObject input) throws Exception {
        String query = input.has("query") ? ContactsLogic.text(input.opt("query"), 256, false, false, "INVALID_QUERY") : "";
        int limit = NativeAppAccess.parseLimit(input, 20, 50), offset = NativeAppAccess.parseOffset(input);
        ContactsLogic.Page page = ContactsLogic.search(read(resolver, null), query, limit, offset);
        JSONArray items = new JSONArray();
        for (ContactsLogic.Contact contact : page.items()) items.put(item(contact, false).put("ambiguousName", page.ambiguous(contact)));
        return new JSONObject().put("items", items).put("total", page.total()).put("limit", limit).put("offset", offset)
                .put("nextOffset", page.nextOffset() == null ? JSONObject.NULL : page.nextOffset())
                .put("duplicateNames", new JSONArray(page.duplicateNames()));
    }

    // Changing a favorite can leave RawContacts.VERSION unchanged. Track the aggregate as well.
    private record Selection(long updated, int starred, List<Raw> raws) {
        String revision(long id) {
            StringBuilder result = new StringBuilder().append(id).append('/').append(updated).append('/').append(starred);
            for (Raw raw : raws) result.append(':').append(raw.id()).append('@').append(raw.version());
            return result.toString();
        }
    }

    private static JSONObject preview(ContentResolver resolver, long id) throws Exception {
        // The display name and phone suffixes span queries. Reject a torn approval preview.
        String before = selected(resolver, id, null).revision(id);
        ContactsLogic.Contact contact = get(resolver, id);
        selected(resolver, id, before);
        return item(contact, true).put("revision", before);
    }

    private static Selection selected(ContentResolver resolver, long id, Object expected) {
        long updated;
        int starred;
        try (Cursor cursor = resolver.query(Contacts.CONTENT_URI,
                new String[]{Contacts.CONTACT_LAST_UPDATED_TIMESTAMP, Contacts.STARRED},
                Contacts._ID + "=?", new String[]{Long.toString(id)}, null)) {
            requireCursor(cursor);
            if (!cursor.moveToFirst()) {
                if (expected != null) throw new IllegalStateException("CONTACT_CHANGED");
                throw new IllegalArgumentException("CONTACT_NOT_FOUND");
            }
            updated = cursor.getLong(0);
            starred = cursor.getInt(1);
        }
        Selection selection = new Selection(updated, starred, raws(resolver, id));
        if (expected != null && !selection.revision(id).equals(expected)) throw new IllegalStateException("CONTACT_CHANGED");
        return selection;
    }

    private static ContactsLogic.Contact get(ContentResolver resolver, long id) {
        List<ContactsLogic.Contact> contacts = read(resolver, id);
        if (contacts.isEmpty()) throw new IllegalArgumentException("CONTACT_NOT_FOUND");
        return contacts.get(0);
    }

    /** Fixed table scans, not one resolver query per contact; get restricts every scan to its ID. */
    private static List<ContactsLogic.Contact> read(ContentResolver resolver, Long id) {
        Map<Long, Row> rows = new LinkedHashMap<>();
        String[] args = id == null ? null : new String[]{id.toString()};
        try (Cursor cursor = resolver.query(Contacts.CONTENT_URI, new String[]{Contacts._ID, Contacts.DISPLAY_NAME_PRIMARY, Contacts.STARRED},
                id == null ? null : Contacts._ID + "=?", args, Contacts._ID + " ASC")) {
            requireCursor(cursor);
            while (cursor.moveToNext()) rows.put(cursor.getLong(0), new Row(cursor.getLong(0), text(cursor, 1), cursor.getInt(2) != 0));
        }
        if (rows.isEmpty()) return List.of();
        String selection = id == null ? null : Data.CONTACT_ID + "=?";
        try (Cursor cursor = resolver.query(Phone.CONTENT_URI, new String[]{Phone.CONTACT_ID, Phone.NUMBER, Phone.TYPE}, selection, args, DATA_ORDER)) {
            requireCursor(cursor);
            while (cursor.moveToNext()) {
                Row row = rows.get(cursor.getLong(0));
                if (row != null) row.phones.add(new ContactsLogic.Phone(text(cursor, 1), cursor.getInt(2)));
            }
        }
        try (Cursor cursor = resolver.query(Email.CONTENT_URI, new String[]{Email.CONTACT_ID, Email.ADDRESS, Email.TYPE}, selection, args, DATA_ORDER)) {
            requireCursor(cursor);
            while (cursor.moveToNext()) {
                Row row = rows.get(cursor.getLong(0));
                if (row != null) row.emails.add(new ContactsLogic.Email(text(cursor, 1), cursor.getInt(2)));
            }
        }
        String dataSelection = Data.MIMETYPE + (id == null ? "=?" : " IN (?,?) AND " + selection);
        String[] dataArgs = id == null ? new String[]{Organization.CONTENT_ITEM_TYPE}
                : new String[]{Organization.CONTENT_ITEM_TYPE, Note.CONTENT_ITEM_TYPE, id.toString()};
        try (Cursor cursor = resolver.query(Data.CONTENT_URI, new String[]{Data.CONTACT_ID, Data.MIMETYPE, Data.DATA1, Data.DATA4}, dataSelection, dataArgs, DATA_ORDER)) {
            requireCursor(cursor);
            while (cursor.moveToNext()) {
                Row row = rows.get(cursor.getLong(0));
                if (row == null) continue;
                if (Organization.CONTENT_ITEM_TYPE.equals(cursor.getString(1)) && row.organization == null) {
                    row.organization = text(cursor, 2); row.title = text(cursor, 3);
                } else if (Note.CONTENT_ITEM_TYPE.equals(cursor.getString(1)) && row.note == null) row.note = text(cursor, 2);
            }
        }
        if (id != null) rows.get(id).rawCount = raws(resolver, id).size();
        return rows.values().stream().map(Row::contact).toList();
    }

    private static final class Row {
        final long id; final String name; final boolean starred;
        final List<ContactsLogic.Phone> phones = new ArrayList<>();
        final List<ContactsLogic.Email> emails = new ArrayList<>();
        String organization, title, note; int rawCount;
        Row(long id, String name, boolean starred) { this.id = id; this.name = name; this.starred = starred; }
        ContactsLogic.Contact contact() { return new ContactsLogic.Contact(id, name, starred, phones, emails, organization, title, note, rawCount); }
    }

    private static List<Raw> raws(ContentResolver resolver, long id) {
        List<Raw> rows = new ArrayList<>();
        try (Cursor cursor = resolver.query(RawContacts.CONTENT_URI,
                new String[]{RawContacts._ID, RawContacts.VERSION, RawContacts.ACCOUNT_TYPE, RawContacts.ACCOUNT_NAME},
                RawContacts.CONTACT_ID + "=? AND " + RawContacts.DELETED + "=0", new String[]{Long.toString(id)}, RawContacts._ID + " ASC")) {
            requireCursor(cursor);
            while (cursor.moveToNext()) rows.add(new Raw(cursor.getLong(0), cursor.getLong(1), text(cursor, 2), text(cursor, 3), false));
        }
        Map<Long, Boolean> flags = readOnlyFlags(resolver, RawContacts.CONTENT_URI, RawContacts._ID,
                RawContacts.RAW_CONTACT_IS_READ_ONLY, RawContacts.CONTACT_ID + "=?", new String[]{Long.toString(id)});
        return rows.stream().map(raw -> new Raw(raw.id(), raw.version(), raw.accountType(), raw.accountName(),
                Boolean.TRUE.equals(flags.get(raw.id())))).toList();
    }

    /** Android 17 rejects these sync-adapter-only columns for ordinary provider clients.
     * Unknown is not a writable guarantee: provider enforcement and readback remain authoritative. */
    private static Map<Long, Boolean> readOnlyFlags(ContentResolver resolver, android.net.Uri uri,
            String idColumn, String flagColumn, String selection, String[] args) {
        Map<Long, Boolean> flags = new HashMap<>();
        try (Cursor cursor = resolver.query(uri, new String[]{idColumn, flagColumn}, selection, args, null)) {
            requireCursor(cursor);
            while (cursor.moveToNext()) flags.put(cursor.getLong(0), cursor.getInt(1) != 0);
        } catch (IllegalArgumentException unsupportedColumn) {
            // Do not impersonate a sync adapter or make optional metadata a mandatory projection.
        }
        return flags;
    }

    private static void requireWritableData(ContentResolver resolver, long id, List<Raw> raws,
            List<String> mimes, boolean all) {
        Map<Long, Boolean> flags = readOnlyFlags(resolver, Data.CONTENT_URI, Data._ID, Data.IS_READ_ONLY,
                Data.CONTACT_ID + "=?", new String[]{Long.toString(id)});
        try (Cursor cursor = resolver.query(Data.CONTENT_URI, new String[]{Data._ID, Data.RAW_CONTACT_ID, Data.MIMETYPE},
                Data.CONTACT_ID + "=?", new String[]{Long.toString(id)}, null)) {
            requireCursor(cursor);
            while (cursor.moveToNext()) if (all || mimes.contains(cursor.getString(2))) {
                long rawId = cursor.getLong(1);
                if (Boolean.TRUE.equals(flags.get(cursor.getLong(0)))
                        || raws.stream().anyMatch(raw -> raw.id() == rawId && raw.readOnly()))
                    throw new IllegalArgumentException("CONTACT_NOT_WRITABLE");
            }
        }
    }

    private static JSONObject create(ContentResolver resolver, Map<String, Object> patch) throws Exception {
        ArrayList<ContentProviderOperation> ops = new ArrayList<>();
        // SUSPENDED creates a visible standalone aggregate; DISABLED would hide the raw contact.
        // Keep an intentionally new local person distinct from existing same-name contacts.
        ops.add(ContentProviderOperation.newInsert(RawContacts.CONTENT_URI).withValue(RawContacts.ACCOUNT_TYPE, null)
                .withValue(RawContacts.ACCOUNT_NAME, null).withValue(RawContacts.AGGREGATION_MODE, RawContacts.AGGREGATION_MODE_SUSPENDED)
                .withValue(RawContacts.STARRED, Boolean.TRUE.equals(patch.get("starred")) ? 1 : 0).build());
        insertFields(ops, null, patch);
        ContentProviderResult[] result = resolver.applyBatch(ContactsContract.AUTHORITY, ops);
        if (result.length == 0 || result[0].uri == null) throw new IllegalStateException("CONTACT_CREATE_NOT_VERIFIED");
        long id;
        try (Cursor cursor = resolver.query(result[0].uri, new String[]{RawContacts.CONTACT_ID}, null, null, null)) {
            requireCursor(cursor);
            if (!cursor.moveToFirst() || (id = cursor.getLong(0)) <= 0) throw new IllegalStateException("CONTACT_CREATE_NOT_VERIFIED");
        }
        ContactsLogic.Contact saved = get(resolver, id);
        verify(saved, patch, "CONTACT_CREATE_NOT_VERIFIED");
        JSONArray duplicates = new JSONArray();
        for (ContactsLogic.Contact contact : read(resolver, null))
            if (contact.contactId() != id && ContactsLogic.normalized(contact.displayName()).equals(ContactsLogic.normalized(saved.displayName())))
                duplicates.put(contact.contactId());
        return item(saved, true).put("possibleDuplicates", duplicates);
    }

    private static JSONObject update(ContentResolver resolver, long id, Object expected, Map<String, Object> patch) throws Exception {
        Selection approved = selected(resolver, id, expected);
        List<Raw> raws = approved.raws();
        get(resolver, id);
        if (raws.isEmpty()) throw new IllegalArgumentException("CONTACT_NOT_WRITABLE");
        Raw target = raws.stream().filter(raw -> !raw.readOnly()).sorted(java.util.Comparator.comparing(
                raw -> !raw.accountType().isEmpty() || !raw.accountName().isEmpty())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("CONTACT_NOT_WRITABLE"));
        if (patch.containsKey("starred") && raws.stream().anyMatch(Raw::readOnly))
            throw new IllegalArgumentException("CONTACT_NOT_WRITABLE");
        List<String> mimes = new ArrayList<>();
        for (String field : patch.keySet()) if (!field.equals("starred")) {
            String mime = mime(field); if (!mimes.contains(mime)) mimes.add(mime);
        }
        requireWritableData(resolver, id, raws, mimes, false);
        boolean hasOrganization = false;
        try (Cursor cursor = resolver.query(Data.CONTENT_URI, new String[]{Data.MIMETYPE},
                Data.CONTACT_ID + "=? AND " + Data.MIMETYPE + "=?",
                new String[]{Long.toString(id), Organization.CONTENT_ITEM_TYPE}, null)) {
            requireCursor(cursor);
            hasOrganization = cursor.moveToFirst();
        }
        ArrayList<ContentProviderOperation> ops = assertions(id, approved);
        for (String mime : mimes) {
            String selection = Data.CONTACT_ID + "=? AND " + Data.MIMETYPE + "=?";
            String[] args = {Long.toString(id), mime};
            if (mime.equals(Organization.CONTENT_ITEM_TYPE)) {
                // Organization and title share a data row: change columns, never replace the sibling.
                if (hasOrganization) {
                    ContentProviderOperation.Builder op = ContentProviderOperation.newUpdate(Data.CONTENT_URI).withSelection(selection, args);
                    if (patch.containsKey("organization")) op.withValue(Organization.COMPANY, patch.get("organization"));
                    if (patch.containsKey("title")) op.withValue(Organization.TITLE, patch.get("title"));
                    ops.add(op.build());
                }
            } else ops.add(ContentProviderOperation.newDelete(Data.CONTENT_URI).withSelection(selection, args).build());
        }
        Map<String, Object> inserts = new LinkedHashMap<>(patch);
        if (hasOrganization) { inserts.remove("organization"); inserts.remove("title"); }
        insertFields(ops, target.id(), inserts);
        if (patch.containsKey("starred")) for (Raw raw : raws)
            ops.add(ContentProviderOperation.newUpdate(ContentUris.withAppendedId(RawContacts.CONTENT_URI, raw.id()))
                    .withValue(RawContacts.STARRED, Boolean.TRUE.equals(patch.get("starred")) ? 1 : 0).withExpectedCount(1).build());
        applyChecked(resolver, id, approved, ops);
        ContactsLogic.Contact saved = get(resolver, id);
        verify(saved, patch, "CONTACT_UPDATE_NOT_VERIFIED");
        return item(saved, true);
    }

    private static JSONObject delete(ContentResolver resolver, long id, Object expected) throws Exception {
        Selection approved = selected(resolver, id, expected);
        List<Raw> raws = approved.raws();
        ContactsLogic.Contact existing = get(resolver, id);
        if (raws.isEmpty() || raws.stream().anyMatch(Raw::readOnly)) throw new IllegalArgumentException("CONTACT_NOT_WRITABLE");
        requireWritableData(resolver, id, raws, List.of(), true);
        ArrayList<ContentProviderOperation> ops = assertions(id, approved);
        for (Raw raw : raws) ops.add(ContentProviderOperation.newDelete(ContentUris.withAppendedId(RawContacts.CONTENT_URI, raw.id()))
                .withExpectedCount(1).build());
        applyChecked(resolver, id, approved, ops);
        if (!read(resolver, id).isEmpty()) throw new IllegalStateException("CONTACT_DELETE_NOT_VERIFIED");
        return new JSONObject().put("deleted", true).put("contactId", id).put("displayName", existing.displayName());
    }

    private static ArrayList<ContentProviderOperation> assertions(long id, Selection approved) {
        List<Raw> raws = approved.raws();
        ArrayList<ContentProviderOperation> ops = new ArrayList<>();
        String members = RawContacts.CONTACT_ID + "=? AND " + RawContacts.DELETED + "=0";
        // Count first so a newly linked raw cannot be included by an aggregate-wide Data update.
        ops.add(ContentProviderOperation.newAssertQuery(RawContacts.CONTENT_URI)
                .withSelection(members, new String[]{Long.toString(id)}).withExpectedCount(raws.size()).build());
        for (Raw raw : raws) ops.add(ContentProviderOperation.newAssertQuery(RawContacts.CONTENT_URI)
                .withSelection(members + " AND " + RawContacts._ID + "=?", new String[]{Long.toString(id), Long.toString(raw.id())})
                .withValue(RawContacts.VERSION, raw.version()).withExpectedCount(1).build());
        ops.add(ContentProviderOperation.newAssertQuery(Contacts.CONTENT_URI)
                .withSelection(Contacts._ID + "=?", new String[]{Long.toString(id)})
                .withValue(Contacts.CONTACT_LAST_UPDATED_TIMESTAMP, approved.updated())
                .withValue(Contacts.STARRED, approved.starred()).withExpectedCount(1).build());
        return ops;
    }

    private static void applyChecked(ContentResolver resolver, long id, Selection approved,
            ArrayList<ContentProviderOperation> ops) throws Exception {
        try { resolver.applyBatch(ContactsContract.AUTHORITY, ops); }
        catch (OperationApplicationException failed) {
            // Distinguish a failed revision assertion from an unrelated provider failure.
            selected(resolver, id, approved.revision(id));
            throw failed;
        }
    }

    private static ContentProviderOperation.Builder insert(Long rawId, String mime) {
        ContentProviderOperation.Builder op = ContentProviderOperation.newInsert(Data.CONTENT_URI).withValue(Data.MIMETYPE, mime);
        return rawId == null ? op.withValueBackReference(Data.RAW_CONTACT_ID, 0) : op.withValue(Data.RAW_CONTACT_ID, rawId);
    }

    @SuppressWarnings("unchecked")
    private static void insertFields(ArrayList<ContentProviderOperation> ops, Long raw, Map<String, Object> patch) {
        if (patch.containsKey("displayName")) ops.add(insert(raw, StructuredName.CONTENT_ITEM_TYPE)
                .withValue(StructuredName.DISPLAY_NAME, patch.get("displayName")).withValue(Data.IS_SUPER_PRIMARY, 1).build());
        if (patch.containsKey("phones")) for (ContactsLogic.Phone phone : (List<ContactsLogic.Phone>) patch.get("phones"))
            ops.add(insert(raw, Phone.CONTENT_ITEM_TYPE).withValue(Phone.NUMBER, phone.number()).withValue(Phone.TYPE, phone.type()).build());
        if (patch.containsKey("emails")) for (ContactsLogic.Email email : (List<ContactsLogic.Email>) patch.get("emails"))
            ops.add(insert(raw, Email.CONTENT_ITEM_TYPE).withValue(Email.ADDRESS, email.address()).withValue(Email.TYPE, email.type()).build());
        if (patch.containsKey("organization") || patch.containsKey("title")) ops.add(insert(raw, Organization.CONTENT_ITEM_TYPE)
                .withValue(Organization.COMPANY, patch.getOrDefault("organization", "")).withValue(Organization.TITLE, patch.getOrDefault("title", ""))
                .withValue(Organization.TYPE, Organization.TYPE_WORK).build());
        if (patch.containsKey("note")) ops.add(insert(raw, Note.CONTENT_ITEM_TYPE).withValue(Note.NOTE, patch.get("note")).build());
    }

    private static String mime(String field) {
        return switch (field) {
            case "displayName" -> StructuredName.CONTENT_ITEM_TYPE; case "phones" -> Phone.CONTENT_ITEM_TYPE;
            case "emails" -> Email.CONTENT_ITEM_TYPE; case "organization", "title" -> Organization.CONTENT_ITEM_TYPE;
            case "note" -> Note.CONTENT_ITEM_TYPE; default -> throw new IllegalArgumentException("INVALID_ARGUMENT");
        };
    }

    static void verify(ContactsLogic.Contact saved, Map<String, Object> patch, String code) {
        Map<String, Object> actual = Map.of("displayName", saved.displayName(), "phones", saved.phones(), "emails", saved.emails(),
                "organization", saved.organization(), "title", saved.title(), "note", saved.note(), "starred", saved.starred());
        for (String field : patch.keySet()) {
            Object expected = patch.get(field), value = actual.get(field);
            boolean equal = expected instanceof List<?> list && value instanceof List<?> read
                    ? counts(list).equals(counts(read)) : expected.equals(value);
            if (!equal) throw new IllegalStateException(code);
        }
    }

    private static Map<Object, Integer> counts(List<?> values) {
        Map<Object, Integer> counts = new HashMap<>(); for (Object value : values) counts.merge(value, 1, Integer::sum); return counts;
    }

    static JSONObject item(ContactsLogic.Contact contact, boolean full) throws Exception {
        JSONArray phones = new JSONArray(), emails = new JSONArray();
        for (ContactsLogic.Phone phone : contact.phones()) phones.put(new JSONObject().put("type", ContactsLogic.phoneTypeName(phone.type()))
                .put("number", phone.number()).put("suffix", NativeAppAccess.phoneSuffix(phone.number())));
        for (ContactsLogic.Email email : contact.emails()) emails.put(new JSONObject().put("type", ContactsLogic.emailTypeName(email.type())).put("address", email.address()));
        JSONObject item = new JSONObject().put("contactId", contact.contactId()).put("displayName", contact.displayName()).put("starred", contact.starred())
                .put("phones", phones).put("emails", emails).put("organization", contact.organization()).put("title", contact.title());
        if (full) item.put("note", contact.note()).put("rawContactCount", contact.rawContactCount());
        return item;
    }

    static long contactId(Object value) {
        long id = NativeAppAccess.integer(value, "INVALID_CONTACT_ID");
        if (id <= 0) throw new IllegalArgumentException("INVALID_CONTACT_ID");
        return id;
    }

    static Map<String, Object> patch(JSONObject input, boolean create) throws Exception {
        Map<String, Object> values = new LinkedHashMap<>();
        for (String field : ContactsLogic.FIELDS) if (input.has(field)) values.put(field, javaValue(input.get(field)));
        return ContactsLogic.patch(values, create);
    }

    private static Object javaValue(Object value) throws Exception {
        if (value instanceof JSONArray array) {
            List<Object> list = new ArrayList<>(); for (int i = 0; i < array.length(); i++) list.add(javaValue(array.get(i))); return list;
        }
        if (value instanceof JSONObject object) {
            Map<String, Object> map = new HashMap<>();
            var keys = object.keys(); while (keys.hasNext()) { String key = keys.next(); map.put(key, javaValue(object.get(key))); }
            return map;
        }
        return value;
    }

    private static String text(Cursor cursor, int column) { String value = cursor.getString(column); return value == null ? "" : value; }
    private static void requireCursor(Cursor cursor) { if (cursor == null) throw new IllegalStateException("CONTACTS_PROVIDER_UNAVAILABLE"); }
    private ContactsStore() {}
}

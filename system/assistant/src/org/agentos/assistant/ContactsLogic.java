package org.agentos.assistant;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Contact validation, search and pagination, independent of Android and JSON. */
final class ContactsLogic {
    static final List<String> FIELDS = List.of("displayName", "phones", "emails", "organization", "title", "note", "starred");
    static final Comparator<Contact> ORDER = Comparator.comparing(Contact::starred).reversed()
            .thenComparing(Contact::displayName, String.CASE_INSENSITIVE_ORDER).thenComparingLong(Contact::contactId);

    record Phone(String number, int type) {}
    record Email(String address, int type) {}
    record Contact(long contactId, String displayName, boolean starred, List<Phone> phones,
                   List<Email> emails, String organization, String title, String note, int rawContactCount) {
        Contact {
            displayName = empty(displayName); organization = empty(organization);
            title = empty(title); note = empty(note);
            phones = List.copyOf(phones); emails = List.copyOf(emails);
        }
    }
    record Page(List<Contact> items, int total, Integer nextOffset, List<String> duplicateNames) {
        boolean ambiguous(Contact contact) { return duplicateNames.contains(normalized(contact.displayName())); }
    }

    /** Only supplied keys survive, so an update cannot erase omitted fields. */
    static Map<String, Object> patch(Map<String, ?> input, boolean create) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (create || input.containsKey("displayName"))
            result.put("displayName", text(input.get("displayName"), 200, true, false, "INVALID_CONTACT_NAME"));
        if (input.containsKey("phones")) {
            List<Phone> phones = new ArrayList<>();
            for (Object value : entries(input.get("phones"), "INVALID_PHONE_NUMBER")) {
                if (!(value instanceof Map<?, ?> row)) throw new IllegalArgumentException("INVALID_PHONE_NUMBER");
                phones.add(new Phone(phone(row.get("number")), phoneType(row.containsKey("type") ? row.get("type") : "other")));
            }
            result.put("phones", List.copyOf(phones));
        }
        if (input.containsKey("emails")) {
            List<Email> emails = new ArrayList<>();
            for (Object value : entries(input.get("emails"), "INVALID_EMAIL")) {
                if (!(value instanceof Map<?, ?> row)) throw new IllegalArgumentException("INVALID_EMAIL");
                emails.add(new Email(email(row.get("address")), emailType(row.containsKey("type") ? row.get("type") : "other")));
            }
            result.put("emails", List.copyOf(emails));
        }
        for (String key : List.of("organization", "title", "note"))
            if (input.containsKey(key)) result.put(key, text(input.get(key), key.equals("note") ? 2000 : 200,
                    false, key.equals("note"), "INVALID_ARGUMENT"));
        if (input.containsKey("starred")) {
            if (!(input.get("starred") instanceof Boolean)) throw new IllegalArgumentException("INVALID_ARGUMENT");
            result.put("starred", input.get("starred"));
        }
        if (result.isEmpty()) throw new IllegalArgumentException("INVALID_ARGUMENT");
        return Map.copyOf(result);
    }

    private static List<?> entries(Object value, String code) {
        if (!(value instanceof List<?> list) || list.size() > 20) throw new IllegalArgumentException(code);
        return list;
    }

    static String text(Object value, int max, boolean required, boolean multiline, String code) {
        if (!(value instanceof String raw) || raw.codePoints().anyMatch(c ->
                (Character.isISOControl(c) && !(multiline && (c == '\n' || c == '\r' || c == '\t')))
                        || Character.getType(c) == Character.FORMAT)) throw new IllegalArgumentException(code);
        String result = raw.strip();
        if (result.length() > max || required && result.isEmpty()) throw new IllegalArgumentException(code);
        return result;
    }

    static String phone(Object value) {
        String raw = text(value, 128, true, false, "INVALID_PHONE_NUMBER");
        if (raw.startsWith("-") || !raw.matches("[+0-9 ().-]+")) throw new IllegalArgumentException("INVALID_PHONE_NUMBER");
        String number = raw.replaceAll("[ ().-]", "");
        if (!number.matches("\\+?[0-9]{1,32}")) throw new IllegalArgumentException("INVALID_PHONE_NUMBER");
        return number;
    }

    static String email(Object value) {
        String address = text(value, 320, true, false, "INVALID_EMAIL");
        int at = address.indexOf('@');
        if (at < 1 || at > 64 || at != address.lastIndexOf('@')) throw new IllegalArgumentException("INVALID_EMAIL");
        String local = address.substring(0, at), domain = address.substring(at + 1);
        if (!local.matches("[A-Za-z0-9!#$%&'*+/=?^_`{|}~.-]+") || local.startsWith(".")
                || local.endsWith(".") || local.contains("..") || domain.length() > 253 || !domain.contains("."))
            throw new IllegalArgumentException("INVALID_EMAIL");
        for (String label : domain.split("\\.", -1))
            if (!label.matches("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?")) throw new IllegalArgumentException("INVALID_EMAIL");
        return local + "@" + domain.toLowerCase(Locale.ROOT);
    }

    static int phoneType(Object value) {
        if (!(value instanceof String type)) throw new IllegalArgumentException("INVALID_PHONE_NUMBER");
        return switch (type.strip().toLowerCase(Locale.ROOT)) {
            case "mobile" -> 2; case "home" -> 1; case "work" -> 3; case "main" -> 12; case "other" -> 7;
            default -> throw new IllegalArgumentException("INVALID_PHONE_NUMBER");
        };
    }

    static String phoneTypeName(int type) {
        return switch (type) { case 2 -> "mobile"; case 1 -> "home"; case 3 -> "work"; case 12 -> "main"; default -> "other"; };
    }

    static int emailType(Object value) {
        if (!(value instanceof String type)) throw new IllegalArgumentException("INVALID_EMAIL");
        return switch (type.strip().toLowerCase(Locale.ROOT)) {
            case "home" -> 1; case "work" -> 2; case "other" -> 3;
            default -> throw new IllegalArgumentException("INVALID_EMAIL");
        };
    }

    static String emailTypeName(int type) {
        return switch (type) { case 1 -> "home"; case 2 -> "work"; default -> "other"; };
    }

    static String normalized(String value) {
        return Normalizer.normalize(empty(value), Normalizer.Form.NFKC).strip()
                .replaceAll("[\\s\\p{Z}]+", " ").toLowerCase(Locale.ROOT);
    }

    static boolean matches(Contact contact, String query) {
        String needle = normalized(query);
        if (needle.isEmpty() || normalized(contact.displayName()).contains(needle)
                || normalized(contact.organization()).contains(needle)) return true;
        for (Email email : contact.emails()) if (normalized(email.address()).contains(needle)) return true;
        String digits = needle.replaceAll("[^0-9]", "");
        if (!digits.isEmpty() && needle.matches("[+0-9 ().-]+"))
            for (Phone phone : contact.phones()) if (phone.number().replaceAll("[^0-9]", "").contains(digits)) return true;
        return false;
    }

    static Page search(List<Contact> contacts, String query, int limit, int offset) {
        if (limit < 1 || limit > 50) throw new IllegalArgumentException("INVALID_LIMIT");
        if (offset < 0) throw new IllegalArgumentException("INVALID_OFFSET");
        List<Contact> matched = contacts.stream().filter(contact -> matches(contact, query)).sorted(ORDER).toList();
        Map<String, Integer> names = new LinkedHashMap<>();
        for (Contact contact : matched) {
            String name = normalized(contact.displayName());
            if (!name.isEmpty()) names.merge(name, 1, Integer::sum);
        }
        List<String> duplicates = names.entrySet().stream().filter(entry -> entry.getValue() > 1).map(Map.Entry::getKey).toList();
        int end = (int) Math.min(matched.size(), (long) offset + limit);
        return new Page(List.copyOf(matched.subList(Math.min(offset, matched.size()), end)), matched.size(),
                end < matched.size() ? end : null, duplicates);
    }

    private static String empty(String value) { return value == null ? "" : value; }
    private ContactsLogic() {}
}

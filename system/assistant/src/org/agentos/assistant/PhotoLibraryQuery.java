package org.agentos.assistant;

import java.util.ArrayList;
import java.util.Map;
import java.util.Set;

/** Fixed, parameterized read scope. No caller SQL, filesystem paths or arbitrary content URIs. */
final class PhotoLibraryQuery {
    static final String[] COLUMNS = {"_id", "_display_name", "datetaken", "relative_path",
            "mime_type", "_size", "bucket_display_name", "width", "height"};
    static final long MAX_BYTES = 64L * 1024 * 1024;
    final String selection;
    final String[] arguments;
    final int limit;

    PhotoLibraryQuery(String id, Map<String, String> params) {
        if (!Set.of("album", "name", "from", "before", "afterId", "limit").containsAll(params.keySet()))
            throw new IllegalArgumentException("PHOTO_INVALID_FILTER");
        limit = (int) number(params.getOrDefault("limit", "50"), 1, 100);
        StringBuilder sql = new StringBuilder("is_pending = 0 AND is_trashed = 0 AND mime_type LIKE 'image/%'");
        ArrayList<String> values = new ArrayList<>();
        if (id != null) add(sql, values, "_id = ?", Long.toString(number(id, 1, Long.MAX_VALUE)));
        for (String key : new String[]{"album", "name"}) {
            if (!params.containsKey(key)) continue;
            String value = params.get(key);
            if (value == null || value.isEmpty() || value.length() > 255 || value.indexOf('\0') >= 0)
                throw new IllegalArgumentException("PHOTO_INVALID_FILTER");
            add(sql, values, (key.equals("album") ? "bucket_display_name" : "_display_name") + " = ?", value);
        }
        long from = number(params.getOrDefault("from", "0"), 0, Long.MAX_VALUE);
        long before = number(params.getOrDefault("before", Long.toString(Long.MAX_VALUE)), 1, Long.MAX_VALUE);
        if (from >= before) throw new IllegalArgumentException("PHOTO_INVALID_TIME_RANGE");
        if (params.containsKey("from")) add(sql, values, "datetaken >= ?", Long.toString(from));
        if (params.containsKey("before")) add(sql, values, "datetaken < ?", Long.toString(before));
        if (params.containsKey("afterId")) add(sql, values, "_id > ?",
                Long.toString(number(params.get("afterId"), 0, Long.MAX_VALUE)));
        selection = sql.toString();
        arguments = values.toArray(new String[0]);
    }

    private static long number(String value, long min, long max) {
        if (value == null || !value.matches("[0-9]{1,19}")) throw new IllegalArgumentException("PHOTO_INVALID_NUMBER");
        long number;
        try {
            number = Long.parseLong(value);
        } catch (NumberFormatException overflow) {
            throw new IllegalArgumentException("PHOTO_INVALID_NUMBER");
        }
        if (number < min || number > max) throw new IllegalArgumentException("PHOTO_INVALID_NUMBER");
        return number;
    }

    private static void add(StringBuilder sql, ArrayList<String> args, String clause, String value) {
        sql.append(" AND ").append(clause); args.add(value);
    }
}

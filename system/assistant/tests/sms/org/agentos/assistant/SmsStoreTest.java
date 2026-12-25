package org.agentos.assistant;

import android.database.Cursor;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;

/** Exercise the real provider paging path with a narrow cursor double and a large mailbox. */
public final class SmsStoreTest {
    private static int checks;
    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    private record Row(long id, long thread, String address, long date, String body, int type, int read) {
        Object field(String key) {
            return switch (key) {
                case "_id" -> id; case "thread_id" -> thread; case "date" -> date;
                case "address" -> address; case "body" -> body; case "type" -> type; case "read" -> read;
                default -> throw new AssertionError(key);
            };
        }
    }

    private static final class Mailbox implements SmsStore.Source {
        private final List<Row> data = new ArrayList<>();
        int resolved, bodies, opened, closed, moved, maxBatch;
        Mailbox() {
            for (int i = 1; i <= 2048; i++) {
                String body = i == 1 ? "Your verification code is 739482"
                        : i == 333 || i == 999 ? "meeting tomorrow" : "other";
                data.add(new Row(i, ((i - 1) % 32) + 1, "+1555" + (10000 + i), 10000 - i, body, 1, i % 3 == 0 ? 0 : 1));
            }
        }

        @Override public String contactName(String address) {
            resolved++;
            return address.endsWith("10001") ? "Alice" : null;
        }

        @Override public Cursor query(String[] columns, String selection, String[] args, String order) {
            opened++;
            boolean full = List.of(columns).contains("body");
            boolean unread = selection != null && selection.contains("read=0");
            List<Row> rows = new ArrayList<>();
            if (full) {
                maxBatch = Math.max(maxBatch, args.length);
                check(selection.contains("_id IN (") && args.length <= 128, "Body query has a bounded ID batch");
                for (String id : args) {
                    Row row = data.get(Integer.parseInt(id) - 1);
                    if (!unread || row.read == 0) rows.add(row);
                }
                java.util.Collections.reverse(rows); // The ID cursor defines order, not the secondary read.
            } else {
                check(order.equals("date DESC, _id DESC"), "Stable ordering");
                check(columns.length == 1 || columns.length == 4, "Only ID or thread metadata for the index");
                for (Row row : data) if (!unread || row.read == 0) rows.add(row);
            }
            int[] at = {-1};
            return (Cursor) Proxy.newProxyInstance(Cursor.class.getClassLoader(), new Class<?>[]{Cursor.class},
                    (proxy, method, args2) -> switch (method.getName()) {
                        case "getCount" -> rows.size();
                        case "moveToPosition" -> { at[0] = (int) args2[0]; yield at[0] < rows.size(); }
                        case "moveToNext" -> { moved++; yield ++at[0] < rows.size(); }
                        case "getLong", "getInt", "getString" -> {
                            String column = columns[(int) args2[0]];
                            if (column.equals("body")) bodies++;
                            yield rows.get(at[0]).field(column);
                        }
                        case "close" -> { closed++; yield null; }
                        default -> throw new AssertionError(method.getName());
                    });
        }

        JSONObject page(String method, JSONObject input) throws Exception {
            bodies = resolved = moved = 0;
            JSONObject result = SmsStore.list(this, input, method);
            check(opened == closed, "Every cursor closes");
            return result;
        }
    }

    public static void main(String[] args) throws Exception {
        Mailbox box = new Mailbox();
        JSONObject first = box.page("list", new JSONObject().put("limit", 2));
        check(first.getInt("total") == 2048 && first.getInt("nextOffset") == 2, "First page has accurate count");
        check(first.getJSONArray("items").getJSONObject(0).getBoolean("otpRedacted") && !first.toString().contains("739482"), "List still redacts OTPs");
        check(box.bodies == 2 && box.resolved == 2 && box.moved <= 4, "Only page bodies and names are touched");
        JSONObject next = box.page("list", new JSONObject().put("limit", 2).put("offset", 511));
        check(next.getJSONArray("items").getJSONObject(0).getInt("messageId") == 512 && box.bodies == 2 && box.resolved == 2,
                "Skip by cursor position without reading earlier bodies");
        JSONObject unread = box.page("list", new JSONObject().put("unreadOnly", true).put("limit", 1));
        check(unread.getInt("total") == 682 && unread.getJSONArray("items").getJSONObject(0).getInt("messageId") == 3
                && box.bodies == 1, "Unread filter pushed down");
        JSONObject threads = box.page("threads", new JSONObject().put("limit", 2));
        JSONObject thread = threads.getJSONArray("items").getJSONObject(0);
        check(threads.getInt("total") == 32 && thread.getInt("messageCount") == 64 && thread.getInt("unreadCount") == 21,
                "Thread totals span the entire history");
        check(box.bodies == 2 && box.resolved == 2 && thread.getBoolean("latestOtpRedacted"),
                "Only page snippets loaded and resolved");
        JSONObject hits = box.page("search", new JSONObject().put("query", "MEETING").put("limit", 1).put("offset", 1));
        check(hits.getInt("total") == 2 && hits.getJSONArray("items").getJSONObject(0).getInt("messageId") == 999
                && hits.isNull("nextOffset") && box.maxBatch == 128, "Search crosses several cursor batches");
        JSONObject matching = box.page("threads", new JSONObject().put("query", "meeting").put("unreadOnly", true));
        check(matching.getInt("total") == 2 && matching.getJSONArray("items").getJSONObject(0).getString("latestSnippet").equals("other"),
                "Older matches keep actual latest message and whole-thread counts");
        check(box.page("search", new JSONObject().put("query", "739482")).getInt("total") == 0, "OTP digits are not searchable");
        JSONObject contact = box.page("search", new JSONObject().put("query", "Alice"));
        check(contact.getInt("total") == 1 && contact.getJSONArray("items").getJSONObject(0).getBoolean("otpRedacted"),
                "Contact-only matches preserve redaction");
        System.out.println("SmsStoreTest: " + checks + " checks passed");
    }
}

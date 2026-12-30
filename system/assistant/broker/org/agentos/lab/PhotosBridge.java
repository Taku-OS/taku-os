package org.agentos.lab;

import java.io.IOException;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** Local library operations; trash and save always require a native approval card. */
final class PhotosBridge {
    private static final Set<String> READS = Set.of("list", "get", "albums");
    private static final Map<String, String> METHODS = Map.of("list", "media/list", "get", "media/get",
            "albums", "albums/list", "favorite", "media/favorite", "trash", "media/trash",
            "restore", "media/restore", "save", "media/save", "create_album", "albums/create", "move", "media/move");

    static boolean observation(JSONObject args) { return args != null && READS.contains(args.optString("action")); }
    static boolean requiresApproval(JSONObject args) {
        return args != null && Set.of("trash", "save").contains(args.optString("action"));
    }

    static String approvalReason(JSONObject args) {
        return switch (args == null ? "" : args.optString("action")) {
            case "trash" -> "Allow moving this media item to the system Trash for 30 days?";
            case "save" -> "Allow saving this image to the phone photo library?";
            case "favorite" -> "Allow changing this media item's favorite status?";
            case "create_album" -> "Allow creating this shared photo album directory?";
            case "move" -> "Allow moving this media item to the displayed album?";
            case "restore" -> "Allow restoring this media item from the system Trash?";
            default -> "Allow this photo library operation?";
        };
    }

    record Approval(JSONObject arguments, JSONArray details) {}

    static Approval prepareApproval(JSONObject input) throws Exception {
        JSONObject args = new JSONObject(input.toString()); args.remove("expectedMedia");
        String action = args.optString("action");
        if (action.equals("create_album")) {
            String album = album(args), root = root(args, null);
            args.put("album", album).put("root", root);
            return new Approval(args, details("Create album: ", new JSONObject().put("album", album).put("relativePath", root + "/" + album + "/")));
        }
        if (action.equals("move")) {
            Object id = args.opt("mediaId");
            if (!(id instanceof Integer || id instanceof Long) || ((Number) id).longValue() <= 0) throw new IOException("INVALID_MEDIA_ID");
            JSONObject query = new JSONObject().put("mediaId", id).put("includeTrashed", false);
            if (args.has("mediaType")) query.put("mediaType", args.get("mediaType"));
            JSONObject current = callProvider("media/get", query);
            String type = current.getString("mediaType"), album = album(args), root = root(args, type);
            if (current.optBoolean("isTrashed", false)) throw new IOException("PHOTO_NOT_FOUND");
            String expected = current.getString("revision");
            if (current.getLong("mediaId") != ((Number) id).longValue() || expected.isBlank())
                throw new IOException("PHOTO_CHANGED_SINCE_APPROVAL");
            args.put("mediaType", type).put("album", album).put("root", root).put("expectedMedia", expected);
            JSONObject shown = new JSONObject();
            for (String field : new String[]{"mediaId", "mediaType", "displayName", "relativePath", "sizeBytes", "mimeType"}) shown.put(field, current.get(field));
            shown.put("targetAlbum", album).put("targetRelativePath", root + "/" + album + "/");
            return new Approval(args, details("Move media: ", shown));
        }
        return new Approval(args, legacyDetails(args));
    }

    private static String album(JSONObject args) throws IOException {
        if (!(args.opt("album") instanceof String value) || value.length() < 1 || value.length() > 64
                || value.isBlank() || !value.matches("[A-Za-z0-9 \\-_\\p{IsHan}]+")) throw new IOException("INVALID_ALBUM");
        return value.trim();
    }

    private static String root(JSONObject args, String type) throws IOException {
        String fallback = "video".equals(type) ? "Movies" : "Pictures";
        Object value = args.has("root") ? args.opt("root") : fallback;
        if (!(value instanceof String root) || !Set.of("Pictures", "Movies", "DCIM").contains(root)
                || "image".equals(type) && root.equals("Movies") || "video".equals(type) && root.equals("Pictures"))
            throw new IOException("INVALID_ALBUM_ROOT");
        return root;
    }

    static JSONArray approvalDetails(JSONObject args) throws Exception { return prepareApproval(args).details(); }

    private static JSONArray legacyDetails(JSONObject args) throws Exception {
        String action = args.optString("action");
        if (action.equals("save")) {
            Object path = args.opt("sourcePath"), album = args.has("album") ? args.opt("album") : "Taku";
            if (!(path instanceof String source) || source.isBlank() || source.length() > 4096 || source.indexOf('\0') >= 0)
                throw new IOException("PHOTO_INVALID_SOURCE");
            if (!(album instanceof String folder) || folder.isBlank() || folder.length() > 64)
                throw new IOException("INVALID_ALBUM");
            JSONObject proposed = new JSONObject().put("sourcePath", source).put("album", folder.trim());
            if (args.has("displayName")) proposed.put("displayName", args.get("displayName"));
            return details("Save image: ", proposed);
        }
        if (!Set.of("trash", "restore", "favorite").contains(action)) throw new IOException("PHOTO_ACTION_UNSUPPORTED");
        Object id = args.opt("mediaId");
        if (!(id instanceof Integer || id instanceof Long) || ((Number) id).longValue() <= 0)
            throw new IOException("INVALID_MEDIA_ID");
        JSONObject query = new JSONObject().put("mediaId", id).put("includeTrashed", !action.equals("favorite"));
        if (args.has("mediaType")) query.put("mediaType", args.get("mediaType"));
        JSONObject current;
        try { current = callProvider("media/get", query); }
        catch (IOException failure) { throw failure; }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); throw new IOException("PHOTO_SOURCE_UNAVAILABLE", interrupted);
        } catch (Exception unavailable) { throw new IOException("PHOTO_SOURCE_UNAVAILABLE", unavailable); }
        JSONObject shown = new JSONObject();
        for (String key : new String[]{"mediaId", "mediaType", "displayName", "album", "relativePath", "mimeType", "sizeBytes"})
            shown.put(key, current.get(key));
        if (action.equals("favorite")) {
            if (!(args.opt("favorite") instanceof Boolean)) throw new IOException("INVALID_ARGUMENT");
            shown.put("favorite", args.get("favorite"));
        }
        return details(action + ": ", shown);
    }

    private static JSONArray details(String prefix, JSONObject value) throws IOException {
        // JSON escapes newlines; escape bidi/format controls too, without truncating filenames.
        StringBuilder escaped = new StringBuilder(prefix);
        String json = value.toString();
        for (int i = 0; i < json.length(); i++) {
            char c = json.charAt(i);
            if (Character.getType(c) == Character.FORMAT) escaped.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) c));
            else escaped.append(c);
        }
        JSONArray details = new JSONArray();
        for (int start = 0; start < escaped.length();) {
            if (details.length() >= OffDevicePolicy.DETAILS) throw new IOException("TOO_LARGE_TO_CONFIRM");
            int end = Math.min(escaped.length(), start + 1900);
            if (end < escaped.length() && Character.isHighSurrogate(escaped.charAt(end - 1)) && Character.isLowSurrogate(escaped.charAt(end))) end--;
            details.put(escaped.substring(start, end)); start = end;
        }
        return details;
    }

    static JSONObject control(JSONObject input) throws Exception {
        if (input == null) throw new IOException("PHOTO_ACTION_UNSUPPORTED");
        JSONObject args = new JSONObject(input.toString());
        String method = METHODS.get(args.optString("action"));
        if (method == null) throw new IOException("PHOTO_ACTION_UNSUPPORTED");
        args.remove("action");
        return callProvider(method, args);
    }

    private static JSONObject callProvider(String method, JSONObject args) throws Exception {
        return NativeProviderCall.call("content://org.agentos.assistant.photos", method, args,
                "PHOTO_SOURCE_UNAVAILABLE", "PHOTO_PROVIDER_ERROR");
    }

    static JSONObject definition() throws Exception {
        JSONObject fields = new JSONObject()
                .put("action", new JSONObject().put("type", "string").put("enum", new JSONArray(new String[]{"list", "get", "albums", "favorite", "trash", "restore", "save", "create_album", "move"})))
                .put("mediaType", new JSONObject().put("type", "string").put("enum", new JSONArray(new String[]{"all", "image", "video"})))
                .put("root", new JSONObject().put("type", "string").put("enum", new JSONArray(new String[]{"Pictures", "Movies", "DCIM"})))
                .put("mediaId", new JSONObject().put("type", "integer").put("minimum", 1))
                .put("album", PhoneNativeTools.string(255)).put("query", PhoneNativeTools.string(256))
                .put("preset", new JSONObject().put("type", "string").put("enum", new JSONArray(new String[]{"today", "yesterday", "last_7_days"})))
                .put("from", new JSONObject().put("type", "integer")).put("to", new JSONObject().put("type", "integer"))
                .put("limit", new JSONObject().put("type", "integer").put("minimum", 1).put("maximum", 100))
                .put("offset", new JSONObject().put("type", "integer").put("minimum", 0).put("maximum", Integer.MAX_VALUE).put("default", 0))
                .put("favoriteOnly", new JSONObject().put("type", "boolean").put("default", false))
                .put("includeTrashed", new JSONObject().put("type", "boolean"))
                .put("favorite", new JSONObject().put("type", "boolean"))
                .put("sourcePath", PhoneNativeTools.string(4096)).put("displayName", PhoneNativeTools.string(120).put("minLength", 1));
        return new JSONObject().put("type", "function").put("name", "photos")
                .put("description", "Search and manage local photos and videos in Android MediaStore. ALWAYS use this tool or CLI for searching media, albums, favorites, trash/restore and saving images; NEVER open Gallery/Google Photos to scroll or screenshot. list defaults to mediaType all, newest first (capture time or added time, then ID descending), limit 20 (1..50), offset 0; no default time restriction. Optional exact album, case-insensitive query across filename/album/relativePath, favoriteOnly, includeTrashed (default false); preset today/yesterday/last_7_days uses device timezone or supply both from/to epoch milliseconds [from,to), never both forms. albums groups non-trashed items by album+relativePath; limit 50 (1..100). Both return items,total,nextOffset (null at end). get/favorite/trash/restore require mediaId; mediaType may be image/video (omit to search both; ambiguous ID needs a type). get includes trash by default. Non-trashed images include readUri for content read; video bytes and cloud-only items are unavailable. favorite requires boolean favorite and cannot modify trash. trash sets system Trash with 30-day expiry, never hard-deletes; restore clears trash/expiry. save accepts a symlink-free regular sourcePath strictly under /data/local/agentos/work or /data/local/agentos/tmp, 1..64 MiB JPEG/PNG/WebP/GIF; album defaults Taku (1..64 letters/digits/spaces/hyphen/underscore/CJK), optional safe displayName (1..120), no traversal or path separators. Saves publish to Pictures/<album> and return authoritative metadata. create_album requires a safe album (1..64 letters/digits/spaces/hyphen/underscore/CJK), root Pictures (default), Movies or DCIM; creates a symlink-free shared directory and returns album,relativePath,created,alreadyExisted. Empty albums appear in albums only once published image/video rows exist. move requires mediaId and album, optional mediaType (image/video); images use Pictures (default) or DCIM, videos use Movies (default) or DCIM (Pictures is invalid for video). Moves update the authoritative collection and return verified metadata plus previousRelativePath. create_album/move ask in ask mode and run in full. trash/save ALWAYS require native approval; favorite/restore ask in ask mode. Every write is blocked in read-only conversations. Do not call confirm_action separately. Permission failures are errors, never empty results.")
                .put("inputSchema", new JSONObject().put("type", "object").put("properties", fields)
                        .put("required", new JSONArray().put("action")).put("additionalProperties", false));
    }

    private PhotosBridge() {}
}

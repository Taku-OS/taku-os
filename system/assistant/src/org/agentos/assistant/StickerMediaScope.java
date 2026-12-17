package org.agentos.assistant;

import java.io.FileNotFoundException;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Set;
import java.util.UUID;
import java.util.zip.CRC32;

/** The only allowed downstream operations are a bounded candidate query and a PNG snapshot. */
final class StickerMediaScope {
    static final String TARGET = "ai.taku.lab.stickermedia";
    static final String CERT = "50f02b3a6c604a7ebae25f56df2e255d59c7aa4357821d15d2e6ef3146e9f52e";
    static final String[] COLUMNS = {"handle", "modified_ms", "source_bytes", "source_sha256", "extension"};
    static final int MAX_PNG = 2 * 1024 * 1024;
    static final int MAX_ITEMS = 32;
    private static final Set<String> EXTENSIONS = Set.of("was", "png", "webp", "jpg", "jpeg", "gif");
    private static final String UUID_PATTERN = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private final long start, end;
    private final int latest;
    private final boolean recent;
    private long newest, previous;
    private int count;
    private long sum;
    final String canonical;

    StickerMediaScope(String query) {
        if (query == null || query.length() > 80) throw invalid();
        var fields = new HashMap<String, String>();
        for (String pair : query.split("&", -1)) {
            int at = pair.indexOf('=');
            if (at < 1 || fields.put(pair.substring(0, at), pair.substring(at + 1)) != null) throw invalid();
        }
        String kind = fields.get("kind");
        if (!"stickers".equals(kind) && !"images".equals(kind)) throw invalid();
        recent = "stickers".equals(kind) && fields.keySet().equals(Set.of("kind", "recent"));
        if (recent || fields.keySet().equals(Set.of("kind", "latest"))) {
            String key = recent ? "recent" : "latest";
            String n = fields.get(key);
            if (!n.matches("[1-9][0-9]?") || Integer.parseInt(n) > MAX_ITEMS) throw invalid();
            latest = Integer.parseInt(n);
            start = 1_000_000_000_000L;
            end = 10_000_000_000_000L;
            canonical = "kind=" + kind + "&" + key + "=" + latest;
            return;
        }
        if (!fields.keySet().equals(Set.of("kind", "from", "before"))) throw invalid();
        latest = 0;
        start = milliseconds(fields.get("from"));
        end = milliseconds(fields.get("before"));
        if (end <= start || end - start > 3_600_000L) throw invalid();
        canonical = "kind=" + kind + "&from=" + start + "&before=" + end;
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("STICKER_BAD_FILTERS");
    }

    private static long milliseconds(String value) {
        if (!value.matches("[1-9][0-9]{12}")) throw invalid();
        return Long.parseLong(value);
    }

    static String token(String encodedPath) {
        if (encodedPath == null || !encodedPath.matches("/png/" + UUID_PATTERN)) throw invalid();
        return encodedPath.substring(5);
    }

    static String job(String id, String expected) throws FileNotFoundException {
        if (id == null || !id.matches(UUID_PATTERN) || expected != null && !expected.equals(id))
            throw new FileNotFoundException("STICKER_BAD_JOB");
        return id;
    }

    static boolean pinned(String authority, String pkg, String component, int signerCount, byte[] sha256) {
        return TARGET.equals(authority) && TARGET.equals(pkg) && (TARGET + ".StickerProvider").equals(component)
                && signerCount == 1 && sha256 != null && CERT.equals(HexFormat.of().formatHex(sha256));
    }

    void accept(String token, long modified, long bytes, String hash, String ext) {
        if (token == null || !token.matches(UUID_PATTERN) || modified < start || modified >= end
                || bytes < 14 || bytes > 8L * 1024 * 1024 || hash == null || !hash.matches("[0-9a-f]{64}")
                || ext == null || !EXTENSIONS.contains(ext))
            throw new IllegalStateException("STICKER_BAD_METADATA");
        if (latest != 0) {
            if (count == 0) newest = previous = modified;
            if (count >= latest || previous < modified || (!recent && newest - modified >= 3_600_000L))
                throw new IllegalStateException("STICKER_BAD_WINDOW");
            previous = modified;
        }
        sum += bytes;
        if (++count > MAX_ITEMS || sum > 24L * 1024 * 1024) throw new IllegalStateException("NARROW_TIME_RANGE");
    }

    /** Scope handles to the original caller, since upstream sees only the system UID. */
    static final class Handles {
        private static final long LIFETIME_MS = 600_000L;
        private final LinkedHashMap<String, Entry> live = new LinkedHashMap<>();
        private static final class Entry {
            final int uid;
            final long created;
            final String original;
            Entry(int uid, long created, String original) {
                this.uid = uid;
                this.created = created;
                this.original = original;
            }
        }

        private void prune(long now) {
            live.values().removeIf(e -> now < e.created || now - e.created >= LIFETIME_MS);
        }

        synchronized String issue(int uid, long now, String upstream) {
            prune(now);
            while (live.size() >= 96) live.remove(live.keySet().iterator().next());
            String id = UUID.randomUUID().toString();
            live.put(id, new Entry(uid, now, upstream));
            return id;
        }

        synchronized String original(int uid, long now, String id) throws FileNotFoundException {
            prune(now);
            Entry e = live.get(id);
            if (e == null || e.uid != uid) throw new FileNotFoundException("STICKER_HANDLE_EXPIRED");
            return e.original;
        }
    }

    /** Match the converter's 512 px output without decoding untrusted pixels inside the system process. */
    static void checkPng(byte[] png) throws FileNotFoundException {
        FileNotFoundException bad = new FileNotFoundException("STICKER_BAD_OUTPUT");
        if (png == null || png.length < 57 || png.length > MAX_PNG) throw bad;
        ByteBuffer b = ByteBuffer.wrap(png);
        if (b.getLong() != 0x89504e470d0a1a0aL) throw bad;
        boolean seenData = false;
        while (b.remaining() >= 12) {
            int length = b.getInt();
            if (length < 0 || length > b.remaining() - 8) throw bad;
            int pos = b.position();
            int type = b.getInt();
            if (pos == 12) {
                if (type != 0x49484452 || length != 13 || b.getInt() != 512 || b.getInt() != 512) throw bad;
            } else if (type == 0x49484452 || type == 0x6163544c) throw bad;
            CRC32 crc = new CRC32();
            crc.update(png, pos, 4 + length);
            ((java.nio.Buffer)b).position(pos + 4 + length);
            if ((int) crc.getValue() != b.getInt()) throw bad;
            if (type == 0x49444154 && length > 0) seenData = true;
            if (type == 0x49454e44) {
                if (length != 0 || b.hasRemaining() || !seenData) throw bad;
                return;
            }
        }
        throw bad;
    }
}

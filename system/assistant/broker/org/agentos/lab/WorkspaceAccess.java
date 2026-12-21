package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/** The broker and Assistant read the same atomically replaced workspace policy. */
public final class WorkspaceAccess {
    public static final String FILE_NAME = "workspace-policy.json";
    public static final File POLICY_FILE = new File("/data/local/agentos/runtime", FILE_NAME);
    static final int MIN_ACTIVE_SCREENS = 1, MAX_ACTIVE_SCREENS = 10;
    private static final int DEFAULT_ACTIVE_SCREENS = 10;
    private static final boolean DEFAULT_JEV_CLOSE_ENABLED = true;
    private static final int MAX_BYTES = 2 * 1024 * 1024;
    private static final Pattern PACKAGE = Pattern.compile("[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z0-9_]+)+");

    private WorkspaceAccess() {}

    static JSONObject defaults() throws Exception {
        return new JSONObject().put("schemaVersion", 1).put("revision", 0)
                .put("allowBackground", true).put("maxActiveScreens", DEFAULT_ACTIVE_SCREENS)
                .put("blockedPackages", new JSONArray(SensitiveAppPolicy.defaultBlockedPackages()))
                .put("jevCloseEnabled", DEFAULT_JEV_CLOSE_ENABLED);
    }

    public static JSONObject read(File file) throws Exception {
        // File.exists() cannot distinguish an absent policy from an inaccessible one.
        InputStream stream;
        try {
            stream = Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS);
        } catch (NoSuchFileException absent) {
            return defaults();
        }
        byte[] data;
        try (stream) {
            data = stream.readNBytes(MAX_BYTES + 1);
        }
        if (data.length > MAX_BYTES) throw new IOException("record too large");
        JSONObject value = new JSONObject(StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(data)).toString());
        if (value.getInt("schemaVersion") != 1) throw new IOException("INVALID_WORKSPACE_POLICY");
        if (!value.has("jevCloseEnabled")) value.put("jevCloseEnabled", DEFAULT_JEV_CLOSE_ENABLED);
        validate(value);
        return value;
    }

    static void validate(JSONObject value) throws Exception {
        if (!(value.get("allowBackground") instanceof Boolean)) throw new IOException("INVALID_BACKGROUND_SETTING");
        if (!(value.get("jevCloseEnabled") instanceof Boolean)) throw new IOException("INVALID_JEV_CLOSE_SETTING");
        Object count = value.get("maxActiveScreens");
        if (!(count instanceof Integer) || (Integer) count < MIN_ACTIVE_SCREENS || (Integer) count > MAX_ACTIVE_SCREENS)
            throw new IOException("INVALID_WORKSPACE_LIMIT");
        JSONArray packages = value.getJSONArray("blockedPackages");
        if (packages.length() > 512) throw new IOException("TOO_MANY_BLOCKED_APPS");
        Set<String> seen = new HashSet<>();
        for (int i = 0; i < packages.length(); i++) {
            Object item = packages.get(i);
            if (!(item instanceof String pkg)) throw new IOException("INVALID_APP_PACKAGE");
            packageName(pkg);
            if (!seen.add(pkg)) throw new IOException("DUPLICATE_APP_PACKAGE");
        }
    }

    static void packageName(String pkg) throws IOException {
        if (pkg == null || !PACKAGE.matcher(pkg).matches()) throw new IOException("INVALID_SCREEN_PACKAGE");
    }
}

package org.agentos.lab;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;

/** Immutable product allowlist, in picker order. There is no registration from disk, intents or RPC. */
final class RuntimeRegistry {
    static final RuntimeAdapter AGY = RuntimeAdapter.antigravity();
    static final RuntimeAdapter CLAUDE = RuntimeAdapter.claude();
    static final RuntimeRegistry BUILTINS = new RuntimeRegistry(
            RuntimeAdapter.codex(), AGY, CLAUDE);

    private final Map<String, RuntimeAdapter> ids = new LinkedHashMap<>();
    private final Map<String, RuntimeAdapter> paths = new LinkedHashMap<>();
    final List<RuntimeAdapter> adapters;
    final List<String> modes;

    RuntimeRegistry(RuntimeAdapter... registered) {
        Set<String> keys = new HashSet<>(), homes = new HashSet<>(), executables = new HashSet<>();
        executables.add("/system_ext/bin/codex");
        executables.add("/data/local/agentos/acp/bin/codex");
        List<String> choices = new ArrayList<>(List.of("openai", "magpie"));
        for (RuntimeAdapter driver : registered) {
            if (driver.name.isBlank() || driver.name.length() > 64 || driver.name.chars().anyMatch(Character::isISOControl)
                    || ids.putIfAbsent(driver.id, driver) != null) throw new IllegalArgumentException("INVALID_RUNTIME_REGISTRATION");
            if (!driver.acp()) continue;
            if (!homes.add(driver.home) || !keys.add(driver.sessionField)
                    || (driver.usesCatalog() && !keys.add(driver.modelField))
                    || !executables.add(driver.systemBinary) || !executables.add(driver.devBinary)
                    || (!driver.companion().isEmpty() && (!executables.add("/system_ext/bin/" + driver.companion())
                            || !executables.add("/data/local/agentos/acp/bin/" + driver.companion()))))
                throw new IllegalArgumentException("DUPLICATE_RUNTIME_RESOURCE");
            paths.put(driver.systemBinary, driver);
            paths.put(driver.devBinary, driver);
            choices.add(driver.id);
        }
        if (!ids.containsKey("codex")) throw new IllegalArgumentException("MISSING_NATIVE_RUNTIME");
        adapters = List.copyOf(ids.values());
        modes = List.copyOf(choices);
    }

    boolean contains(String id) { return ids.containsKey(id); }
    boolean acp(String id) { return contains(id) && ids.get(id).acp(); }
    RuntimeAdapter require(String id) throws IOException {
        RuntimeAdapter result = ids.get(id);
        if (result == null) throw new IOException("INVALID_RUNTIME");
        return result;
    }
    RuntimeAdapter forBinary(String binary) throws IOException {
        RuntimeAdapter driver = paths.get(binary);
        if (driver == null) throw new IOException("AGY_BINARY_UNTRUSTED");
        return driver;
    }
    boolean requiresAuth(String binary) {
        RuntimeAdapter driver = paths.get(binary);
        return driver != null && driver.needsAuthStatus();
    }
    JSONArray choices() { return new JSONArray(ids.keySet()); }
}

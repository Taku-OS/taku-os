package org.agentos.assistant;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Explicit property allowlist: never enumerate unrelated system properties. */
final class UpdaterLogic {
    static final Set<String> ERRORS = Set.of("INVALID_ARGUMENT", "UPDATER_ACTION_UNSUPPORTED", "UPDATER_PERMISSION_DENIED",
            "UPDATER_PROVIDER_ERROR", "INVALID_JSON", "REQUEST_TOO_LARGE");
    static final String OTA_REASON = "LineageOS Updater does not export a public status ContentProvider; private update database is not read and no network check or OTA install is triggered.";
    interface Source { String property(String name); String androidRelease(); int sdkInt(); String fingerprint(); String device(); }
    static void validate(String method, Map<String, ?> input) {
        if (!"status".equals(method)) throw new IllegalArgumentException("UPDATER_ACTION_UNSUPPORTED");
        if (!input.isEmpty()) throw new IllegalArgumentException("INVALID_ARGUMENT");
    }
    static Map<String, Object> os(Source source) {
        Map<String, Object> result = new LinkedHashMap<>();
        String[][] properties = {
                {"productName", "ro.taku.product.name"}, {"productVersion", "ro.taku.product.version"},
                {"displayVersion", "ro.taku.display.version"}, {"channel", "ro.taku.image.channel"},
                {"buildDisplayId", "ro.build.display.id"}, {"buildIncremental", "ro.build.version.incremental"},
                {"securityPatch", "ro.build.version.security_patch"}, {"buildDate", "ro.build.date"}, {"buildDateUtc", "ro.build.date.utc"},
                {"lineageVersion", "ro.lineage.version"}, {"lineageDisplayVersion", "ro.lineage.display.version"}, {"lineageReleaseType", "ro.lineage.releasetype"}
        };
        for (String[] pair : properties) result.put(pair[0], nullable(source.property(pair[1])));
        result.put("androidRelease", nullable(source.androidRelease())); result.put("sdkInt", source.sdkInt());
        result.put("fingerprint", nullable(source.fingerprint()));
        String lineageDevice = nullable(source.property("ro.lineage.device"));
        result.put("device", lineageDevice == null ? nullable(source.device()) : lineageDevice);
        return result;
    }
    static String nullable(String value) { return value == null || value.isBlank() || value.equals("unknown") ? null : value; }
    private UpdaterLogic() {}
}

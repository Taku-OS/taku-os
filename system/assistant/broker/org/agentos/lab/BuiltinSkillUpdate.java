package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.AccessMode;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributes;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;
import java.util.TreeMap;
import org.json.JSONException;
import org.json.JSONObject;

/** Publish a complete open-access bundle only while its last official files are intact. */
final class BuiltinSkillUpdate {
    static final String NAME = "taku-open-access";
    private static final String BODY = "SKILL.md";
    private static final String FILES = "filesSha256";
    private static final String PENDING = "pendingBuiltinUpdate";
    interface Write { void save(File file, String text) throws Exception; }

    private final File body, directory, receipt, stage, previous;
    private final Write writer;
    private final Map<String,String> bundle, target = new TreeMap<>();
    private JSONObject record;

    static void ensure(File body, File receipt, Map<String,String> bundle) throws Exception {
        ensure(body, receipt, bundle, TaskBroker::write);
    }

    static synchronized void ensure(File body, File receipt, Map<String,String> bundle, Write writer)
            throws Exception {
        new BuiltinSkillUpdate(body, receipt, bundle, writer).update();
    }

    private BuiltinSkillUpdate(File body, File receipt, Map<String,String> bundle, Write writer)
            throws Exception {
        this.body = body;
        this.directory = body.getParentFile();
        this.receipt = receipt;
        this.writer = writer;
        this.bundle = bundle;
        // Private to the broker, on the same data volume, outside the runtime's skill scan.
        stage = new File(receipt.getPath() + ".next");
        previous = new File(receipt.getPath() + ".previous");
        if (!bundle.containsKey(BODY)) throw new IOException("Builtin skill missing");
        for (Map.Entry<String,String> file : bundle.entrySet()) {
            if (!managedPath(file.getKey())) throw new IOException("Invalid builtin skill asset path: " + file.getKey());
            target.put(file.getKey(), HarnessStore.hash(file.getValue()));
        }
        if (!safe(receipt) || !safe(new File(receipt.getPath() + ".tmp")))
            throw new IOException("BUILTIN_SKILL_RECEIPT_PATH_CHANGED");
        try {
            record = receipt.isFile() ? new JSONObject(TaskBroker.read(receipt)) : new JSONObject();
        } catch (JSONException damaged) {
            record = new JSONObject();
        }
    }

    private static boolean managedPath(String path) {
        return BODY.equals(path) || path.matches("references/[A-Za-z0-9_][A-Za-z0-9_.-]*\\.md");
    }

    private static boolean safe(File file) throws IOException {
        return !Files.isSymbolicLink(file.toPath()) && file.getCanonicalPath().equals(file.getAbsolutePath());
    }

    static Map<String,String> references(File directory) throws Exception {
        Map<String,String> result = new HashMap<>();
        File refs = new File(directory, "references");
        if (!safe(directory) || !safe(refs)) return result;
        File[] files = refs.listFiles();
        if (files != null) for (File file : files) {
            String path = "references/" + file.getName();
            if (managedPath(path) && safe(file) && file.isFile()) result.put(path, HarnessStore.hash(file));
        }
        return result;
    }

    // Both a legacy receipt and an interrupted legacy transaction describe just the entry point.
    private static Map<String,String> manifest(JSONObject value, String bodyKey) {
        String digest = value.optString(bodyKey);
        if (!digest.matches("[a-f0-9]{64}")) return null;
        if (!value.has(FILES)) return Map.of(BODY, digest);
        JSONObject files = value.optJSONObject(FILES);
        if (files == null || !digest.equals(files.optString(BODY))) return null;
        Map<String,String> result = new TreeMap<>();
        for (Iterator<String> keys = files.keys(); keys.hasNext();) {
            String path = keys.next();
            if (!managedPath(path) || !files.optString(path).matches("[a-f0-9]{64}")) return null;
            result.put(path, files.optString(path));
        }
        return result;
    }

    private boolean trusted() {
        return NAME.equals(record.optString("name")) && body.getPath().equals(record.optString("path"))
                && "assistant-apk".equals(record.optString("repo"));
    }

    private void update() throws Exception {
        File legacyStage = new File(body.getPath() + ".builtin-next");
        if (!safe(directory) || !safe(body) || !safe(legacyStage) || !safe(stage) || !safe(previous)) {
            notice("UNSAFE_SKILL_PATH");
            return;
        }
        if (record.has(PENDING) && !recover(legacyStage)) return;
        if (previous.exists()) {
            if (directory.exists() && trusted() && !stage.exists()) {
                retire(previous);
            } else {
                notice("INVALID_UPDATE_RECORD");
                return;
            }
        }
        if (stage.exists()) deleteTree(stage);
        Map<String,String> baseline = trusted() ? manifest(record, "bodySha256") : null;
        if (!directory.exists() && (!record.has("repo") || baseline != null)) {
            baseline = Map.of();
            record = origin();
        } else if (!body.isFile()) {
            notice("MISSING_FILE");
            return;
        } else if (baseline == null) {
            // A clean, exact copy can bootstrap provenance. Never infer an older version.
            if (!record.has("repo") && check(directory, target, target) == null) save(official(target));
            else notice("UNVERIFIED_BASELINE");
            return;
        }
        String reason = check(directory, baseline, target);
        if (reason != null) {
            notice(reason);
            return;
        }
        if (baseline.equals(target)) {
            save(official(target));
            return;
        }
        publish(baseline);
    }

    // Files newly claimed by the APK must be absent. A user's same-named note is not ours.
    private static String check(File root, Map<String,String> baseline, Map<String,String> next)
            throws Exception {
        File refs = new File(root, "references");
        if (!safe(root) || !safe(refs)) return "UNSAFE_SKILL_PATH";
        if (refs.exists() && !refs.isDirectory()) return "LOCAL_MODIFIED";
        if (baseline.isEmpty() && root.exists()) return "LOCAL_MODIFIED";
        for (Map.Entry<String,String> entry : baseline.entrySet()) {
            File file = new File(root, entry.getKey());
            if (!safe(file)) return "UNSAFE_SKILL_PATH";
            if (!file.isFile() || !entry.getValue().equals(HarnessStore.hash(file))) return "LOCAL_MODIFIED";
        }
        for (String path : next.keySet()) if (!baseline.containsKey(path)) {
            File file = new File(root, path);
            if (!safe(file)) return "UNSAFE_SKILL_PATH";
            if (file.exists()) return "LOCAL_MODIFIED";
        }
        return null;
    }

    private void publish(Map<String,String> baseline) throws Exception {
        if (!stage.mkdirs()) throw new IOException("BUILTIN_SKILL_STAGE_UNAVAILABLE");
        try {
            for (Map.Entry<String,String> entry : bundle.entrySet()) {
                File file = new File(stage, entry.getKey());
                file.getParentFile().mkdirs();
                writer.save(file, entry.getValue());
            }
            if (check(stage, target, target) != null) throw new IOException("BUILTIN_SKILL_STAGE_HASH_CHANGED");
            record.put(PENDING, new JSONObject().put("phase", "prepared")
                    .put("fromSha256", baseline.getOrDefault(BODY, ""))
                    .put("fromManifestSha256", manifestHash(baseline))
                    .put("toSha256", target.get(BODY)).put(FILES, new JSONObject(target)));
            save(record);
            // Park the old generation before the final check. A crash in the gap restores it.
            if (!baseline.isEmpty()) move(directory, previous);
            try {
                String reason = check(baseline.isEmpty() ? directory : previous, baseline, target);
                if (reason == null && !baseline.isEmpty()) reason = preserveExtras(previous, stage, "", baseline);
                if (reason != null) {
                    // Only clear the transaction once the original installation is back in place.
                    if (!baseline.isEmpty()) move(previous, directory);
                    record.remove(PENDING);
                    notice(reason);
                    return;
                }
                directory.getParentFile().mkdirs();
                move(stage, directory);
            } catch (Exception failure) {
                if (previous.exists() && !directory.exists()) move(previous, directory);
                throw failure;
            }
            save(official(target));
            retire(previous);
        } finally {
            if (!previous.exists() && stage.exists()) deleteTree(stage);
        }
    }

    // Best-effort cleanup of the parked backup after the new official receipt is durable.
    private static void retire(File tree) {
        if (!tree.exists()) return;
        try {
            deleteTree(tree);
        } catch (IOException ignored) {
            // Leave cleanup for the next cycle; the activated bundle and receipt are already durable.
        }
    }

    // Both a partial stage and a retired backup can contain read-only user directories.
    private static void deleteTree(File tree) throws IOException {
        makeWritableForDelete(tree);
        SkillUninstall.deleteTree(tree.toPath());
    }

    private static void makeWritableForDelete(File file) {
        if (Files.isSymbolicLink(file.toPath()) || !file.isDirectory()) return;
        file.setWritable(true, true);
        file.setExecutable(true, true);
        File[] children = file.listFiles();
        if (children != null) for (File child : children) makeWritableForDelete(child);
    }

    private static void move(File source, File destination) throws IOException {
        if (!safe(source) || !safe(destination) || destination.exists() || !source.renameTo(destination))
            throw new IOException("BUILTIN_SKILL_ACTIVATION_FAILED");
    }

    // Preserve unrelated files without following symlinks or requiring SELinux hard-link permission.
    // Only previously receipted paths are dropped, including references removed in this version.
    private static String preserveExtras(File from, File to, String prefix, Map<String,String> baseline)
            throws IOException {
        File[] children = from.listFiles();
        if (children == null) throw new IOException("BUILTIN_SKILL_DIRECTORY_UNREADABLE");
        for (File child : children) {
            String path = prefix + child.getName();
            if (baseline.containsKey(path)) continue;
            File dest = new File(to, child.getName());
            var source = child.toPath();
            var attrs = Files.readAttributes(source, PosixFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isOther()) return "UNSUPPORTED_FILE";
            // Only a source permission denial is recoverable. Copy and staging errors must propagate.
            if (!attrs.isSymbolicLink()) {
                var provider = source.getFileSystem().provider();
                try {
                    if (attrs.isDirectory()) provider.checkAccess(source, AccessMode.READ, AccessMode.EXECUTE);
                    else provider.checkAccess(source, AccessMode.READ);
                } catch (AccessDeniedException denied) {
                    return "UNREADABLE_FILE";
                }
            }
            if (attrs.isDirectory()) {
                if (!dest.mkdir() && !Files.isDirectory(dest.toPath(), LinkOption.NOFOLLOW_LINKS))
                    throw new IOException("BUILTIN_SKILL_DIRECTORY_CONFLICT");
                String reason = preserveExtras(child, dest, path + "/", baseline);
                if (reason != null) return reason;
                // Keep the staged directory writable until all descendants have been copied.
                Files.setPosixFilePermissions(dest.toPath(), attrs.permissions());
            } else {
                Files.copy(source, dest.toPath(), LinkOption.NOFOLLOW_LINKS, StandardCopyOption.COPY_ATTRIBUTES);
            }
        }
        return null;
    }

    private static String manifestHash(Map<String,String> files) throws Exception {
        return HarnessStore.hash(HarnessStore.canonical(new JSONObject(files)));
    }

    private boolean recover(File legacyStage) throws Exception {
        JSONObject pending = record.optJSONObject(PENDING);
        Map<String,String> next = pending == null ? null : manifest(pending, "toSha256");
        boolean installing = !record.has("bodySha256") && !record.has(FILES);
        Map<String,String> baseline = installing ? Map.of() : manifest(record, "bodySha256");
        if (!trusted() || next == null || baseline == null || !pending.optString("phase").equals("prepared")
                || !record.optString("bodySha256").equals(pending.optString("fromSha256", "invalid"))
                || (pending.has(FILES) ? !manifestHash(baseline).equals(pending.optString("fromManifestSha256"))
                        : baseline.size() != 1 || previous.exists())) {
            notice("INVALID_UPDATE_RECORD");
            return false;
        }
        if (previous.exists() && directory.exists() && stage.exists()) {
            // A different directory appeared while the old one was parked. Keep both copies.
            notice("INVALID_UPDATE_RECORD");
            return false;
        }
        if (previous.exists() && !directory.exists()) move(previous, directory);
        if (previous.exists()) {
            // The directory was published. Commit that activated baseline before retiring backup.
            record = official(next);
            save(record);
            retire(previous);
            return true;
        } else if (check(directory, next, baseline) == null) {
            record = official(next);
        } else {
            record.remove(PENDING);
            if (installing) record = new JSONObject();
        }
        if (!pending.has(FILES) && legacyStage.isFile() && next.get(BODY).equals(HarnessStore.hash(legacyStage)))
            Files.delete(legacyStage.toPath());
        save(record);
        return true;
    }

    private JSONObject origin() throws Exception {
        return new JSONObject().put("name", NAME).put("path", body.getPath())
                .put("repo", "assistant-apk").put("commit", "builtin-1");
    }

    private JSONObject official(Map<String,String> files) throws Exception {
        return origin().put("bodySha256", files.get(BODY)).put(FILES, new JSONObject(files));
    }

    private void notice(String reason) throws Exception {
        if (!record.has("name")) record.put("name", NAME);
        if (!record.has("path")) record.put("path", body.getPath());
        String current = safe(directory) && safe(body) && body.isFile() ? HarnessStore.hash(body) : "";
        record.put("builtinUpdate", new JSONObject().put("status", "retained")
                .put("reason", reason).put("availableSha256", target.get(BODY))
                .put("currentSha256", current).put("message", switch (reason) {
                    case "LOCAL_MODIFIED" -> "Local edits retained; bundled instructions were not applied.";
                    case "MISSING_FILE" -> "Existing skill has no instructions file; installation retained.";
                    case "UNSAFE_SKILL_PATH" -> "Skill path changed; installation retained.";
                    case "UNSUPPORTED_FILE" -> "A local file cannot be copied safely; installation retained.";
                    case "UNREADABLE_FILE" -> "Access to a local file was denied; installation retained.";
                    case "INVALID_UPDATE_RECORD" -> "Update record could not be verified; instructions retained.";
                    default -> "Previous official digest is unavailable or untrusted; instructions retained.";
                }));
        save(record);
    }

    private void save(JSONObject value) throws Exception {
        String text = HarnessStore.canonical(value);
        if (receipt.isFile() && text.equals(TaskBroker.read(receipt))) return;
        receipt.getParentFile().mkdirs();
        writer.save(receipt, text);
    }
}

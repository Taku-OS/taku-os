package org.agentos.lab;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import org.json.JSONObject;

/** Real file replacement, local-edit protection and recovery across consecutive APK versions. */
public final class BuiltinSkillUpdateTest {
    private static final String V1 = "---\nname: taku-open-access\ndescription: Device access.\n---\nVersion one.\n";
    private static final String V2 = V1 + "Workspace configuration.\n";
    private static final String V3 = V2 + "Workspace release.\n";
    private static final String AUDIO = "references/audio.md";
    private static final String VAULT = "references/vault.md";
    private static final Map<String,String> SPLIT = Map.of("SKILL.md", V2, AUDIO, "audio", VAULT, "vault");
    private static int checks;
    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }
    private static final class Crash extends Error {}
    private static final class Rig implements AutoCloseable {
        final File root = Files.createTempDirectory("builtin-skill-test-").toRealPath().toFile();
        final File body = new File(root, "skill/SKILL.md");
        final File receipt = new File(root, "records/taku-open-access.json");
        Rig() throws Exception { body.getParentFile().mkdirs(); receipt.getParentFile().mkdirs(); }
        void install() throws Exception { TaskBroker.write(body, V1); sync(V1); }
        void sync(String version) throws Exception { BuiltinSkillUpdate.ensure(body, receipt, Map.of("SKILL.md", version)); }
        void sync(Map<String,String> files) throws Exception { BuiltinSkillUpdate.ensure(body, receipt, files); }
        File file(String path) { return new File(body.getParentFile(), path); }
        void legacy() throws Exception {
            TaskBroker.write(body, V1);
            TaskBroker.write(receipt, new JSONObject().put("name", "taku-open-access").put("path", body.getPath())
                    .put("repo", "assistant-apk").put("commit", "builtin-1").put("bodySha256", HarnessStore.hash(V1)).toString());
        }
        void installed(Map<String,String> bundle) throws Exception {
            JSONObject record = record(), files = record.getJSONObject("filesSha256");
            check(!record.has("pendingBuiltinUpdate") && !record.has("builtinUpdate"), "clean receipt");
            check(files.length() == bundle.size() && files.getString("SKILL.md").equals(record.getString("bodySha256")),
                    "receipt covers exactly the managed bundle");
            for (var entry : bundle.entrySet()) {
                check(TaskBroker.read(file(entry.getKey())).equals(entry.getValue())
                        && files.getString(entry.getKey()).equals(HarnessStore.hash(entry.getValue())), entry.getKey());
            }
        }
        JSONObject record() throws Exception { return new JSONObject(TaskBroker.read(receipt)); }
        void bodyIs(String expected, String message) throws Exception { check(TaskBroker.read(body).equals(expected), message); }
        void retained(String reason) throws Exception {
            check(record().getJSONObject("builtinUpdate").getString("reason").equals(reason), "retained: " + reason);
        }
        public void close() throws Exception { SkillUninstall.deleteTree(root.toPath()); }
    }
    private static void bundleUpdates() throws Exception {
        try (Rig rig = new Rig()) {
            Files.delete(rig.body.getParentFile().toPath());
            rig.sync(SPLIT);
            rig.installed(SPLIT);
        }
        try (Rig rig = new Rig()) {
            rig.legacy();
            rig.sync(SPLIT);
            rig.installed(SPLIT);
            File notes = rig.file("references/my-notes.md");
            TaskBroker.write(notes, "mine");
            Map<String,String> next = Map.of("SKILL.md", V2, AUDIO, "revised");
            TaskBroker.write(rig.file(VAULT), "local edits");
            rig.sync(next);
            rig.retained("LOCAL_MODIFIED");
            check(TaskBroker.read(rig.file(VAULT)).equals("local edits") && TaskBroker.read(rig.file(AUDIO)).equals("audio"),
                    "local edits block the entire bundle, even for a retired file");
            TaskBroker.write(rig.file(VAULT), "vault");
            rig.sync(next);
            rig.installed(next);
            check(!rig.file(VAULT).exists() && TaskBroker.read(notes).equals("mine"), "only stale managed references removed");
            Files.delete(rig.file(AUDIO).toPath());
            rig.sync(SPLIT);
            rig.retained("LOCAL_MODIFIED");
            check(!rig.file(AUDIO).exists(), "local deletion retained");
        }
        try (Rig rig = new Rig()) {
            rig.legacy();
            rig.file(AUDIO).getParentFile().mkdirs();
            TaskBroker.write(rig.file(AUDIO), "personal");
            rig.sync(SPLIT);
            rig.retained("LOCAL_MODIFIED");
            rig.bodyIs(V1, "do not activate a router over a conflicting user reference");
            check(TaskBroker.read(rig.file(AUDIO)).equals("personal"), "unowned collision retained");
        }
        try (Rig rig = new Rig()) {
            rig.install();
            File note = rig.file("private.txt");
            TaskBroker.write(note, "mine");
            Files.setPosixFilePermissions(note.toPath(), PosixFilePermissions.fromString("---------"));
            // A privileged test runner may still be able to read a mode-000 file.
            if (!note.canRead()) {
                rig.sync(SPLIT);
                rig.retained("UNREADABLE_FILE");
                rig.bodyIs(V1, "an inaccessible user file retains the old bundle");
                check(!rig.record().has("pendingBuiltinUpdate"), "no pending update after access denial");
            }
            Files.setPosixFilePermissions(note.toPath(), PosixFilePermissions.fromString("rw-------"));
            rig.sync(SPLIT);
            rig.installed(SPLIT);
            check(TaskBroker.read(note).equals("mine"), "user file preserved once access is restored");
        }
        try (Rig rig = new Rig()) {
            rig.install();
            File note = rig.file("notes.txt");
            TaskBroker.write(note, "mine");
            try {
                BuiltinSkillUpdate.ensure(rig.body, rig.receipt, SPLIT, (file, text) -> {
                    TaskBroker.write(file, text);
                    if (file.equals(rig.receipt) && rig.record().has("pendingBuiltinUpdate"))
                        TaskBroker.write(new File(rig.receipt + ".next", note.getName()), "unexpected");
                });
                throw new AssertionError("staging collision was ignored");
            } catch (java.nio.file.FileAlreadyExistsException expected) {
                rig.bodyIs(V1, "a copy failure restores the old bundle");
                check(TaskBroker.read(note).equals("mine"), "copy failure preserves the original note");
            }
        }
        try (Rig rig = new Rig()) {
            rig.legacy();
            File outside = new File(rig.root, "outside");
            outside.mkdir();
            Files.createSymbolicLink(rig.file("references").toPath(), outside.toPath());
            rig.sync(SPLIT);
            rig.retained("UNSAFE_SKILL_PATH");
            check(outside.list().length == 0, "reference parent symlink never followed");
            Files.delete(rig.file("references").toPath());
            rig.sync(SPLIT);
            Files.delete(rig.file(AUDIO).toPath());
            Files.createSymbolicLink(rig.file(AUDIO).toPath(), new File(outside, "missing").toPath());
            rig.sync(V3);
            rig.retained("UNSAFE_SKILL_PATH");
            check(Files.isSymbolicLink(rig.file(AUDIO).toPath()), "dangling reference symlink retained");
        }
        try (Rig rig = new Rig()) {
            rig.legacy();
            try {
                rig.sync(Map.of("SKILL.md", V2, "references/../../escape.md", "invalid"));
                throw new AssertionError("path traversal accepted");
            } catch (java.io.IOException expected) {
                rig.bodyIs(V1, "invalid asset rejected before activation");
            }
            rig.sync(SPLIT);
            JSONObject receipt = rig.record();
            receipt.getJSONObject("filesSha256").put("../outside.md", HarnessStore.hash("outside"));
            TaskBroker.write(rig.receipt, receipt.toString());
            rig.sync(V3);
            rig.retained("UNVERIFIED_BASELINE");
            rig.bodyIs(V2, "malformed file manifest cannot fall back to a body-only receipt");
        }
        try (Rig rig = new Rig()) {
            rig.legacy();
            rig.sync(SPLIT);
            BuiltinSkillUpdate.ensure(rig.body, rig.receipt, Map.of("SKILL.md", V3, AUDIO, "updated"), (file, text) -> {
                TaskBroker.write(file, text);
                if (file.equals(rig.receipt) && rig.record().has("pendingBuiltinUpdate"))
                    TaskBroker.write(rig.file(AUDIO), "concurrent");
            });
            rig.retained("LOCAL_MODIFIED");
            rig.bodyIs(V2, "concurrent reference edit cancels activation");
            check(TaskBroker.read(rig.file(AUDIO)).equals("concurrent"), "concurrent reference edit retained");
        }
    }

    private static void interruptedBundle() throws Exception {
        for (boolean activated : new boolean[]{false, true}) {
            try (Rig rig = new Rig()) {
                rig.legacy();
                try {
                    BuiltinSkillUpdate.ensure(rig.body, rig.receipt, SPLIT, (file, text) -> {
                        if (file.equals(rig.receipt) && !new JSONObject(text).has("pendingBuiltinUpdate")) throw new Crash();
                        TaskBroker.write(file, text);
                        if (file.equals(rig.receipt) && !activated) {
                            Files.move(rig.body.getParentFile().toPath(), new File(rig.receipt + ".previous").toPath());
                            throw new Crash();
                        }
                    });
                    throw new AssertionError("interruption not injected");
                } catch (Crash expected) {}
                check(rig.record().getJSONObject("pendingBuiltinUpdate").getJSONObject("filesSha256").length() == 3,
                        "pending receipt describes complete next bundle");
                Map<String,String> next = Map.of("SKILL.md", V3, AUDIO, "latest");
                rig.sync(next);
                rig.installed(next);
                check(!rig.file(VAULT).exists(), "new APK after interrupted directory switch, activated=" + activated);
            }
        }
        try (Rig rig = new Rig()) {
            rig.legacy();
            rig.sync(SPLIT);
            Map<String,String> smaller = Map.of("SKILL.md", V2, AUDIO, "audio");
            try {
                BuiltinSkillUpdate.ensure(rig.body, rig.receipt, smaller, (file, text) -> {
                    TaskBroker.write(file, text);
                    if (file.equals(rig.receipt)) throw new Crash();
                });
                throw new AssertionError("interruption not injected");
            } catch (Crash expected) {}
            rig.sync(smaller);
            rig.installed(smaller);
            check(!rig.file(VAULT).exists(), "pending removal is retried even if every remaining file is identical");
        }
        // P1 regression: a user-created 0555 subdirectory inside the skill must not block upgrade or turns.
        try (Rig rig = new Rig()) {
            rig.legacy();
            File lockedDir = rig.file("user-readonly");
            check(lockedDir.mkdir(), "create readonly user dir");
            File lockedFile = new File(lockedDir, "keep.txt");
            TaskBroker.write(lockedFile, "keep");
            File stage = new File(rig.receipt + ".next");
            File stale = new File(stage, "user-readonly");
            var readOnly = PosixFilePermissions.fromString("r-xr-xr-x");
            Files.setPosixFilePermissions(lockedDir.toPath(), readOnly);
            try {
                var original = Files.getPosixFilePermissions(lockedDir.toPath());
                check(original.equals(readOnly), "user directory starts at 0555");
                rig.sync(SPLIT);
                rig.installed(SPLIT);
                check(TaskBroker.read(rig.file("user-readonly/keep.txt")).equals("keep"),
                        "readonly user subdir file preserved");
                check(Files.getPosixFilePermissions(lockedDir.toPath()).equals(original),
                        "upgrade preserves all user directory permissions");
                check(!new File(rig.receipt + ".previous").exists(), "parked backup with 0555 subdir retired");
                Files.createDirectories(stale.toPath());
                TaskBroker.write(new File(stale, "keep.txt"), "staged");
                Files.setPosixFilePermissions(stale.toPath(), readOnly);
                rig.sync(SPLIT);
                rig.installed(SPLIT);
                check(!stage.exists(), "interrupted stage with 0555 subdir removed");
                check(Files.getPosixFilePermissions(lockedDir.toPath()).equals(original),
                        "cleanup leaves live directory permissions intact");
            } finally {
                stale.setWritable(true, true);
                lockedDir.setWritable(true, true);
            }
        }
        // P2 regression: crash after directory swap before receipt commit + user edit of new reference.
        try (Rig rig = new Rig()) {
            rig.legacy();
            try {
                BuiltinSkillUpdate.ensure(rig.body, rig.receipt, SPLIT, (file, text) -> {
                    if (file.equals(rig.receipt) && !new JSONObject(text).has("pendingBuiltinUpdate")) throw new Crash();
                    TaskBroker.write(file, text);
                });
                throw new AssertionError("post-activation crash not injected");
            } catch (Crash expected) {}
            check(new File(rig.receipt + ".previous").exists(), "backup remains until official receipt is durable");
            TaskBroker.write(rig.file(AUDIO), "user edit after crash");
            Map<String,String> next = Map.of("SKILL.md", V3, AUDIO, "latest");
            rig.sync(next);
            rig.retained("LOCAL_MODIFIED");
            check(rig.record().getString("bodySha256").equals(HarnessStore.hash(V2)),
                    "recovery committed activated SPLIT baseline");
            TaskBroker.write(rig.file(AUDIO), "audio");
            rig.sync(next);
            rig.installed(next);
        }
    }

    public static void main(String[] args) throws Exception {
        try (Rig rig = new Rig()) {
            rig.install();
            check(rig.record().getString("bodySha256").equals(HarnessStore.hash(V1)), "bootstrap verifies exact official bytes");
            File other = new File(rig.body.getParentFile(), "user-notes.txt"); TaskBroker.write(other, "my notes");
            rig.sync(V2); rig.bodyIs(V2, "first upgrade");
            rig.sync(V3); rig.bodyIs(V3, "second upgrade");
            check(TaskBroker.read(other).equals("my notes"), "other skill files untouched");
            long modified = rig.receipt.lastModified();
            rig.sync(V3); check(rig.receipt.lastModified() == modified, "same version makes no receipt writes");
            check(!rig.record().has("pendingBuiltinUpdate"), "complete update clears pending record");
        }
        try (Rig rig = new Rig()) {
            rig.install(); TaskBroker.write(rig.body, V1 + "My local note.\n");
            rig.sync(V2); rig.retained("LOCAL_MODIFIED");
            rig.sync(V3); rig.bodyIs(V1 + "My local note.\n", "local edits survive consecutive upgrades");
            check(rig.record().getString("bodySha256").equals(HarnessStore.hash(V1)), "retention never blesses local text as official");
            check(rig.record().getJSONObject("builtinUpdate").getString("availableSha256").equals(HarnessStore.hash(V3)), "notice identifies current bundled version");
            long modified = rig.receipt.lastModified(); rig.sync(V3);
            check(rig.receipt.lastModified() == modified, "persistent notice does not append or rewrite on every scan");
            TaskBroker.write(rig.body, V1); rig.sync(V3); rig.bodyIs(V3, "restoring verified baseline permits update");
            check(!rig.record().has("builtinUpdate"), "resolved notice clears");
        }
        try (Rig rig = new Rig()) {
            TaskBroker.write(rig.body, V1); rig.sync(V2); rig.retained("UNVERIFIED_BASELINE");
            rig.bodyIs(V1, "missing receipt is not assumed pristine");
            check(!rig.record().has("bodySha256"), "unknown baseline has no invented official digest");
            TaskBroker.write(rig.receipt, "{broken"); rig.sync(V2);
            rig.retained("UNVERIFIED_BASELINE"); rig.bodyIs(V1, "damaged receipt preserves body");
        }
        for (String field : new String[]{"repo", "path", "name", "bodySha256"}) {
            try (Rig rig = new Rig()) {
                rig.install(); JSONObject record = rig.record().put(field, "untrusted");
                TaskBroker.write(rig.receipt, record.toString()); rig.sync(V2);
                rig.retained("UNVERIFIED_BASELINE"); rig.bodyIs(V1, "untrusted " + field + " preserves body");
            }
        }
        // Three writes: staged body, pending receipt, committed receipt. Interrupt both sides of each.
        for (int boundary = 0; boundary < 6; boundary++) {
            try (Rig rig = new Rig()) {
                rig.install(); final int stop = boundary; int[] writes = {0};
                try {
                    BuiltinSkillUpdate.ensure(rig.body, rig.receipt, Map.of("SKILL.md", V2), (file, text) -> {
                        int at = 2 * writes[0]++;
                        if (at == stop) throw new Crash();
                        TaskBroker.write(file, text);
                        if (at + 1 == stop) throw new Crash();
                    });
                    throw new AssertionError("fault was not injected");
                } catch (Crash expected) {}
                String interrupted = TaskBroker.read(rig.body);
                check(interrupted.equals(V1) || interrupted.equals(V2), "body is complete after interruption " + boundary);
                rig.sync(V2); rig.bodyIs(V2, "recovery at boundary " + boundary);
                rig.sync(V3); rig.bodyIs(V3, "next version after recovery " + boundary);
                check(!rig.record().has("pendingBuiltinUpdate"), "recovery commits " + boundary);
            }
        }
        for (boolean bodyAlreadyMoved : new boolean[]{false, true}) {
            try (Rig rig = new Rig()) {
                rig.install();
                JSONObject pending = new JSONObject().put("phase", "prepared")
                        .put("fromSha256", HarnessStore.hash(V1)).put("toSha256", HarnessStore.hash(V2));
                TaskBroker.write(rig.receipt, rig.record().put("pendingBuiltinUpdate", pending).toString());
                if (bodyAlreadyMoved) TaskBroker.write(rig.body, V2);
                rig.sync(V3); rig.bodyIs(V3, "new APK during interrupted update, moved=" + bodyAlreadyMoved);
            }
        }
        try (Rig rig = new Rig()) {
            rig.install(); int[] writes = {0};
            BuiltinSkillUpdate.ensure(rig.body, rig.receipt, Map.of("SKILL.md", V2), (file, text) -> {
                TaskBroker.write(file, text);
                if (++writes[0] == 2) TaskBroker.write(rig.body, V1 + "Concurrent edit.\n");
            });
            rig.bodyIs(V1 + "Concurrent edit.\n", "edit made during staging retained"); rig.retained("LOCAL_MODIFIED");
        }
        try (Rig rig = new Rig()) {
            rig.install();
            TaskBroker.write(rig.receipt, rig.record().put("pendingBuiltinUpdate", new JSONObject()
                    .put("phase", "prepared").put("fromSha256", HarnessStore.hash(V1))
                    .put("toSha256", HarnessStore.hash(V2))).toString());
            TaskBroker.write(rig.body, V1 + "Edit after crash.\n");
            rig.sync(V2); rig.bodyIs(V1 + "Edit after crash.\n", "recovery preserves post-crash edit");
            rig.retained("LOCAL_MODIFIED");
        }
        try (Rig rig = new Rig()) {
            rig.install(); TaskBroker.write(rig.receipt, rig.record().put("pendingBuiltinUpdate", new JSONObject()).toString());
            rig.sync(V2); rig.retained("INVALID_UPDATE_RECORD"); rig.bodyIs(V1, "malformed transaction does not replace body");
        }
        try (Rig rig = new Rig()) {
            rig.install(); check(rig.body.delete(), "remove fixture body"); rig.sync(V2);
            rig.retained("MISSING_FILE"); check(!rig.body.exists(), "existing broken directory not silently reinstalled");
        }
        try (Rig rig = new Rig()) {
            rig.install();
            try {
                BuiltinSkillUpdate.ensure(rig.body, rig.receipt, Map.of("SKILL.md", V2), (file, text) -> TaskBroker.write(file, "corrupt stage"));
                throw new AssertionError("damaged stage was activated");
            } catch (java.io.IOException expected) {
                check(expected.getMessage().equals("BUILTIN_SKILL_STAGE_HASH_CHANGED"), "staged digest is verified");
            }
            rig.bodyIs(V1, "damaged stage preserves active document");
        }
        try (Rig rig = new Rig()) {
            rig.install(); File outside = new File(rig.root, "outside.md"); TaskBroker.write(outside, "outside");
            Files.createSymbolicLink(new File(rig.body.getPath() + ".builtin-next").toPath(), outside.toPath());
            rig.sync(V2); rig.retained("UNSAFE_SKILL_PATH");
            rig.bodyIs(V1, "staged symlink preserves active document");
            check(TaskBroker.read(outside).equals("outside"), "staged symlink target untouched");
        }
        try (Rig rig = new Rig()) {
            rig.install(); File outside = new File(rig.root, "outside.md"); TaskBroker.write(outside, "outside");
            check(rig.body.delete(), "remove link fixture"); Files.createSymbolicLink(rig.body.toPath(), outside.toPath());
            rig.sync(V2); rig.retained("UNSAFE_SKILL_PATH"); check(TaskBroker.read(outside).equals("outside"), "symlink target untouched");
        }
        bundleUpdates();
        interruptedBundle();
        System.out.println("BuiltinSkillUpdateTest: " + checks + " checks passed");
    }
}

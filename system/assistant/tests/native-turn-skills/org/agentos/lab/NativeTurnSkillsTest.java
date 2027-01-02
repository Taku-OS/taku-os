package org.agentos.lab;

import java.io.*;
import java.lang.reflect.Field;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.zip.*;
import org.json.*;
import sun.misc.Unsafe;

/** Real nativeRequest -> refresh/prepare with real files, receipts and a cached stdio skills RPC. */
public final class NativeTurnSkillsTest {
    private static final String NAME = "taku-open-access";
    private static final String LIBTV = "taku-libtv";
    private static final String MUSIC_WIDGETS = "taku-music-widgets";
    private static final String HIGGSFIELD = "taku-higgsfield";
    private static final String CLAW = "taku-sticker-claw";
    private static final String HYPER3D = "taku-hyper3d";
    private static final String FIGURINE = "taku-figurine-3d";
    private static final String PRINTER = "taku-3d-printer";
    private static final String SPOTIFY = "taku-spotify";
    private static final String INSTAGRAM = "taku-instagram";
    private static final String V1 = "---\nname: taku-open-access\ndescription: Old device access.\n---\nVersion one.\n";
    private static final String V2 = V1.replace("Old device access.", "New device access.") + "New command.\n";
    private static final String V3 = V2 + "Another new command.\n";
    private static final String FIGMA_MOTION = "taku-figma-motion";
    private static final List<String> BUILTINS = List.of("taku-app-development", "taku-system-ai-settings", "taku-slack",
            NAME, "taku-plugin-creator", FIGMA_MOTION, LIBTV, "taku-capcut-editing", HIGGSFIELD, MUSIC_WIDGETS, "taku-calendar",
            "taku-tiktok", HYPER3D, FIGURINE, PRINTER, CLAW, "taku-venmo", SPOTIFY, "taku-gmail", INSTAGRAM, "taku-yelp");
    private static int checks;

    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }
    private static void field(Class<?> owner, String name, Object value) throws Exception {
        Field field = owner.getDeclaredField(name);
        field.setAccessible(true);
        field.set(null, value);
    }
    // Redirect the Android-only constant before exercising it; no production test hook or /data writes.
    private static void skillsHome(File home) throws Exception {
        Field singleton = Unsafe.class.getDeclaredField("theUnsafe");
        singleton.setAccessible(true);
        Unsafe unsafe = (Unsafe) singleton.get(null);
        Field target = AgentSkills.class.getDeclaredField("HOME");
        target.get(null); // Initialize before replacing a non-constant static final object.
        unsafe.putObject(unsafe.staticFieldBase(target), unsafe.staticFieldOffset(target), home);
    }
    // The fake APK and skills/list RPC must agree with the production install list.
    // Keep the baseline above as an independent assertion against accidental removals.
    private static List<String> packagedSkills() {
        try {
            Field field = AgentSkills.class.getDeclaredField("BUILTINS");
            field.setAccessible(true);
            List<String> names = ((List<?>) field.get(null)).stream().map(String.class::cast).toList();
            if (!names.containsAll(BUILTINS)) throw new AssertionError("missing baseline skill");
            return names;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
    private static String document(String name) throws IOException {
        if (!BUILTINS.contains(name) || name.equals(LIBTV) || name.equals(HIGGSFIELD) || name.equals(MUSIC_WIDGETS)
                || name.equals("taku-calendar") || name.equals(HYPER3D) || name.equals(FIGURINE) || name.equals(PRINTER)
                || name.equals(CLAW) || name.equals(SPOTIFY) || name.equals(INSTAGRAM)) {
            return Files.readString(Path.of("system/assistant/assets/skills", name, "SKILL.md"));
        }
        return "---\nname: " + name + "\ndescription: Fixture skill.\n---\n";
    }
    private static JSONArray scan(File home) throws Exception {
        JSONArray rows = new JSONArray();
        for (String name : packagedSkills()) {
            File body = new File(home, name + "/SKILL.md");
            if (!body.isFile()) continue;
            rows.put(AgentSkills.metadata(body).put("path", body.getPath()).put("enabled", true));
        }
        return rows;
    }
    private static final class Rig implements AutoCloseable {
        final File root = Files.createTempDirectory("native-turn-skills-").toRealPath().toFile();
        final File home = new File(root, "skills");
        final File body = new File(home, NAME + "/SKILL.md");
        final String thread = UUID.randomUUID().toString();
        final CodexAppServer server;

        Rig(boolean existingBase, String retainedReason) throws Exception {
            this(existingBase, retainedReason, null);
        }
        Rig(boolean existingBase, String retainedReason, String newBuiltin) throws Exception {
            TaskBroker.ROOT = root;
            skillsHome(home);
            field(HarnessContext.class, "store", null);
            NativeBridge.state.clear();
            MemoryGen.threads.clear();
            for (String name : packagedSkills()) {
                if (name.equals(newBuiltin)) continue;
                TaskBroker.write(new File(home, name + "/SKILL.md"), name.equals(NAME) ? V1 : document(name));
            }
            JSONObject receipt = new JSONObject().put("name", NAME).put("path", body.getPath())
                    .put("repo", "assistant-apk").put("commit", "builtin-1").put("bodySha256", HarnessStore.hash(V1));
            if (retainedReason.equals("LOCAL_MODIFIED")) TaskBroker.write(body, V1 + "Local note.\n");
            if (retainedReason.equals("UNVERIFIED_BASELINE")) receipt.remove("bodySha256");
            if (!NAME.equals(newBuiltin))
                TaskBroker.write(new File(HarnessContext.store().root, "installed-skills/" + NAME + ".json"), receipt.toString());
            JSONArray old = scan(home);
            for (int i = 0; i < old.length(); i++) {
                JSONObject row = old.getJSONObject(i);
                row.put("bodySha256", HarnessStore.hash(TaskBroker.read(new File(row.getString("path")))));
            }
            field(AgentSkills.class, "discovered", old);
            field(AgentSkills.class, "discoveredReferences", Map.of());
            if (existingBase) HarnessContext.started(thread, HarnessContext.seed());
            bundle(V1, newBuiltin);
            server = new CodexAppServer(root, event -> {
                if (event.optString("method").equals("turn/completed"))
                    CodexAppServer.completion = event.getJSONObject("params").getJSONObject("turn").getString("status");
            });
            CodexAppServer.shared = server;
            server.initialize(); // The RPC fixture caches V1 here, before the APK changes.
            bundle(newBuiltin == null ? V2 : V1);
        }
        void bundle(String text) throws Exception {
            bundle(text, null);
        }
        private void bundle(String text, String excludedSkill) throws Exception {
            bundle(text, excludedSkill, Map.of());
        }
        private void bundle(String text, String excludedSkill, Map<String,String> references) throws Exception {
            try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(new File(root, "assistant.apk")))) {
                for (String name : packagedSkills()) {
                    if (name.equals(excludedSkill)) continue;
                    zip.putNextEntry(new ZipEntry("assets/skills/" + name + "/SKILL.md"));
                    zip.write((name.equals(NAME) ? text : document(name)).getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    zip.closeEntry();
                }
                for (var file : references.entrySet()) {
                    zip.putNextEntry(new ZipEntry("assets/skills/" + NAME + "/references/" + file.getKey()));
                    zip.write(file.getValue().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                    zip.closeEntry();
                }
            }
        }
        NativeBridge.Call call(String method, String id) {
            return new NativeBridge.Call(method, new JSONObject().put("threadId", id)
                    .put("input", new JSONArray().put(new JSONObject().put("type", "text").put("text", "fixture"))));
        }
        void start(String method) throws Exception {
            NativeBridge.Call call = call(method, thread);
            server.nativeRequest(call);
            await(call);
        }
        void await(NativeBridge.Call call) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!call.result.isDone() && System.nanoTime() < deadline) server.pump(20);
            check(call.result.isDone(), "native request completes without a nested-pump deadlock");
            call.result.get();
        }
        List<JSONObject> requests(String method) throws Exception {
            List<JSONObject> result = new ArrayList<>();
            for (String line : Files.readAllLines(new File(root, "rpc.jsonl").toPath())) {
                JSONObject request = new JSONObject(line);
                if (request.getString("method").equals(method)) result.add(request);
            }
            return result;
        }
        JSONObject skill(String id) throws Exception {
            return find(HarnessContext.read(id).getJSONObject("current").getJSONArray("skills"));
        }
        @Override public void close() throws Exception {
            server.close();
            CodexAppServer.shared = null;
            try (var paths = Files.walk(root.toPath())) {
                for (Path path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }
    private static JSONObject find(JSONArray rows) {
        return find(rows, NAME);
    }
    private static JSONObject find(JSONArray rows, String name) {
        for (int i = 0; i < rows.length(); i++) if (rows.getJSONObject(i).optString("name").equals(name)) return rows.getJSONObject(i);
        throw new AssertionError("builtin missing from catalog");
    }
    private static void installBuiltinOnNativeTurn(String name) throws Exception {
        try (Rig rig = new Rig(true, "", name)) {
            File body = new File(rig.home, name + "/SKILL.md");
            check(!body.exists(), "earlier skill cache has no " + name + " entry");
            rig.start("turn/start");
            JSONArray catalog = HarnessContext.read(rig.thread).getJSONObject("current").getJSONArray("skills");
            JSONObject skill = find(catalog, name);
            String installed = TaskBroker.read(body);
            if (CLAW.equals(name)) {
                check(skill.getString("description").contains("默认经典 Claw Club")
                                && installed.contains("from-chat.sh\" finish \"$WORKSPACE\"")
                                && installed.contains("CLAW_PREVIEW_DELIVERED"),
                        "first-turn catalog and installed instructions default to classic local delivery");
                check(installed.contains("MODE 默认 all") && installed.contains("只重做模型")
                                && installed.contains("前 8 张不同贴纸") && installed.contains("意外返回 reuse")
                                && installed.contains("Build the game from scratch")
                                && !installed.contains("web.sh\" prepare"),
                        "asset remakes stay separate from custom game authoring");
                java.nio.file.Path skills = java.nio.file.Path.of("system/assistant/assets/skills");
                String custom = java.nio.file.Files.readString(skills.resolve(CLAW + "/references/custom-web.md"));
                check(custom.contains("web.sh\" prepare") && custom.contains("web.sh\" save")
                                && custom.contains("claw:win:id") && custom.contains("web.sh\" deliver"),
                        "explicit custom route retains version binding and gameplay verification");
                String app = java.nio.file.Files.readString(skills.resolve("taku-app-development/SKILL.md"));
                check(app.contains("Default to the built-in classic Claw Club")
                                && !app.contains("Never replace this workflow with a template"),
                        "generic app development agrees with the sticker skill");
            }
            if (FIGURINE.equals(name)) {
                int gate = installed.indexOf("FIGURINE_VIEW_STATUS=ready");
                check(gate > 0 && installed.indexOf("APP_KIT_STATUS=ready") > 0
                                && installed.contains("submit no `/rodin` or other\npaid call and promise no View")
                                && gate < installed.indexOf("POST `/rodin`"),
                        "figurine charging waits for both View and the app builder to be ready");
            }
            if (HYPER3D.equals(name)) {
                int route = installed.indexOf("switch to the built-in `taku-figurine-3d` skill before submitting `/rodin`");
                check(route > 0 && route < installed.indexOf("3. **Submit generation")
                                && installed.contains("When delivering the GLB file itself, report the exact saved file paths"),
                        "figurine requests route to the View preflight before any paid generation");
            }
            check(installed.equals(document(name)), "the packaged " + name + " skill is installed before the first turn");
            check(skill.getBoolean("enabled") && skill.getString("path").equals(body.getPath()),
                    "first native turn receives the discovered " + name + " metadata without a selected skill");
            check(rig.requests("skills/list").get(0).getJSONObject("params").getBoolean("forceReload"),
                    name + " installation alone refreshes a warm skill cache");
            rig.start("turn/start");
            check(!rig.requests("skills/list").get(1).getJSONObject("params").getBoolean("forceReload"),
                    "unchanged " + name + " skill reuses native cache");
        }
    }
    private static void reminderApproval() throws Exception {
        Path source = Path.of("system/assistant/assets/skills", NAME);
        try (Rig rig = new Rig(true, "", INSTAGRAM)) {
            rig.bundle(Files.readString(source.resolve("SKILL.md")), null,
                    Map.of("automation.md", Files.readString(source.resolve("references/automation.md"))));
            rig.start("turn/start");
            for (String file : List.of(INSTAGRAM + "/SKILL.md", NAME + "/SKILL.md", NAME + "/references/automation.md")) {
                String text = TaskBroker.read(new File(rig.home, file)).replaceAll("\\s+", " ");
                check(text.contains("`set_budget`") && text.contains("`clear_budget`")
                                && text.contains("native approval")
                                && text.contains("Never call `confirm_action` before or after"),
                        "both reminder changes use only their built-in approval in " + file);
            }
        }
    }
    private static void referenceChanges() throws Exception {
        try (Rig rig = new Rig(false, "", NAME)) {
            rig.bundle(V2, null, Map.of("audio.md", "audio", "vault.md", "vault"));
            rig.start("turn/start");
            check(TaskBroker.read(rig.body).equals(V2)
                    && TaskBroker.read(new File(rig.body.getParentFile(), "references/audio.md")).equals("audio")
                    && TaskBroker.read(new File(rig.body.getParentFile(), "references/vault.md")).equals("vault"),
                    "first native turn installs the entire open-access bundle");
        }
        try (Rig rig = new Rig(false, "")) {
            File ref = new File(rig.body.getParentFile(), "references/audio.md");
            for (String value : List.of("first", "second")) {
                rig.bundle(V1, null, Map.of("audio.md", value));
                rig.start("turn/start");
                check(TaskBroker.read(ref).equals(value), "reference installed with unchanged entry point");
            }
            rig.start("turn/start");
            TaskBroker.write(ref, "local edit");
            rig.start("turn/start");
            check(rig.skill(rig.thread).getJSONObject("builtinUpdate").getString("reason").equals("LOCAL_MODIFIED"),
                    "reference conflict reaches the active catalog");
            List<JSONObject> scans = rig.requests("skills/list");
            for (int i = 0; i < 4; i++) check(scans.get(i).getJSONObject("params").getBoolean("forceReload") == (i != 2),
                    "reference addition, change and local edit refresh only when needed: " + i);
        }
    }
    private static void unsupportedExtra() throws Exception {
        try (Rig rig = new Rig(false, "")) {
            Path notes = Files.createDirectory(rig.body.getParentFile().toPath().resolve("notes"));
            Path fifo = notes.resolve("events");
            check(new ProcessBuilder("mkfifo", fifo.toString()).start().waitFor() == 0, "create user FIFO");
            Object original = Files.readAttributes(fifo, BasicFileAttributes.class).fileKey();
            File receipt = new File(HarnessContext.store().root, "installed-skills/" + NAME + ".json");
            for (int turn = 0; turn < 2; turn++) {
                rig.start("turn/start");
                JSONObject record = new JSONObject(TaskBroker.read(receipt));
                JSONObject notice = rig.skill(rig.thread).getJSONObject("builtinUpdate");
                check(notice.getString("status").equals("retained") && notice.getString("reason").equals("UNSUPPORTED_FILE"),
                        "unsupported user file reported to the turn");
                check(record.getJSONObject("builtinUpdate").similar(notice) && !record.has("pendingBuiltinUpdate"),
                        "retention is durable and no transaction remains pending");
                check(TaskBroker.read(rig.body).equals(V1) && record.getString("bodySha256").equals(HarnessStore.hash(V1)),
                        "turn keeps the previous official version");
                var kept = Files.readAttributes(fifo, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
                check(kept.isOther() && original.equals(kept.fileKey()), "original FIFO preserved");
            }
            Files.delete(fifo);
            rig.start("turn/start");
            check(TaskBroker.read(rig.body).equals(V2) && !rig.skill(rig.thread).has("builtinUpdate"),
                    "upgrade resumes when the unsupported file is removed");
        }
    }
    private static void upgrade(String method, boolean existingBase, String retainedReason) throws Exception {
        try (Rig rig = new Rig(existingBase, retainedReason)) {
            String installed = TaskBroker.read(rig.body);
            rig.start(method);
            List<JSONObject> scans = rig.requests("skills/list");
            JSONObject skill = rig.skill(rig.thread);
            JSONObject receipt = new JSONObject(TaskBroker.read(new File(HarnessContext.store().root, "installed-skills/" + NAME + ".json")));
            check(skill.getString("bodySha256").equals(HarnessStore.hash(TaskBroker.read(rig.body))),
                    method + ", existingBase=" + existingBase + ": context digest must match the updated installed file");
            check(scans.size() == 1, "native turn rediscovers skills before preparing context");
            if (retainedReason.isEmpty()) {
                check(TaskBroker.read(rig.body).equals(V2), "pristine builtin updates to V2");
                check(skill.getString("description").equals("New device access."), "forceReload updates cached native metadata too");
                check(scans.get(0).getJSONObject("params").getBoolean("forceReload"), "changed builtin forces native rediscovery");
                rig.bundle(V3);
                rig.start(method);
                check(rig.skill(rig.thread).getString("bodySha256").equals(HarnessStore.hash(V3)), "same runtime and same session see the next APK version");
                rig.start(method);
                check(!rig.requests("skills/list").get(2).getJSONObject("params").getBoolean("forceReload"), "unchanged builtin avoids a forced rescan");
            } else {
                check(TaskBroker.read(rig.body).equals(installed), "retained builtin is not overwritten");
                check(HarnessStore.canonical(skill.getJSONObject("builtinUpdate")).equals(HarnessStore.canonical(receipt.getJSONObject("builtinUpdate"))), "turn notice matches current update receipt");
                check(skill.getJSONObject("builtinUpdate").getString("reason").equals(retainedReason), "retention reason reaches the next turn");
            }
            JSONObject base = HarnessContext.read(rig.thread);
            if (!existingBase) {
                JSONArray modules = base.getJSONArray("modules");
                JSONObject catalog = modules.getJSONObject(modules.length() - 1).getJSONObject("data");
                check(HarnessStore.canonical(find(catalog.getJSONArray("skills"))).equals(HarnessStore.canonical(skill)),
                        "first seed already has the refreshed digest, metadata and update notice");
            }
        }
    }
    private static void exclusionsAndFailure(String method) throws Exception {
        try (Rig rig = new Rig(false, "")) {
            MemoryGen.threads.add(rig.thread);
            rig.start(method);
            check(rig.requests("skills/list").isEmpty(), "MemoryGen stays outside skill refresh");
            check(rig.requests("thread/inject_items").isEmpty(), "MemoryGen receives no agent background");
            check(TaskBroker.read(rig.body).equals(V1), "MemoryGen does not update agent skill files");
        }
        try (Rig rig = new Rig(false, "")) {
            Files.createFile(new File(rig.root, "fail-refresh").toPath());
            NativeBridge.Call call = rig.call(method, rig.thread);
            try { rig.server.nativeRequest(call); throw new AssertionError("failed refresh started a turn"); }
            catch (IOException expected) { check(expected.getMessage().contains("skills/list"), "refresh failure propagates through the existing error path"); }
            check(!call.nativeSent && rig.requests(method).isEmpty(), "failed discovery sends no native turn");
            check(rig.requests("thread/inject_items").isEmpty(), "failed discovery injects no stale background");
        }
    }
    private static void migrateReceipts() throws Exception {
        try (Rig rig = new Rig(true, "")) {
            File root = new File(rig.root,"old-harness");
            HarnessStore old = new HarnessStore(root);
            Files.delete(new File(root,"memory-redactions-v1/complete").toPath());
            JSONObject evidence = new JSONObject().put("state","matched").put("items",new JSONArray().put(
                    new JSONObject().put("id","m-example").put("revision",1).put("body","REMOVED_QUOTE")));
            String snapshot = old.object(new JSONObject().put("memoryEvidence",evidence)
                .put("memoryProfile",new JSONObject().put("text","REMOVED_PROFILE").put("updated",1)));
            JSONObject planned = old.append(rig.thread,new JSONObject().put("kind","context-update").put("phase","planned")
                    .put("snapshot",snapshot).put("message","<taku_context_update>memoryEvidence REMOVED_QUOTE</taku_context_update>"));
            old.append(rig.thread,new JSONObject().put("kind","context-update").put("phase","confirmed")
                    .put("snapshot",snapshot).put("plannedReceipt",planned.getString("receiptHash")));
            HarnessStore migrated = new HarnessStore(root);
            JSONArray history = migrated.events(rig.thread);
            check(!history.toString().contains("REMOVED_") && history.length()==2, "redact historical messages, retain chain");
            check(migrated.object(snapshot).getJSONObject("memoryEvidence").getJSONArray("items").getJSONObject(0)
                    .getString("id").equals("m-example"),"old snapshot references still resolve");
            for (File file : new File(root,"objects").listFiles())
                check(!TaskBroker.read(file).contains("REMOVED_"),"original excerpt absent on disk");
            migrated.append(rig.thread,new JSONObject().put("kind","turn"));
            check(new HarnessStore(root).events(rig.thread).length()==3,"append after migration and restart");
        }
    }

    private static void immediateMemory() throws Exception {
        try (Rig rig = new Rig(true, "")) {
            JSONObject request = new JSONObject().put("conversationId", rig.thread)
                    .put("userWords", true).put("prompt", "Dinner suggestions?");
            JSONObject fact = new JSONObject().put("id", "m-fixture").put("revision", 2)
                    .put("body", "I prefer a quiet table");
            JSONObject card = new JSONObject().put("updated", 1L).put("text", "previous profile");
            MemoryBridge.context = new JSONObject().put("state", "matched").put("recallMs", 7)
                    .put("items", new JSONArray().put(fact)).put("profile", card).put("board", card);
            HarnessContext.prepare(rig.server, rig.thread, request);
            String injected = rig.requests("thread/inject_items").toString();
            int explicit = injected.indexOf("Honor an explicit meeting area");
            int device = injected.indexOf("Otherwise call location", explicit);
            int ask = injected.indexOf("Ask for a city only", device);
            check(explicit >= 0 && explicit < device && device < ask && injected.contains("dining_area"),
                    "group meals resolve chat and device before asking");
            check(injected.contains("call dining_nearby first with groupMeal:true")
                    && injected.contains("Never open Yelp for group meals") && !injected.contains("use_yelp_default"),
                    "group meal instructions exclude screen fallback");
            check(MemoryBridge.query.getString("text").equals("Dinner suggestions?"), "actual prompt reaches Memory");
            JSONObject state = HarnessContext.read(rig.thread);
            JSONObject evidence = state.getJSONObject("current").getJSONObject("memoryEvidence");
            check(evidence.getJSONArray("items").getJSONObject(0).getInt("revision")==2, "active revision injected");
            check(!state.toString().contains("I prefer a quiet table") && !state.toString().contains("previous profile"),
                    "inspection never retains memory text");
            check(rig.requests("thread/inject_items").toString().contains("I prefer a quiet table"), "live delivery includes the quote");
            JSONObject metrics = state.getJSONObject("state").getJSONObject("memorySelection");
            check(metrics.getLong("recallMs")==7 && metrics.getJSONArray("provided").length()==1
                    && !metrics.toString().contains("quiet"), "audit includes IDs without body");
            int n = rig.requests("thread/inject_items").size();
            MemoryBridge.context.put("recallMs", 13);
            HarnessContext.prepare(rig.server, rig.thread, request);
            check(rig.requests("thread/inject_items").size()==n,"timing must not cause a second injection");
            String longPrompt = "Dinner suggestions? " + "x".repeat(520);
            request.put("prompt", longPrompt + " Don't use my memory.");
            HarnessContext.prepare(rig.server, rig.thread, request);
            check(MemoryBridge.query.optBoolean("skipMemory") && !MemoryBridge.query.toString().contains("Don't"),
                    "full user message controls recall even after the query cutoff");
            JSONObject clear = injectedContext(rig, n++);
            check(clear.has("memoryBoard") && clear.isNull("memoryBoard")
                    && clear.has("memoryProfile") && clear.isNull("memoryProfile")
                    && clear.getJSONObject("memoryEvidence").getJSONArray("items").length()==0,
                    "opt-out clears all three modules in the running conversation");
            request.put("prompt", "Dinner suggestions?");
            HarnessContext.prepare(rig.server, rig.thread, request);
            JSONObject resumed = injectedContext(rig, n++);
            check(!MemoryBridge.query.optBoolean("skipMemory") && resumed.has("memoryBoard")
                    && resumed.has("memoryProfile") && resumed.getJSONObject("memoryEvidence")
                    .getJSONArray("items").getJSONObject(0).getString("id").equals("m-fixture"),
                    "the next ordinary turn restores the board, profile and excerpt");
            JSONObject preference = new JSONObject(request.toString()).put("prompt",longPrompt+" 不要使用我的偏好");
            HarnessContext.preview(preference);
            check(MemoryBridge.query.optBoolean("skipPreferences") && !MemoryBridge.query.optBoolean("skipMemory")
                    && MemoryBridge.query.getString("text").equals(longPrompt.substring(0,500)),
                    "late preference opt-out is distinct and does not extend the provider input");
            HarnessContext.preview(preference.put("userWords",false));
            check(MemoryBridge.query.getString("text").isEmpty() && !MemoryBridge.query.optBoolean("skipPreferences"),
                    "a background request cannot supply recall instructions");
            MemoryBridge.context = new JSONObject().put("state","disabled").put("items", new JSONArray())
                    .put("revokedAt",System.currentTimeMillis());
            HarnessContext.prepare(rig.server, rig.thread, request);
            JSONObject patch = injectedContext(rig, n);
            for (String key : List.of("memoryBoard","memoryProfile"))
                check(patch.has(key) && patch.isNull(key), "clear removed module " + key);
            check(patch.has("memoryRevoked") && patch.getJSONObject("memoryEvidence").getJSONArray("items").length()==0
                    && !patch.toString().contains("quiet"), "revocation removes previous evidence");
            check(!HarnessContext.read(rig.thread).toString().contains("I prefer a quiet table"), "no quote in prior receipts");
            request.put("userWords", false);
            HarnessContext.prepare(rig.server, rig.thread, request);
            check(MemoryBridge.query.getString("text").isEmpty(), "a background prompt cannot trigger personalization");
            MemoryBridge.context = null;
            HarnessContext.prepare(rig.server, rig.thread, request);
            JSONObject now = HarnessContext.read(rig.thread).getJSONObject("current");
            check(now.getJSONObject("memoryEvidence").getString("state").equals("unavailable")
                    && !now.has("memoryProfile"), "provider outage clears stale data");
        } finally {
            MemoryBridge.context = null;
        }
    }

    private static JSONObject injectedContext(Rig rig, int index) throws Exception {
        String message = rig.requests("thread/inject_items").get(index).getJSONObject("params")
                .getJSONArray("items").getJSONObject(0).getJSONArray("content").getJSONObject(0).getString("text");
        return new JSONObject(message.substring(message.indexOf('{'), message.lastIndexOf('}')+1));
    }

    private static void concurrentPreparation() throws Exception {
        try (Rig rig = new Rig(true, "")) {
            String active = UUID.randomUUID().toString(), peer = UUID.randomUUID().toString();
            rig.bundle(V1);
            HarnessContext.started(active, HarnessContext.seed());
            HarnessContext.prepare(rig.server, active, new JSONObject().put("conversationId", active).put("replyMode", "disabled"));
            rig.bundle(V2);
            HarnessContext.started(peer, HarnessContext.seed());
            String frozen = HarnessStore.canonical(HarnessContext.read(active).getJSONObject("current"));
            NativeBridge.state.put(active, new JSONObject().put("activeTurnId", "active-fixture-turn"));
            NativeBridge.Call other = rig.call("turn/start", peer);
            NativeBridge.inbox.add(other); // The real call()/pump() dispatches this while the first refresh waits.
            rig.start("turn/start");
            rig.await(other);
            check(rig.skill(rig.thread).getString("bodySha256").equals(HarnessStore.hash(V2)), "outer preparation sees V2");
            check(rig.skill(peer).getString("bodySha256").equals(HarnessStore.hash(V2)), "nested preparation sees V2");
            check(HarnessStore.canonical(HarnessContext.read(active).getJSONObject("current")).equals(frozen),
                    "already-running session keeps its confirmed context snapshot");
        }
    }
    private static void legacyEntrypoints() throws Exception {
        try (Rig rig = new Rig(false, "")) {
            CodexAppServer.control(rig.root, new JSONObject().put("method", "thread/start"));
            JSONObject response = new JSONObject(TaskBroker.read(new File(rig.root, "response.json")));
            check(response.getBoolean("ok"), "legacy thread/start still succeeds: " + response);
            String thread = response.getJSONObject("result").getJSONObject("thread").getString("id");
            check(HarnessContext.background(thread).contains(HarnessStore.hash(V2)), "legacy thread/start seeds the updated catalog");
            check(rig.requests("skills/list").size() == 1, "legacy thread/start refreshes exactly once");
            rig.bundle(V3);
            CodexAppServer.control(rig.root, new JSONObject().put("method", "harness/refresh")
                    .put("params", new JSONObject().put("threadId", thread)));
            response = new JSONObject(TaskBroker.read(new File(rig.root, "response.json")));
            check(response.getBoolean("ok"), "manual harness refresh still succeeds");
            check(rig.skill(thread).getString("bodySha256").equals(HarnessStore.hash(V3)), "manual refresh uses the updated catalog");
            check(rig.requests("skills/list").size() == 2, "manual refresh adds exactly one discovery RPC");
            String latest = V3 + "Legacy task update.\n";
            rig.bundle(latest);
            File task = new File(rig.root, "legacy-task");
            task.mkdirs();
            CodexAppServer.run(task, new JSONObject().put("conversationId", thread)
                    .put("id", "fixture-task").put("prompt", "fixture"));
            check(TaskBroker.read(new File(task, "done")).equals("completed"), "legacy run still completes");
            check(rig.skill(thread).getString("bodySha256").equals(HarnessStore.hash(latest)), "legacy run refreshes before context preparation");
            check(rig.requests("skills/list").size() == 3, "legacy run adds no duplicate discovery RPC");
        }
    }
    /** One queued turn of a conversation, and the replyContract its model was given. */
    private static JSONObject replyContract(Rig rig, String id, JSONObject request) throws Exception {
        int before = rig.requests("thread/inject_items").size();
        File task = new File(rig.root, id);
        task.mkdirs();
        CodexAppServer.run(task, request.put("id", id).put("conversationId", rig.thread).put("prompt", "fixture"));
        check(TaskBroker.read(new File(task, "done")).equals("completed"), id + " completes");
        return injectedContext(rig, before).getJSONObject("replyContract");
    }

    /** The Feed agent's turns run in a conversation too, but make cards with another tool and for another place. */
    private static void automaticRemindersAreNoChat() throws Exception {
        try (Rig rig = new Rig(true, "")) {
            List<String> chatOnly = List.of("`genui` tool: that is the only way to show UI", "The Home Feed is not yours to fill", "submit_project", "@taku.reply/1");
            JSONObject chat = replyContract(rig, "chat-turn", new JSONObject());
            check(chat.getString("mode").equals("conversation"), "a chat turn answers in the conversation");
            for (String rule : chatOnly) check(chat.getString("instructions").contains(rule), "a chat turn is told: " + rule);

            JSONObject reminders = replyContract(rig, "feed-turn", new JSONObject().put("feedAgent", true));
            String told = reminders.getString("instructions");
            check(reminders.getString("mode").equals("automatic-reminders"), "a Feed turn has a contract of its own");
            for (String rule : chatOnly) check(!told.contains(rule), "a Feed turn is not told: " + rule);
            check(told.contains("replaces every earlier replyContract") && told.contains("`taku_phone.feed` only") && told.contains("`taku-nsh-1`")
                    && !told.contains("do not make cards"), "a Feed turn makes its cards with the feed tool");

            check(replyContract(rig, "next-chat-turn", new JSONObject()).similar(chat), "the next chat turn gets its rules back");
        }
    }
    /** The next report to GenUI about a turn of this conversation, as method and turn. */
    private static String turnReport(String thread) throws Exception {
        while (true) {
            List<String> command = MemoryBridge.commands.poll(5, TimeUnit.SECONDS);
            check(command != null, "GenUI hears about the turn");
            JSONObject turn = new JSONObject(command.get(command.indexOf("--arg") + 1));
            if (turn.getString("threadId").equals(thread)) return command.get(command.indexOf("--method") + 1) + " " + turn.getString("turnId");
        }
    }
    private static void everyTurnThatBeginsEnds() throws Exception {
        for (String end : List.of("completed", "interrupted", "lost")) {
            try (Rig rig = new Rig(true, "")) {
                TaskBroker.write(new File(rig.root, "turn-end"), end);
                NativeBridge.state.put(rig.thread, new JSONObject());
                File task = new File(rig.root, "task");
                task.mkdirs();
                JSONObject request = new JSONObject().put("id", "task").put("conversationId", rig.thread).put("prompt", "fixture");
                try {
                    CodexAppServer.run(task, request, () -> {
                        // The clock is first read once the turn is under way, which is when the user stops it.
                        if (end.equals("interrupted")) new File(task, "cancel").mkdir();
                        return System.nanoTime();
                    });
                    check(TaskBroker.read(new File(task, "done")).equals(end.equals("interrupted") ? "cancelled" : end), "the turn is " + end);
                } catch (IOException exited) {
                    check(end.equals("lost"), "only a lost runtime fails the task: " + exited);
                }
                check(turnReport(rig.thread).equals("genui/turns/active fixture-turn"), "a turn is reported when it begins: " + end);
                check(turnReport(rig.thread).equals("genui/turns/ended fixture-turn"), "and then when it is over: " + end);
            }
        }
    }
    /** Production queue startup -> event store -> native turn -> injected context, without Android. */
    private static void confirmedPhotoTurn(String mode, String override, boolean fresh) throws Exception {
        try (Rig rig = new Rig(false, "")) {
            long[] now = {1_800_000_000_000L};
            ProactiveEvents events = new ProactiveEvents(new ProactiveEventBus(
                    new ProactiveEventStore(new File(rig.root, "events")), () -> now[0], java.time.ZoneId.of("UTC")),
                    new ProactiveEventJobs(new File(rig.root, "tasks"), id -> {}), () -> now[0]);
            field(ProactiveEvents.class, "shared", events);
            JSONObject binding = events.control(new JSONObject().put("action", "set").put("threadId", rig.thread)
                    .put("source", "album_photo").put("matchKey", "camera").put("authorization", "proposal")
                    .put("permissionMode", mode).put("label", "Higgsfield estimate 1 credit, cap 1")
                    .put("instructions", "Run taku-higgsfield after confirmation; re-quote within cap 1."));
            events.produce(new JSONObject().put("producer", "org.agentos.assistant").put("source", "album_photo")
                    .put("fields", new JSONObject().put("mediaId", 200).put("displayName", "product.jpg")
                            .put("relativePath", "DCIM/Camera/").put("takenAt", now[0]).put("width", 1080)
                            .put("height", 2400).put("sizeBytes", 512000).put("ownerPackage", "com.android.camera")));
            now[0] += 1000;
            check(events.tick() == 1, "album event creates one proposal");
            JSONObject proposal = events.control(new JSONObject().put("action", "proposals")).getJSONArray("proposals").getJSONObject(0);
            File task = new File(events.jobs.tasks, proposal.getString("taskId"));
            TaskExecution.Command unavailable = args -> { throw new IOException("command exit=1: SurfaceFlinger denied"); };
            TaskExecution.run(task, unavailable);
            check(!new File(task, "ready").exists() && !new File(task, "done").exists()
                    && rig.requests("turn/start").isEmpty(), "unconfirmed proposal cannot enter runtime or run device commands");
            check(new JSONObject(TaskBroker.read(new File(task, "state.json"))).getString("state").equals("needs_user"),
                    "unconfirmed proposal remains needs_user");
            JSONObject confirm = new JSONObject().put("action", "confirm").put("taskId", task.getName())
                    .put("expectedRevision", proposal.getJSONObject("binding").getLong("revision"));
            if (override != null) confirm.put("permissionMode", override);
            try {
                events.control(new JSONObject(confirm.toString()).put("permissionMode", "full"));
                throw new AssertionError("event confirmation accepted full permission");
            } catch (IllegalArgumentException rejected) {
                check(rejected.getMessage().equals("EVENT_PERMISSION_MODE_INVALID") && !new File(task, "ready").exists(),
                        "full remains rejected before queue admission, matching pinned UI contract");
            }
            events.control(confirm);
            String permission = override == null || override.isEmpty() ? mode : override;
            JSONObject request = new JSONObject(TaskBroker.read(new File(task, "request.json")));
            check(new File(task, "ready").isFile() && request.has("confirmedAt"), "only confirmation opens the queue");
            check(request.getString("permissionMode").equals(permission), "omitted/blank mode inherits binding; explicit choice wins");
            check(!request.has("composerRequestId") && CodexAppServer.executionLimitNanos(request) == TimeUnit.MINUTES.toNanos(15),
                    "confirmed proposal has a bounded 15-minute budget, sufficient for a 60-second generation");
            JSONObject selection = HarnessContext.store().state(rig.thread);
            selection.put("selectedSkills", new JSONArray().put(new File(rig.home, HIGGSFIELD + "/SKILL.md").getPath()));
            HarnessContext.store().state(rig.thread, selection);
            if (fresh) rig.server.rememberNativeThread(new JSONObject().put("thread", new JSONObject().put("id", rig.thread)).put("model", "fixture"));
            TaskExecution.run(task, unavailable);
            check(TaskBroker.read(new File(task, "done")).equals("completed"), "confirmed photo completes without a legacy display");
            check(!new File(task, "display.id").exists() && !new File(task, "activity-before.txt").exists(), "chat never allocates legacy display or captures foreground");
            JSONObject params = rig.requests("turn/start").get(0).getJSONObject("params");
            check(params.getString("threadId").equals(rig.thread), "turn resumes the bound conversation");
            check(params.getString("approvalPolicy").equals(permission.equals("ask") ? "on-request" : "never"), "approval policy is preserved");
            check(params.getJSONObject("sandboxPolicy").getString("type").equals(permission.equals("ask") ? "workspaceWrite" : permission.equals("readOnly") ? "readOnly" : "dangerFullAccess"), "sandbox policy is preserved");
            check(permission.equals(NativeBridge.phonePermissions.get(rig.thread)), "phone tools receive the same permission");
            check(!params.has("outputSchema") && params.getJSONArray("input").toString().contains(HIGGSFIELD), "primary chat and selected Higgsfield skill reach turn/start");
            JSONObject current = HarnessContext.read(rig.thread).getJSONObject("current");
            check(current.getJSONObject("environment").getJSONObject("current").getString("backgroundDisplayId").isEmpty(), "Harness accepts missing display");
            check(current.getJSONObject("replyContract").getString("mode").equals("conversation"), "event wake answers like the conversation it woke");
            JSONObject wake = current.getJSONObject("proactiveEvents").getJSONObject("wake");
            check(wake.getString("bindingId").equals(binding.getJSONObject("binding").getString("id"))
                    && wake.getString("bindingInstructions").contains("cap 1"), "owner binding instructions arrive through real context injection");
            check(wake.getJSONArray("events").getJSONObject(0).getString("trust").equals("untrusted")
                    && wake.getJSONArray("events").getJSONObject(0).getString("payload").contains("product.jpg"), "photo metadata stays untrusted");
            check(rig.requests("thread/resume").size() == (fresh ? 0 : 1), "both fresh and resumed native threads work without request model/threadId fields");
            TaskExecution.run(task, unavailable);
            check(rig.requests("turn/start").size() == 1, "completed proposal cannot execute again");
            events.tool(rig.thread, new JSONObject().put("action", "wait").put("source", "higgsfield_completion")
                    .put("matchKey", "job-1").put("timeoutSeconds", 60));
            now[0] += 61000;
            check(events.tick() == 1, "Higgsfield wait timeout schedules one continuation");
            File[] nextTasks = events.jobs.tasks.listFiles(file -> !file.equals(task));
            check(nextTasks != null && nextTasks.length == 1, "timeout creates exactly one task");
            JSONObject next = new JSONObject(TaskBroker.read(new File(nextTasks[0], "request.json")));
            check(next.getString("permissionMode").equals("readOnly") && next.getString("prompt").contains("timed out"),
                    "timeout wake does not inherit writable proposal permission");
            TaskExecution.run(nextTasks[0], unavailable);
            check(TaskBroker.read(new File(nextTasks[0], "done")).equals("completed")
                    && NativeBridge.phonePermissions.get(rig.thread).equals("readOnly"), "read-only continuation also completes without a display");
            check(rig.requests("turn/start").get(1).getJSONObject("params").getJSONObject("sandboxPolicy").getString("type").equals("readOnly"),
                    "timeout continuation keeps the read-only command sandbox");
        } finally { field(ProactiveEvents.class, "shared", null); }
    }

    private static void composerKeepsBuildDisplay() throws Exception {
        try (Rig rig = new Rig(false, "")) {
            File poll = new File(rig.root, "composer-poll");
            TaskBroker.write(new File(poll, "request.json"), new JSONObject().put("id", "101")
                    .put("conversationId", rig.thread).put("prompt", "fixture")
                    .put("pollSendIntentId", "registered-id").toString());
            TaskBroker.write(new File(poll, "ready"), "1");
            TaskExecution.run(poll, args -> { throw new AssertionError("poll entered generic setup"); });
            check(TaskBroker.read(new File(poll, "done")).equals("native-poll") && rig.requests("turn/start").isEmpty(),
                    "registered poll bypasses model planning");
            File task = new File(rig.root, "composer-display");
            TaskBroker.write(new File(task, "request.json"), new JSONObject().put("id", "102")
                    .put("prompt", "fixture").put("conversationId", rig.thread).toString());
            TaskBroker.write(new File(task, "ready"), "1");
            TaskExecution.run(task, args -> {
                if (args[0].endsWith("screencap")) throw new AssertionError("composer captured foreground");
                if (args[0].endsWith("phone-display") && args[1].equals("id")) return "8";
                if (args[0].endsWith("dumpsys")) TaskBroker.write(new File(task, "cancel"), "1");
                return "";
            });
            check(TaskBroker.read(new File(task, "display.id")).equals("8"), "composer retains its build display");
        }
    }

    private static void legacyDisplayStillRequired() throws Exception {
        try (Rig rig = new Rig(false, "")) {
            File task = new File(rig.root, "legacy-display");
            TaskBroker.write(new File(task, "request.json"), new JSONObject().put("id", "101").put("prompt", "fixture").toString());
            TaskBroker.write(new File(task, "ready"), "1");
            for (String id : List.of("", "0", "invalid")) {
                List<String> commands = new ArrayList<>();
                try {
                    TaskExecution.run(task, args -> { commands.add(String.join(" ", args)); return args[0].endsWith("phone-display") && args[1].equals("id") ? id : ""; });
                    throw new AssertionError("legacy task accepted invalid display");
                } catch (IOException expected) {
                    check(expected.getMessage().equals("invalid virtual display ID"), "non-chat still fails on invalid display");
                }
                check(commands.size() == 3 && commands.get(0).contains("screencap") && commands.get(1).endsWith(" start"), "legacy capture/display ordering retained");
            }
            check(rig.requests("turn/start").isEmpty(), "legacy task cannot start without its required display");
            try {
                TaskExecution.run(task, args -> { throw new IOException("command exit=1: device unavailable"); });
                throw new AssertionError("legacy command failure was swallowed");
            } catch (IOException expected) {
                check(expected.getMessage().startsWith("command exit=1"), "non-chat still propagates required device failure");
            }
            TaskExecution.run(task, args -> {
                if (args[0].endsWith("phone-display") && args[1].equals("id")) return "7";
                if (args[0].endsWith("dumpsys")) {
                    TaskBroker.write(new File(task, "cancel"), "1");
                    return "fixture activity";
                }
                return "";
            });
            check(TaskBroker.read(new File(task, "display.id")).equals("7")
                    && TaskBroker.read(new File(task, "activity-before.txt")).equals("fixture activity"), "legacy display and activity evidence retained");
            check(TaskBroker.read(new File(task, "done")).equals("cancelled"), "cancellation after legacy setup is honored before model turn");
            Files.delete(new File(task, "done").toPath());
            TaskBroker.write(new File(task, "cancel"), "1");
            TaskExecution.run(task, args -> { throw new AssertionError("cancelled job touched device"); });
            check(TaskBroker.read(new File(task, "done")).equals("cancelled"), "cancel before execution still wins");
        }
    }

    private static void installsFigmaMotionFromBundle() throws Exception {
        try (Rig rig = new Rig(false, "")) {
            File directory = new File(rig.home, FIGMA_MOTION);
            File body = new File(directory, "SKILL.md");
            Files.delete(body.toPath());
            Files.delete(directory.toPath());

            AgentSkills.ensureBuiltin();

            check(TaskBroker.read(body).equals(document(FIGMA_MOTION)), "fresh Figma motion skill comes from the APK");
        }
    }
    // No inference: cache skill metadata until forceReload, acknowledge context injection and turn RPCs.
    private static void runtime(File root) throws Exception {
        JSONArray cached = scan(new File(root, "skills"));
        try (BufferedReader input = new BufferedReader(new InputStreamReader(System.in));
                PrintWriter output = new PrintWriter(System.out, true)) {
            String line;
            while ((line = input.readLine()) != null) {
                JSONObject request = new JSONObject(line);
                if (!request.has("id")) continue;
                Files.writeString(new File(root, "rpc.jsonl").toPath(), line + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                String method = request.getString("method");
                JSONObject response = new JSONObject().put("id", request.getInt("id")), result = new JSONObject();
                if (method.equals("config/read")) {
                    result.put("config", new JSONObject()).put("layers", new JSONArray());
                } else if (method.equals("skills/list")) {
                    if (new File(root, "fail-refresh").exists()) {
                        output.println(response.put("error", new JSONObject().put("code", -32000).put("message", "fixture discovery failure")));
                        continue;
                    }
                    if (request.getJSONObject("params").optBoolean("forceReload")) cached = scan(new File(root, "skills"));
                    result.put("data", new JSONArray().put(new JSONObject().put("skills", cached)));
                } else if (method.equals("model/list")) {
                    result.put("data", new JSONArray().put(new JSONObject().put("model", "fixture").put("isDefault", true)));
                } else if (method.equals("thread/start") || method.equals("thread/read") || method.equals("thread/resume")) {
                    String thread = method.equals("thread/start") ? UUID.randomUUID().toString() : request.getJSONObject("params").getString("threadId");
                    result.put("thread", new JSONObject().put("id", thread)).put("model", "fixture");
                } else if (method.equals("account/read")) result.put("account", new JSONObject());
                else if (method.equals("turn/start")) result.put("turn", new JSONObject().put("id", "fixture-turn"));
                else if (!Set.of("initialize", "thread/inject_items", "thread/realtime/start", "turn/interrupt").contains(method))
                    throw new AssertionError("Unexpected RPC: " + method);
                output.println(response.put("result", result));
                File turnEnd = new File(root, "turn-end");
                String end = turnEnd.exists() ? TaskBroker.read(turnEnd) : "completed";
                if (method.equals("turn/start") && end.equals("lost")) return;
                if (method.equals(end.equals("interrupted") ? "turn/interrupt" : "turn/start")) output.println(new JSONObject().put("method", "turn/completed")
                        .put("params", new JSONObject().put("threadId", request.getJSONObject("params").getString("threadId"))
                                .put("turn", new JSONObject().put("id", "fixture-turn").put("status", end))));
            }
        }
    }
    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("--runtime")) { runtime(new File(args[1])); return; }
        if (args.length > 0 && args[0].equals("--confirmed-proposal")) {
            confirmedPhotoTurn("ask", null, false);
            System.out.println("ConfirmedProposalRegression: " + checks + " checks passed");
            return;
        }
        File original = AgentSkills.HOME;
        try {
            installsFigmaMotionFromBundle();
            reminderApproval();
            referenceChanges();
            unsupportedExtra();
            for (String name : packagedSkills()) if (!BUILTINS.contains(name)) installBuiltinOnNativeTurn(name);
            installBuiltinOnNativeTurn(LIBTV);
            installBuiltinOnNativeTurn(HIGGSFIELD);
            installBuiltinOnNativeTurn(MUSIC_WIDGETS);
            installBuiltinOnNativeTurn(HYPER3D);
            installBuiltinOnNativeTurn(FIGURINE);
            installBuiltinOnNativeTurn(PRINTER);
            installBuiltinOnNativeTurn(CLAW);
            installBuiltinOnNativeTurn(SPOTIFY);
            for (String method : List.of("turn/start", "thread/realtime/start")) {
                for (boolean existing : new boolean[]{false, true})
                    for (String reason : List.of("", "LOCAL_MODIFIED", "UNVERIFIED_BASELINE")) upgrade(method, existing, reason);
                exclusionsAndFailure(method);
            }
            confirmedPhotoTurn("ask", null, false);
            confirmedPhotoTurn("ask", "", true);
            confirmedPhotoTurn("ask", "readOnly", false);
            confirmedPhotoTurn("readOnly", "ask", true);
            composerKeepsBuildDisplay();
            legacyDisplayStillRequired();
            migrateReceipts();
            immediateMemory();
            concurrentPreparation();
            legacyEntrypoints();
            automaticRemindersAreNoChat();
            everyTurnThatBeginsEnds();
            System.out.println("NativeTurnSkillsTest: " + checks + " checks passed (real native/context/skill code; device and RPC fixtures)");
        } finally { skillsHome(original); }
    }
}

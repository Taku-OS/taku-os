package org.agentos.lab;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.UUID;
import org.json.JSONObject;

/** One app-private, atomically replaced source of truth, shared by UI and device commands. */
public final class AppBudgetStore {
    private static final Object LOCK = new Object();
    private final File file;
    public AppBudgetStore(File directory) { file = new File(directory, "app-budgets.json"); }
    private JSONObject load() throws Exception {
        if (!file.exists()) return new JSONObject();
        if (file.length() > 131072) throw new IllegalStateException("BUDGET_STORE_TOO_LARGE");
        return new JSONObject(new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8));
    }
    private void save(JSONObject data) throws Exception {
        byte[] bytes=data.toString().getBytes(StandardCharsets.UTF_8);
        if(bytes.length>131072)throw new IllegalStateException("BUDGET_STORE_TOO_LARGE");
        if (!file.getParentFile().isDirectory() && !file.getParentFile().mkdirs()) throw new IllegalStateException("BUDGET_STORE_UNAVAILABLE");
        File temp = File.createTempFile("app-budgets-", ".tmp", file.getParentFile());
        try {
            try (FileOutputStream out = new FileOutputStream(temp)) {
                out.write(bytes); out.getFD().sync();
            }
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temp.toPath()); }
    }
    // Keep existing package rows intact. The reserved key cannot be a valid package name.
    private static final String CLOCK = "_clock";

    public record Snapshot(JSONObject rules, JSONObject clock) {}

    public Snapshot snapshot() throws Exception {
        synchronized (LOCK) {
            JSONObject rules = load();
            JSONObject clock = rules.has(CLOCK) ? rules.getJSONObject(CLOCK) : new JSONObject();
            rules.remove(CLOCK);
            return new Snapshot(rules, clock);
        }
    }

    public void checkpoint(Snapshot snapshot) throws Exception {
        synchronized (LOCK) {
            JSONObject data = load();
            data.put(CLOCK, snapshot.clock());
            save(data);
        }
    }

    public JSONObject get(String pkg) throws Exception {
        synchronized (LOCK) { JSONObject row=load().optJSONObject(pkg);
            if(row==null) throw new IllegalArgumentException("BUDGET_NOT_FOUND"); return row; }
    }

    public static boolean monitoringEnabled(JSONObject row) {
        return row != null && row.optLong("monitoringSince", -1) >= 0;
    }

    private static void dropUsage(JSONObject clock, String pkg) {
        if (pkg.equals(clock.optString("active"))) {
            clock.remove("active");
            clock.remove("sessionMs");
        }
        for (String key : new String[]{"used", "previousUsed"}) {
            JSONObject totals = clock.optJSONObject(key);
            if (totals != null) totals.remove(pkg);
        }
    }

    public JSONObject change(JSONObject in, String mode, boolean confirmed, long now) throws Exception {
        ContentWellbeingPolicy.gate(mode, confirmed);
        String pkg=ContentSignals.usagePackage(in), action=in.getString("action");
        synchronized (LOCK) {
            JSONObject all=load(), old=all.optJSONObject(pkg), row;
            if (!"set_budget".equals(action) && old==null) throw new IllegalArgumentException("BUDGET_NOT_FOUND");
            if (in.has("expectedRevision") && (old==null || !old.getString("revision").equals(in.getString("expectedRevision"))))
                throw new IllegalStateException("BUDGET_REVISION_CHANGED");
            if ("clear_budget".equals(action)) {
                if(old.optBoolean("pausedByTaku")) throw new IllegalStateException("APP_RESUME_REQUIRED");
                all.remove(pkg);
                JSONObject clock = all.optJSONObject(CLOCK);
                if (clock != null) {
                    // Drop observations on cancellation, but retain today's receipt across re-creation.
                    dropUsage(clock, pkg);
                }
                save(all); return new JSONObject().put("cleared",true).put("packageName",pkg);
            }
            if ("set_budget".equals(action)) {
                row=ContentWellbeingPolicy.budget(in);
                if(old!=null && old.optBoolean("pausedByTaku")) throw new IllegalStateException("APP_RESUME_REQUIRED");
                if(old==null && all.length()-(all.has(CLOCK)?1:0)>=32) throw new IllegalArgumentException("BUDGET_LIMIT");
                boolean activated = monitoringEnabled(old);
                row.put("monitoringSince", activated ? old.getLong("monitoringSince") : now);
                JSONObject clock = all.optJSONObject(CLOCK);
                if (old != null && !activated && clock != null) {
                    // A pre-activation interval or receipt is not part of this confirmed rule.
                    dropUsage(clock, pkg);
                    for (String key : new String[]{"sent", "previousSent"}) {
                        JSONObject receipts = clock.optJSONObject(key);
                        if (receipts != null) receipts.remove(pkg);
                    }
                }
            } else throw new IllegalArgumentException("BUDGET_ACTION_INVALID");
            row.put("revision",UUID.randomUUID().toString()).put("updatedAt",now);
            all.put(pkg,row);save(all);return row;
        }
    }
}

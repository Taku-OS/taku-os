package org.agentos.lab;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONObject;

/** Settings and seven-day audit share one source of truth between GUI and open access. */
final class ForegroundStore {
    private static final long RETENTION = 7L * 24 * 60 * 60 * 1000;
    static final Set<String> DEFAULT_DENIED = Set.of(
        "com.android.settings", "com.android.permissioncontroller", "com.google.android.permissioncontroller",
        "com.android.packageinstaller", "com.google.android.packageinstaller", "com.android.managedprovisioning",
        "com.agilebits.onepassword", "com.onepassword.android", "com.x8bit.bitwarden", "com.lastpass.lpandroid",
        "com.dashlane", "keepass2android.keepass2android", "com.paypal.android.p2pmobile", "com.venmo",
        "com.google.android.apps.walletnfcrel", "com.eg.android.AlipayGphone", "com.tencent.mm",
        "com.chase.sig.android", "com.infonow.bofa", "com.wf.wellsfargomobile", "com.citi.citimobile",
        "com.chinatrust.mobilebank", "com.esunbank", "com.cathaybk.mymobibank.android", "com.fubon.aibank", "tw.com.megabank.mobilebank.pre",
        "com.icbc", "com.chinamworld.main", "com.chinamworld.bocmbci", "cmb.pb");
    private final File directory;
    ForegroundStore(File directory) { this.directory = directory; }
    synchronized Set<String> denied() throws Exception {
        File config = new File(directory, "settings.json");
        if (!config.exists()) return new TreeSet<>(DEFAULT_DENIED);
        JSONObject value = new JSONObject(new String(Files.readAllBytes(config.toPath()), StandardCharsets.UTF_8));
        JSONArray list = value.getJSONArray("deniedPackages");
        TreeSet<String> result = new TreeSet<>();
        for (int i=0;i<list.length();i++) result.add(list.getString(i));
        return result;
    }
    synchronized JSONObject configure(JSONArray replacement, String revision) throws Exception {
        if (!settings(null).getString("revision").equals(revision)) throw new IOException("SETTINGS_CHANGED");
        return settings(replacement);
    }
    synchronized JSONObject settings(JSONArray replacement) throws Exception {
        if (replacement != null) {
            if (replacement.length()>500) throw new IOException("INVALID_ARGUMENT");
            TreeSet<String> names = new TreeSet<>();
            for(int i=0;i<replacement.length();i++) {
                String value=replacement.getString(i);
                if(!value.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+")) throw new IOException("INVALID_PACKAGE");
                names.add(value);
            }
            write(new File(directory,"settings.json"), new JSONObject().put("deniedPackages",new JSONArray(names)).toString());
        }
        JSONArray denied = new JSONArray(denied());
        String revision = java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                .digest(denied.toString().getBytes(StandardCharsets.UTF_8)));
        return new JSONObject().put("revision",revision).put("deniedPackages",denied)
                .put("defaultDeniedPackages",new JSONArray(new TreeSet<>(DEFAULT_DENIED))).put("retentionDays",7);
    }
    synchronized void append(long now, String caller, String thread, String action, ForegroundSession.State state,
                             String nodeSummary, String outcome, String screenshotHash) throws Exception {
        prune(now);
        // Explicit field allowlist: never accept arbitrary args, UI text, typed text or image bytes.
        JSONObject row=new JSONObject().put("at",now).put("caller",caller).put("threadId",thread)
                .put("action",action).put("packageName",state==null?"":state.app())
                .put("activity",state==null?"":state.activity()).put("node",nodeSummary)
                .put("outcome",outcome).put("screenshotHash",screenshotHash);
        String day=Instant.ofEpochMilli(now).atZone(ZoneOffset.UTC).toLocalDate().toString();
        File file=new File(directory,"audit-"+day+".jsonl");
        Files.write(file.toPath(),(row+"\n").getBytes(StandardCharsets.UTF_8),
                java.nio.file.StandardOpenOption.CREATE,java.nio.file.StandardOpenOption.APPEND);
        file.setReadable(false,false);file.setWritable(false,false);file.setReadable(true,true);file.setWritable(true,true);
    }
    synchronized JSONArray audit(long now, int limit) throws Exception {
        prune(now);
        java.util.ArrayDeque<JSONObject> rows=new java.util.ArrayDeque<>();
        File[] files=directory.listFiles((d,n)->n.matches("audit-\\d{4}-\\d{2}-\\d{2}\\.jsonl"));
        if(files==null)return new JSONArray();
        java.util.Arrays.sort(files,java.util.Comparator.comparing(File::getName));
        for(File file:files)try(var lines=Files.lines(file.toPath())) {
            var iterator=lines.iterator();while(iterator.hasNext()) {
                JSONObject row=new JSONObject(iterator.next());
                if(row.getLong("at")<=now-RETENTION)continue;
                rows.addLast(row);if(rows.size()>limit)rows.removeFirst();
            }
        }
        return new JSONArray(rows);
    }
    private void prune(long now) throws Exception {
        if(!directory.isDirectory()&&!directory.mkdirs())throw new IOException("AUDIT_UNAVAILABLE");
        directory.setReadable(false,false);directory.setWritable(false,false);directory.setExecutable(false,false);
        directory.setReadable(true,true);directory.setWritable(true,true);directory.setExecutable(true,true);
        File[] files=directory.listFiles((d,n)->n.matches("audit-\\d{4}-\\d{2}-\\d{2}\\.jsonl"));
        if(files==null)return;
        for(File file:files) {
            // Rewrite the boundary day as well; retention is seven days, not eight calendar files.
            StringBuilder kept=new StringBuilder();
            try(var lines=Files.lines(file.toPath())) {
                var iterator=lines.iterator();while(iterator.hasNext()) {
                    String line=iterator.next();
                    if(new JSONObject(line).getLong("at")>now-RETENTION)kept.append(line).append('\n');
                }
            }
            if(kept.isEmpty())Files.delete(file.toPath());
            else if(kept.length()!=file.length())write(file,kept.toString());
        }
    }
    private void write(File file,String text)throws Exception {
        if(!directory.isDirectory()&&!directory.mkdirs())throw new IOException("SETTINGS_UNAVAILABLE");
        File temporary=File.createTempFile("foreground-",".tmp",directory);
        try {
            temporary.setReadable(false,false);temporary.setWritable(false,false);
            temporary.setReadable(true,true);temporary.setWritable(true,true);
            Files.write(temporary.toPath(),text.getBytes(StandardCharsets.UTF_8));
            Files.move(temporary.toPath(),file.toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING);
        }finally{Files.deleteIfExists(temporary.toPath());}
    }
}

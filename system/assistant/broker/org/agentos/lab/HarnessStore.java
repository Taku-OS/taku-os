package org.agentos.lab;

import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

/** Immutable content objects and append-only context receipts; native threads own chat history. */
final class HarnessStore {
    final File root;
    HarnessStore(File root) throws Exception {
        this.root = root;
        root.mkdirs();
        android.system.Os.chown(root.getPath(), 1000, 1000);
        android.system.Os.chmod(root.getPath(), 0700);
        new File(root, "objects").mkdirs();
        new File(root, "threads").mkdirs();
        migrateMemoryObjects();
    }
    static String canonical(Object value) throws Exception {
        if (value instanceof JSONObject) {
            JSONObject object = (JSONObject) value;
            List<String> keys = new ArrayList<>(); object.keys().forEachRemaining(keys::add);
            Collections.sort(keys);
            List<String> fields = new ArrayList<>();
            for (String key : keys) fields.add(JSONObject.quote(key) + ":" + canonical(object.get(key)));
            return "{" + String.join(",", fields) + "}";
        }
        if (value instanceof JSONArray) {
            JSONArray array = (JSONArray) value; List<String> fields = new ArrayList<>();
            for (int i=0;i<array.length();i++) fields.add(canonical(array.get(i)));
            return "[" + String.join(",", fields) + "]";
        }
        if (value == null || value == JSONObject.NULL) return "null";
        return value instanceof String ? JSONObject.quote((String)value) : value.toString();
    }
    static String hash(String text) throws Exception {
        return hash(text.getBytes(StandardCharsets.UTF_8));
    }
    static String hash(byte[] input) throws Exception {
        return hex(MessageDigest.getInstance("SHA-256").digest(input));
    }
    static String hash(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = in.read(buffer)) != -1) digest.update(buffer, 0, count);
        }
        return hex(digest.digest());
    }
    private static String hex(byte[] bytes) {
        StringBuilder out = new StringBuilder(); for(byte b:bytes) out.append(String.format(Locale.ROOT,"%02x",b & 255));
        return out.toString();
    }
    // Audit snapshots never contain the prompt excerpts. Use the existing content
    // identity for profile changes within the same nightly card revision.
    static JSONObject auditSnapshot(JSONObject value) throws Exception {
        JSONObject safe = new JSONObject(value.toString());
        JSONObject evidence = safe.optJSONObject("memoryEvidence");
        if (evidence != null) {
            JSONArray refs = new JSONArray(), items = evidence.optJSONArray("items");
            for (int i = 0; items != null && i < items.length(); i++) {
                JSONObject item = items.getJSONObject(i);
                refs.put(new JSONObject().put("id", item.getString("id")).put("revision", item.getInt("revision")));
            }
            safe.put("memoryEvidence", new JSONObject().put("state", evidence.optString("state")).put("items", refs));
        }
        for (String key : List.of("memoryBoard", "memoryProfile")) {
            JSONObject module = safe.optJSONObject(key);
            if (module != null && module.has("text")) safe.put(key, new JSONObject()
                    .put("updated", module.opt("updated")).put("selection", hash(canonical(module))));
        }
        return safe;
    }

    // Snapshots can be shared across threads. Migrate the object once, including
    // orphaned snapshots, without rewriting a thread's receipt or pending chain.
    // Publish the redacted object and its mapping before unlinking the raw copy.
    private void migrateMemoryObjects() throws Exception {
        File migrated = new File(root, "memory-redactions-v1");
        File finished = new File(migrated, "complete");
        if (finished.isFile()) return;
        migrated.mkdirs();
        File[] objects = new File(root, "objects").listFiles();
        if (objects == null) throw new IOException("Cannot enumerate harness objects");
        for (File file : objects) {
            if (!file.getName().endsWith(".json")) continue;
            String text = TaskBroker.read(file);
            if (!text.contains("memoryEvidence") && !text.contains("memoryProfile") && !text.contains("memoryBoard")) continue;
            JSONObject old = new JSONObject(text);
            if ("context-update".equals(old.optString("kind")) && old.has("message")) old.remove("message");
            JSONObject safe = auditSnapshot(old);
            if (canonical(safe).equals(text)) continue;
            String replacement = object(safe);
            TaskBroker.write(new File(migrated, file.getName()), replacement);
            if (!file.delete()) throw new IOException("Cannot retire raw memory snapshot");
        }
        TaskBroker.write(finished, "1");
    }

    String object(JSONObject value) throws Exception {
        String text = canonical(value), digest = hash(text);
        immutable(new File(root,"objects/"+digest+".json"),text);
        return digest;
    }
    JSONObject object(String digest) throws Exception {
        if (!digest.matches("[a-f0-9]{64}")) throw new IOException("Invalid object hash");
        File file = new File(root,"objects/"+digest+".json");
        if (!file.exists()) {
            digest = TaskBroker.read(new File(root,"memory-redactions-v1/"+digest+".json"));
            if (!digest.matches("[a-f0-9]{64}")) throw new IOException("Invalid redacted object reference");
            file = new File(root,"objects/"+digest+".json");
        }
        String text = TaskBroker.read(file);
        if (!hash(text).equals(digest)) throw new IOException("Context object integrity failure");
        return new JSONObject(text);
    }
    File thread(String id) throws Exception {
        if (!id.matches("[a-f0-9-]{36}")) throw new IOException("Invalid native thread ID");
        File folder = new File(root,"threads/"+id);folder.mkdirs();return folder;
    }
    JSONObject state(String id) throws Exception {
        File file = new File(thread(id),"state.json");
        JSONObject state=file.exists() ? new JSONObject(TaskBroker.read(file)) : new JSONObject().put("sequence",0).put("head","");
        boolean repaired=false;
        for(int count=0;count<10000;count++) {
            int next=state.optInt("sequence")+1;
            File index=new File(thread(id),String.format(Locale.ROOT,"%06d.json",next));if(!index.exists())break;
            String digest=new JSONObject(TaskBroker.read(index)).getString("hash");JSONObject record=object(digest);
            if(record.optInt("sequence")!=next||!record.optString("previousHash").equals(state.optString("head")))throw new IOException("Context journal recovery invalid");
            state.put("sequence",next).put("head",digest);repaired=true;
        }
        if(repaired)TaskBroker.write(file,canonical(state));
        return state;
    }
    void state(String id, JSONObject value) throws Exception {
        TaskBroker.write(new File(thread(id),"state.json"),canonical(value));
    }
    JSONObject append(String id, JSONObject event) throws Exception {
        JSONObject state = state(id);
        JSONObject record = new JSONObject(event.toString());
        int sequence = state.optInt("sequence")+1;
        record.put("sequence",sequence).put("previousHash",state.optString("head"));
        record.put("observedAt",System.currentTimeMillis());
        String digest = object(record);
        immutable(new File(thread(id),String.format(Locale.ROOT,"%06d.json",sequence)),canonical(new JSONObject().put("hash",digest)));
        state.put("sequence",sequence).put("head",digest);state(id,state);
        return record.put("receiptHash",digest);
    }
    JSONArray events(String id) throws Exception {
        JSONArray result = new JSONArray(); JSONObject state=state(id); String previous="";
        for(int n=1;n<=state.optInt("sequence");n++) {
            JSONObject ref=new JSONObject(TaskBroker.read(new File(thread(id),String.format(Locale.ROOT,"%06d.json",n))));
            JSONObject record=object(ref.getString("hash"));
            if(!previous.equals(record.optString("previousHash")))throw new IOException("Context receipt chain invalid");
            previous=ref.getString("hash");
            if(n>state.optInt("sequence")-100)result.put(record.put("receiptHash",previous));
        }
        return result;
    }
    private static void immutable(File file,String text) throws Exception {
        if(file.exists()) {
            if(!TaskBroker.read(file).equals(text))throw new IOException("Immutable context collision");
            return;
        }
        TaskBroker.write(file,text);
    }
}

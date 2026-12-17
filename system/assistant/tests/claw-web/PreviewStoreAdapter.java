package org.agentos.webpreview;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import org.json.JSONObject;

/** Host adapter for the real version store. Android gesture/receipt issuance is simulated. */
public final class PreviewStoreAdapter {
    private final ProjectStore store;
    private final Set<String> delivered = new HashSet<>();
    public boolean gesture, corrupt;
    public JSONObject evidence;
    public String account;
    private final Map<String,String> owners = new HashMap<>();
    public PreviewStoreAdapter(Path dir) { store = new ProjectStore(dir.toFile()); }
    private ProjectStore.Snapshot opened;
    public String[] paths(String project, String rev) throws Exception {
        opened = store.open(project,rev);
        return opened.paths();
    }
    public byte[] read(String path,int offset) throws Exception { return opened.read(path,offset).bytes(); }
    public boolean last(String path,int offset) throws Exception { return opened.read(path,offset).eof(); }
    public JSONObject call(String... args) throws Exception {
        String project = args[1], rev = args[2], key = project+"@"+rev;
        switch (args[0]) {
            case "save" -> {
                Path src = Path.of(args[3]);
                ProjectUpload upload = new ProjectUpload(1000, project, rev.equals("NEW") ? "" : rev, 0);
                try (var paths = Files.walk(src)) {
                    for (Path f : paths.filter(Files::isRegularFile).toList()) {
                        String name = src.relativize(f).toString();
                        int offset = 0;
                        try (InputStream in = Files.newInputStream(f)) {
                            while (offset < Files.size(f)) {
                                byte[] bytes = in.readNBytes(ProjectUpload.CHUNK);
                                upload.append(src.getParent(),name,offset,bytes);
                                offset += bytes.length;
                            }
                        }
                    }
                    Map<String,byte[]> files = new HashMap<>();
                    upload.files.forEach((name,data)->files.put(name,data.toByteArray()));
                    rev = store.save(project, upload.expected, files, upload.blobs);
                } finally { upload.discard(); }
            }
            case "checkout" -> {
                var snapshot = store.open(project, rev);
                Path dest = Files.createDirectory(Path.of(args[3]));
                Files.createDirectory(dest.resolve("claw"));
                for (String path : snapshot.paths()) {
                    try (OutputStream out = Files.newOutputStream(dest.resolve(path), StandardOpenOption.CREATE_NEW)) {
                        int offset = 0;
                        while (true) {
                            var chunk = snapshot.read(path,offset);
                            out.write(chunk.bytes());
                            offset += chunk.bytes().length;
                            if (chunk.eof()) break;
                        }
                    }
                }
                if (corrupt) Files.writeString(dest.resolve("index.html"),"changed");
            }
            case "evidence" -> {
                if (evidence == null) throw new IOException("EVIDENCE_UNAVAILABLE");
                return evidence;
            }
            case "deliver" -> {
                if (!gesture || !rev.equals(store.current(project))) throw new IOException("TOUCH_PREVIEW_REQUIRED");
                delivered.add(key);
            }
            case "bindWeb" -> {
                if (!args[3].equals(account)) throw new IOException("ACCOUNT_CHANGED");
                owners.put(key,account);
            }
            case "receipt" -> {
                if (!delivered.contains(key)) throw new IOException("NOT_DELIVERED");
                if (!account.equals(owners.get(key))) throw new IOException("ACCOUNT_CHANGED");
            }
            default -> throw new AssertionError("unexpected call");
        }
        return new JSONObject().put("project",project).put("revision",rev);
    }
}

package org.agentos.assistant;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.agentos.assistant.ClawJobs.require;

/** Native preview only. All names and bytes come from the immutable host, never an Intent or JavaScript. */
final class ClawPreviewShare {
    private static final int M = 1 << 20;
    private final AtomicBoolean active = new AtomicBoolean();
    record Chunk(byte[] bytes, boolean eof) {}
    interface Store {
        String owner() throws Exception;
        boolean delivered(String project, String revision) throws Exception;
        String[] paths(String project, String revision) throws Exception;
        Chunk read(String project, String revision, String path, int offset) throws Exception;
    }
    interface Review { void open(String owner, String digest, Path zip) throws Exception; }

    private static void copy(Store host, String project, String revision, Path src) throws Exception {
        String[] files = host.paths(project,revision);
        require(files != null && files.length >= 4 && files.length <= 20,"INVALID_SNAPSHOT");
        Files.createDirectory(src.resolve("claw"));
        int assets = 96*M, code = 2*M;
        Set<String> names = new HashSet<>();
        for (String path : files) {
            boolean model = path.matches("claw/[1-8]\\.glb");
            boolean png = path.matches("claw/[1-8]\\.png");
            require(names.add(path) && (model || png || Set.of("index.html", "style.css", "game.js",
                    "claw/manifest.json").contains(path)), "INVALID_FILE");
            int limit = model ? 15*M : png ? 4*M : path.equals("claw/manifest.json") ? 4096 : 2*M;
            int offset = 0;
            try (OutputStream out = Files.newOutputStream(src.resolve(path), StandardOpenOption.CREATE_NEW)) {
                while (true) {
                    Chunk part = host.read(project,revision,path,offset);
                    byte[] data = part.bytes;
                    require(data != null && data.length > 0 && data.length <= 96*1024, "INVALID_CHUNK");
                    offset += data.length;
                    if (model || png) assets -= data.length;
                    else code -= data.length;
                    require(offset <= limit && assets >= 0 && code >= 0, "INVALID_SIZE");
                    out.write(data);
                    if (part.eof) break;
                }
            }
        }
        require(names.contains("claw/1.png") && names.contains("claw/1.glb"), "UNBOUND_CLAW_VERSION");
    }

    void share(String key, Path cache, Store host, Review review) throws Exception {
        require(key != null && key.matches("[a-z][a-z0-9-]{0,47}@[a-f0-9]{64}"), "INVALID_WEB_BINDING");
        require(active.compareAndSet(false,true), "BUSY");
        try {
            String project = key.substring(0,key.indexOf('@'));
            String revision = key.substring(key.indexOf('@')+1);
            String owner = host.owner();
            require(owner != null && owner.matches("[a-f0-9]{64}"), "ACCOUNT_CHANGED");
            require(host.delivered(project,revision), "NOT_DELIVERED");
            Path work = Files.createTempDirectory(cache.toRealPath(),"claw-review-");
            try {
                Path src = Files.createDirectory(work.resolve("src")), zip = work.resolve("web.zip");
                copy(host,project,revision,src);
                String digest = ClawWeb.archiveSnapshot(owner,project,revision,src,zip);
                require(owner.equals(host.owner()), "ACCOUNT_CHANGED");
                review.open(owner,digest,zip);
            } finally {
                try (var paths = Files.walk(work)) {
                    for (var path : paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) Files.deleteIfExists(path);
                }
            }
        } finally { active.set(false); }
    }
}

package org.agentos.assistant;

import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import org.agentos.webpreview.PreviewStoreAdapter;

/** Real local transfer, Android provider and receiving Activity replaced with host adapters. */
final class PreviewShareTest {
    interface Action { void run() throws Exception; }
    static void check(boolean yes) { if (!yes) throw new AssertionError(); }
    static void denied(String expected, Action attempt) throws Exception {
        try { attempt.run(); throw new AssertionError(expected); }
        catch (Exception failure) { if (!expected.equals(failure.getMessage())) throw failure; }
        System.out.println("preview rejected " + expected);
    }

    static void transfer(Path file, String hash) throws Exception {
        CompletableFuture<String> ack = new CompletableFuture<>();
        try (var in=Files.newInputStream(file)) {
            ClawHandoff.serve(in, (int)Files.size(file), true, (port,challenge) -> {
                new Thread(() -> {
                    try (Socket socket = new Socket("127.0.0.1", port)) {
                        socket.setSoTimeout(12000);
                        socket.getOutputStream().write(challenge.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                        DataInputStream data = new DataInputStream(socket.getInputStream());
                        int left = data.readInt();
                        check(left == Files.size(file));
                        var sha=MessageDigest.getInstance("SHA-256");
                        byte[] bytes=new byte[65536];
                        while (left>0) {
                            int n = data.read(bytes,0,Math.min(bytes.length,left));
                            if (n<1) throw new EOFException();
                            sha.update(bytes,0,n);
                            left -= n;
                        }
                        String received=HexFormat.of().formatHex(sha.digest());
                        check(hash.equals(received));
                        socket.getOutputStream().write(1);
                        ack.complete(received);
                    } catch (Throwable error) { ack.completeExceptionally(error); }
                }).start();
            });
        }
        check(hash.equals(ack.get(3,TimeUnit.SECONDS)));
    }

    static void exercise(Path root, PreviewStoreAdapter host, String project, String rev,
                         String next, String expectedHash) throws Exception {
        String key=project+"@"+rev;
        var gate=new ClawPreviewShare();
        Path cache=Files.createDirectory(root.resolve("cache"));
        String owner=host.account;
        class Source implements ClawPreviewShare.Store {
            boolean ordinary, switched, corrupt;
            int owners;
            public String owner() { return switched && ++owners > 1 ? "d".repeat(64) : host.account; }
            public boolean delivered(String p, String r) throws Exception {
                host.call("receipt",p,r);
                return !ordinary;
            }
            public String[] paths(String p,String r) throws Exception { return host.paths(p,r); }
            public ClawPreviewShare.Chunk read(String p,String r,String path,int offset) throws Exception {
                var data=host.read(path,offset);
                if (corrupt && path.equals("index.html") && offset==0) data[0]^=1;
                return new ClawPreviewShare.Chunk(data,host.last(path,offset));
            }
        }
        var src=new Source();
        ClawPreviewShare.Review forbidden=(account,digest,zip)->{ throw new AssertionError("unexpected import"); };
        denied("INVALID_WEB_BINDING",()->gate.share("../"+key,cache,src,forbidden));
        denied("NOT_DELIVERED",()->gate.share(project+"@"+next,cache,src,forbidden));
        src.ordinary=true;
        denied("NOT_DELIVERED",()->gate.share(key,cache,src,forbidden));
        src.ordinary=false;
        host.account="b".repeat(64);
        denied("ACCOUNT_CHANGED",()->gate.share(key,cache,src,forbidden));
        host.account=owner;
        src.switched=true;
        denied("ACCOUNT_CHANGED",()->gate.share(key,cache,src,forbidden));
        src.switched=false;
        src.corrupt=true;
        denied("SNAPSHOT_CHANGED",()->gate.share(key,cache,src,forbidden));
        src.corrupt=false;
        int[] opens={0};
        for (int attempt=0;attempt<2;attempt++) {
            gate.share(key,cache,src,(account,digest,zip)->{
                check(owner.equals(account) && digest.equals(expectedHash));
                denied("BUSY",()->gate.share(key,cache,src,forbidden));
                transfer(zip,digest);
                opens[0]++;
            });
        }
        try(var tree=Files.list(cache)) { check(tree.count()==0 && opens[0]==2); }
        System.out.println("PASS native preview export of original delivered revision after edit: two loopback imports match Agent ZIP "+expectedHash);
    }
}

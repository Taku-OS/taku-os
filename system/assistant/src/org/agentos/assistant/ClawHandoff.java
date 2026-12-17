package org.agentos.assistant;

import java.net.*;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Deliver one verified local HTML export to the installed preview app. Never publishes. */
public final class ClawHandoff {
    static final String APP = "ai.taku.lab.claw";
    static final int MAX = 136314880;
    static final Pattern USER_APP = Pattern.compile("package:" + Pattern.quote(APP) + "\\s+uid:(1[0-9]{4})");

    private static final class Failure extends IOException {
        Failure(String code) { super(code); }
    }

    private static void check(boolean ok, String code) throws Failure {
        if (!ok) throw new Failure(code);
    }

    private static String hex(byte[] data) {
        StringBuilder text = new StringBuilder(data.length * 2);
        for (byte value : data) text.append(Integer.toHexString((value & 255) + 256).substring(1));
        return text.toString();
    }

    private static byte[] read(Path file, int max) throws IOException {
        check(file.equals(file.toRealPath()) && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS), "INVALID_FILE");
        long size = Files.size(file);
        check(size > 0 && size <= max, "INVALID_SIZE");
        byte[] data = new byte[(int) size];
        try (DataInputStream in = new DataInputStream(Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS))) {
            in.readFully(data);
            check(in.read() == -1, "FILE_CHANGED");
        }
        return data;
    }

    static byte[] load(Path dir, String digest) throws Exception {
        check(dir.equals(dir.toRealPath()) && Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS), "INVALID_DIR");
        String sha = new String(read(dir.resolve("artifact.sha256"), 65), StandardCharsets.US_ASCII);
        String owner = new String(read(dir.resolve("owner"), 65), StandardCharsets.US_ASCII);
        check(sha.equals(digest + "\n") && owner.matches("[a-f0-9]{64}\\n"), "INVALID_RECEIPT");
        byte[] html = read(dir.resolve("game.html"), MAX);
        check(hex(MessageDigest.getInstance("SHA-256").digest(html)).equals(digest), "INVALID_DIGEST");
        return html; // Send precisely the bytes hashed above, never re-open the export.
    }

    static int packageUid(String output) throws Failure {
        int uid = -1;
        for (String line : output.split("\n")) {
            Matcher match = USER_APP.matcher(line.trim());
            if (!match.matches()) continue;
            check(uid == -1, "PACKAGE_AMBIGUOUS");
            uid = Integer.parseInt(match.group(1));
        }
        check(uid >= 0, "PACKAGE_UNAVAILABLE");
        return uid;
    }

    private static String command(String error, String... args) throws Exception {
        Process p = new ProcessBuilder(args).redirectErrorStream(true).start();
        try (InputStream output = p.getInputStream()) {
            check(p.waitFor(7, TimeUnit.SECONDS) && p.exitValue() == 0, error);
            byte[] data = output.readNBytes(16385);
            check(data.length <= 16384, error);
            return new String(data, StandardCharsets.UTF_8);
        } finally {
            if (p.isAlive()) p.destroyForcibly();
        }
    }

    static void transfer(String challenge, byte[] game, OutputStream out, InputStream in) throws IOException {
        send(challenge, new ByteArrayInputStream(game), game.length, out, in);
    }

    private static void send(String challenge, InputStream game, int length, OutputStream out, InputStream in)
            throws IOException {
        byte[] reply = new byte[64];
        new DataInputStream(in).readFully(reply);
        check(MessageDigest.isEqual(reply,challenge.getBytes(StandardCharsets.US_ASCII)), "PEER_REJECTED");
        DataOutputStream data = new DataOutputStream(out);
        data.writeInt(length);
        check(game.transferTo(data) == length, "FILE_CHANGED");
        data.flush();
        check(in.read() == 1, "IMPORT_NOT_ACKNOWLEDGED");
    }

    static void run(String[] args) throws Exception {
        check(args.length == 2 && args[0].matches("/data/local/agentos/work/claw[.][A-Za-z0-9]{8}")
                && args[1].matches("[a-f0-9]{64}"), "INVALID_ARGUMENT");
        Path ws = Path.of(args[0]);
        String owner = ClawIdentity.current();
        check(ClawJobs.text(ws.resolve("owner")).equals(owner), "ACCOUNT_CHANGED");
        byte[] game = load(ws, args[1]);
        try (InputStream template = new ByteArrayInputStream(read(Path.of(
                "/data/local/agentos/home/.codex/skills/taku-sticker-claw/scripts/game/shell.html"), 1048576))) {
            ClawDocument.copy(new ByteArrayInputStream(game),template,OutputStream.nullOutputStream(),args[1],()->{});
        }
        launch(owner, args[1], new ByteArrayInputStream(game), game.length, false);
    }

    static void bindWeb(String project, String revision, String owner) throws Exception {
        String result = command("BIND_FAILED", "/system/bin/content", "call", "--user", "0",
                "--uri", "content://org.agentos.assistant.claw", "--method", "bindWeb",
                "--arg", project + "@" + revision, "--extra", "owner:s:" + owner).trim();
        check(!result.contains("preview=ACCOUNT_CHANGED"), "ACCOUNT_CHANGED");
        check(result.equals("Result: Bundle[{preview=BOUND}]"), "BIND_FAILED");
    }

    static void launch(String owner, String sha, InputStream source, int size, boolean web) throws Exception {
        check(size > 0 && size <= MAX && owner.matches("[a-f0-9]{64}") && sha.matches("[a-f0-9]{64}"),
                "INVALID_ARGUMENT");
        packageUid(command("PACKAGE_QUERY_FAILED", "/system/bin/cmd", "package", "list",
                "packages", "-U", "--user", "0", APP));
        serve(source, size, web, (port,channel) -> {
            String result = command("LAUNCH_FAILED", "/system/bin/content", "call", "--user", "0",
                    "--uri", "content://org.agentos.assistant.claw", "--method", web ? "previewWeb" : "preview", "--arg", sha,
                    "--extra", "port:i:" + port, "--extra", "owner:s:" + owner,
                    "--extra", "channel:s:" + channel).trim();
            check(!result.contains("preview=PERMISSION_REQUIRED"), "PREVIEW_PERMISSION_REQUIRED");
            check(!result.contains("preview=ACCOUNT_CHANGED"), "ACCOUNT_CHANGED");
            check(!result.contains("preview=UNTRUSTED"), "PREVIEW_UNTRUSTED");
            check(result.equals("Result: Bundle[{preview=OPENED}]"), "LAUNCH_FAILED");
        });
    }

    interface Opener { void open(int port, String channel) throws Exception; }

    // The preview button runs in Assistant and never needs a subprocess or a shell identity.
    static void serve(InputStream source, int size, boolean web, Opener target) throws Exception {
        check(size > 0 && size <= MAX, "INVALID_SIZE");
        byte[] nonce = new byte[32];
        new SecureRandom().nextBytes(nonce);
        String channel = hex(nonce);
        try (ServerSocket listener = new ServerSocket(0,4,InetAddress.getByName("127.0.0.1"))) {
            target.open(listener.getLocalPort(),channel);
            listener.setSoTimeout(16000);
            try (Socket socket = listener.accept()) {
                check(socket.getInetAddress().isLoopbackAddress(),"PEER_REJECTED");
                socket.setSoTimeout(web ? 45000 : 15000);
                Thread timer = new Thread(() -> {
                    try {
                        Thread.sleep(60000);
                        socket.close();
                    } catch (InterruptedException | IOException done) { /* completed or closed */ }
                });
                timer.setDaemon(true);
                timer.start();
                try { send(channel, source, size, socket.getOutputStream(), socket.getInputStream()); }
                finally { timer.interrupt(); }
            }
        }
    }

    public static void main(String[] args) {
        // A separate app_process runs only this request. Cover stalled writes and blocked native calls.
        Thread deadline = new Thread(() -> {
            try {
                Thread.sleep(48000);
                System.err.println("CLAW_HANDOFF_FAILED TIMEOUT");
                Runtime.getRuntime().halt(2);
            } catch (InterruptedException done) { /* normal completion */ }
        });
        deadline.setDaemon(true);
        deadline.start();
        try {
            run(args);
            System.out.println("CLAW_PREVIEW_DELIVERED");
        } catch (Exception | OutOfMemoryError problem) {
            String code = problem instanceof Failure ? problem.getMessage() : problem.getClass().getSimpleName();
            System.err.println("CLAW_HANDOFF_FAILED " + code);
            System.exit(1);
        } finally {
            deadline.interrupt();
        }
    }
}

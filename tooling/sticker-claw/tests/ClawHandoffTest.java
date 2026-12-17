package org.agentos.assistant;
import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Arrays;

public final class ClawHandoffTest {
    interface Operation { void run() throws Exception; }
    static void rejected(Operation operation) throws Exception {
        try { operation.run(); throw new AssertionError("unsafe input accepted"); }
        catch (IOException expected) {}
    }
    static void check(boolean ok) { if (!ok) throw new AssertionError(); }
    static ByteArrayInputStream ack(int value) { return new ByteArrayInputStream(("a".repeat(64)+(char)value).getBytes()); }
    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]).toRealPath();
        Path file = dir.resolve("game.html"), id = dir.resolve("owner"), sum = dir.resolve("artifact.sha256");
        byte[] data = "<html>checked</html>".getBytes();
        String sha = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        Files.writeString(id, "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\n");
        Files.writeString(sum, sha + "\n");
        Files.write(file, data);
        check(Arrays.equals(data, ClawHandoff.load(dir, sha)));
        rejected(() -> ClawHandoff.run(new String[]{"/sdcard/claw.12345678", sha}));
        rejected(() -> ClawHandoff.run(new String[]{"/data/local/agentos/work/claw.12345678", "bad"}));
        rejected(() -> ClawHandoff.run(new String[]{"/data/local/agentos/work/claw.12345678/../claw.12345678", sha}));
        rejected(() -> ClawHandoff.load(dir, "0".repeat(64)));
        Files.writeString(id, "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaX");
        rejected(() -> ClawHandoff.load(dir, sha));
        Files.writeString(id, "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\n");
        Files.writeString(file, "tampered");
        rejected(() -> ClawHandoff.load(dir, sha));
        Files.delete(file);
        Files.createSymbolicLink(file, Files.write(dir.resolve("same.html"),data));
        rejected(() -> ClawHandoff.load(dir, sha));
        String valid = "package:ai.taku.lab.claw uid:10900\n";
        String clone = "package:ai.taku.lab.claw.clone uid:10901\n";
        check(ClawHandoff.packageUid(clone + valid) == 10900);
        rejected(() -> ClawHandoff.packageUid(clone));
        rejected(() -> ClawHandoff.packageUid(valid + valid));
        rejected(() -> ClawHandoff.packageUid(valid.replace("10900", "110900")));
        rejected(() -> ClawHandoff.packageUid(valid.replace("10900", "1000")));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        rejected(() -> ClawHandoff.transfer("b".repeat(64), data, out, ack(1)));
        check(out.size() == 0);
        ClawHandoff.transfer("a".repeat(64), data, out, ack(1));
        DataInputStream stream = new DataInputStream(new ByteArrayInputStream(out.toByteArray()));
        check(stream.readInt() == data.length && Arrays.equals(stream.readAllBytes(), data));
        rejected(() -> ClawHandoff.transfer("a".repeat(64), data, out, ack(0)));
        rejected(() -> ClawHandoff.transfer("a".repeat(64), data, out, InputStream.nullInputStream()));
        System.out.println("OK: export receipt, hash, symlink rejection, package name, one-shot proof, framing, ACK and EOF");
    }
}

// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.camera.effect;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.os.SystemClock;
import android.system.Os;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Executes the COMPLETE production relay; only Android endpoints are doubles. */
public final class CloudRelayPublicationHostTest {
    private static final String TOKEN = String.format("%032x", 0x5ab68cd1L);
    private static final int RAW = 0xff00ff00, A = 0xffe02020, B = 0xff2020e0, C = 0xffe0c020;
    private static int assertions;
    private final CloudFrameRelay relay;
    private final Path directory;
    private final Bitmap target = solid(RAW);

    private CloudRelayPublicationHostTest(Path root) throws Exception {
        Files.createDirectory(root, PosixFilePermissions.asFileAttribute(CloudFrameRelay.DIR_MODE));
        relay = new CloudFrameRelay(root.toFile());
        ScheduledExecutorService worker = (ScheduledExecutorService) get("worker");
        worker.shutdownNow();
        check(worker.awaitTermination(2, TimeUnit.SECONDS), "automatic polling stopped for deterministic steps");
        directory = root.resolve("cloud-relay");
        Files.createDirectory(directory, PosixFilePermissions.asFileAttribute(CloudFrameRelay.DIR_MODE));
        write("session.properties", "session=" + TOKEN + "\nexpiresElapsedMs=100000\n");
        poll(); selectSource(7);
    }
    private Object get(String name) throws Exception {
        Field field = CloudFrameRelay.class.getDeclaredField(name); field.setAccessible(true); return field.get(relay);
    }
    private void set(String name, Object value) throws Exception {
        Field field = CloudFrameRelay.class.getDeclaredField(name); field.setAccessible(true); field.set(relay, value);
    }
    private Object invoke(String name, Class<?>[] parameters, Object... arguments) throws Exception {
        Method method = CloudFrameRelay.class.getDeclaredMethod(name, parameters); method.setAccessible(true);
        try { return method.invoke(relay, arguments); }
        catch (InvocationTargetException failure) {
            if (failure.getCause() instanceof Exception) throw (Exception) failure.getCause();
            throw failure;
        }
    }
    private void poll() throws Exception { invoke("poll", new Class<?>[0]); }
    private void write(String name, String text) throws Exception { write(name, text.getBytes(StandardCharsets.UTF_8)); }
    private void write(String name, byte[] bytes) throws Exception {
        invoke("atomic", new Class<?>[]{String.class, byte[].class}, name, bytes);
    }
    private void selectSource(long generation) throws Exception {
        Class<?> type = Class.forName("org.taku.camera.effect.CloudFrameRelay$Source");
        Constructor<?> constructor = type.getDeclaredConstructors()[0]; constructor.setAccessible(true);
        set("identity", constructor.newInstance(get("session"), 1, 4, 0, generation));
        touchSource();
    }
    private void touchSource() throws Exception { set("lastSourceMs", SystemClock.elapsedRealtime()); }
    private static Bitmap solid(int color) {
        Bitmap result = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888);
        new Canvas(result).drawColor(color); return result;
    }
    private static byte[] jpeg(int color) {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        check(solid(color).compress(Bitmap.CompressFormat.JPEG, 80, output), "synthetic JPEG encoded");
        return output.toByteArray();
    }
    private static String digest(byte[] bytes) throws Exception {
        byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
        StringBuilder text = new StringBuilder();
        for (byte value : hash) text.append(String.format(java.util.Locale.ROOT, "%02x", value & 255));
        return text.toString();
    }
    private void metadata(long sequence, long receivedMs, long generation, byte[] bytes) throws Exception {
        write("remote.json", new JSONObject().put("session", TOKEN).put("sequence", sequence)
                .put("camera", 1).put("sourceStream", 4).put("generation", generation)
                .put("receivedElapsedMs", receivedMs).put("jpegSha256", digest(bytes)).toString());
    }
    private void accept(long sequence, long receivedMs, int color) throws Exception {
        byte[] bytes = jpeg(color); write("remote.jpg", bytes); metadata(sequence, receivedMs, 7, bytes); poll();
        cloud(color, "complete frame accepted");
    }
    private void cloud(int expected, String message) throws Exception {
        new Canvas(target).drawColor(RAW);
        Object accepted = get("latest");
        Field timestamp = accepted.getClass().getDeclaredField("receivedMs"); timestamp.setAccessible(true);
        long remainingMs = 1000 - Math.max(0, SystemClock.elapsedRealtime() - timestamp.getLong(accepted));
        long before = System.nanoTime();
        long deadline = relay.applyLatestValidUntilNs(target, 1, 4, 0, 7);
        long after = System.nanoTime();
        check(deadline > 0, message + ": cloud replaces raw");
        check(deadline >= before + remainingMs * 1_000_000L && deadline <= after + remainingMs * 1_000_000L,
                message + ": native expiry uses original accepted time without refreshing TTL");
        int actual = target.getPixel(8, 8);
        for (int shift : new int[]{0, 8, 16})
            check(Math.abs(((actual >> shift) & 255) - ((expected >> shift) & 255)) < 8, message + ": expected cloud pixels");
    }
    private void fallback(String message) {
        new Canvas(target).drawColor(RAW);
        check(relay.applyLatestValidUntilNs(target, 1, 4, 0, 7) == 0, message + ": no native cache deadline");
        check(!relay.applyLatest(target, 1, 4, 0, 7), message + ": cloud rejected");
        check(target.getPixel(8, 8) == RAW, message + ": original destination retained");
    }
    private static void check(boolean value, String message) {
        assertions++;
        if (!value) throw new AssertionError(message);
    }
    private void publicationRaces() throws Exception {
        accept(1, 10000, A);
        Object accepted = get("latest");
        byte[] b = jpeg(B), c = jpeg(C);
        SystemClock.setElapsedRealtime(10040); touchSource();
        write("remote.jpg", b); poll(); cloud(A, "B image is visible before its metadata");
        check(get("latest") == accepted, "same sequence cannot renew accepted frame");

        metadata(2, 10040, 7, b);
        // Writer advances the image again before the poll observes B's metadata.
        write("remote.jpg", c); poll(); cloud(A, "C interrupts the B pair publication");
        check(get("latest") == accepted, "digest mismatch retains original accepted timestamp");
        for (int index = 1; index <= 8; index++) {
            SystemClock.setElapsedRealtime(10040 + index * 40); touchSource();
            poll(); cloud(A, "ongoing pair mismatch does not alternate with original clothing");
            check(get("latest") == accepted, "rejected candidates never refresh old TTL");
        }
        write("remote.jpg", b); poll(); cloud(B, "complete B pair is eventually accepted");
        metadata(3, 10360, 7, c); poll(); cloud(B, "new metadata with previous JPEG retains B");
        write("remote.jpg", c); poll(); cloud(C, "complete C pair replaces B");

        Object cAccepted = get("latest");
        SystemClock.setElapsedRealtime(10400); touchSource();
        byte[] interrupted = new byte[]{(byte) 255, (byte) 216, 0};
        write("remote.jpg", interrupted); metadata(4, 10400, 7, interrupted);
        poll(); cloud(C, "bounded decode failure retains C");
        Files.delete(directory.resolve("remote.jpg"));
        poll(); cloud(C, "missing image during replacement retains C");
        Files.delete(directory.resolve("remote.json"));
        poll(); cloud(C, "missing candidate metadata retains C");
        write("remote.json", "{incomplete");
        poll(); cloud(C, "malformed candidate metadata retains C");
        check(get("latest") == cAccepted, "I/O and decode rejection keep original lifetime");

        SystemClock.setElapsedRealtime(11360); touchSource(); poll(); cloud(C, "original accepted frame reaches TTL boundary");
        SystemClock.setElapsedRealtime(11361); touchSource(); poll();
        check(get("latest") == null, "continuous invalid candidates expire at original TTL");
        fallback("expired accepted image cannot persist indefinitely");
    }
    private void safetyInvalidation() throws Exception {
        SystemClock.setElapsedRealtime(12000); touchSource(); accept(5, 12000, A);
        byte[] b = jpeg(B);
        metadata(6, 10999, 7, b); poll();
        fallback("explicitly stale metadata invalidates cloud immediately");

        accept(6, 12000, B);
        metadata(7, 12000, 8, b); poll();
        fallback("candidate generation identity mismatch invalidates cloud");
        accept(7, 12000, B);
        // The actual source selection path changes identity and clears old pixels.
        relay.offerSource(solid(RAW), 1, 4, 0, 8, 0);
        fallback("actual source generation switch clears old pixels before poll");
        poll(); fallback("old generation metadata cannot republish cloud");

        selectSource(7); accept(8, 12000, A);
        SystemClock.setElapsedRealtime(12751); poll();
        fallback("silent source invalidates retained cloud inside remote TTL");
        SystemClock.setElapsedRealtime(13000); touchSource(); accept(9, 13000, C);
        write("session.properties", "malformed control"); poll();
        fallback("invalid control immediately disables accepted cloud");
        check(get("session") == null, "malformed control is OFF");

        write("session.properties", "session=" + TOKEN + "\nexpiresElapsedMs=100000\n");
        poll(); selectSource(7); accept(1, 13000, C);
        Files.delete(directory.resolve("session.properties")); poll();
        fallback("explicit stop immediately disables accepted cloud");
        check(get("latest") == null && get("session") == null, "stop clears both session and accepted image");
    }
    private static void pixelMailboxes(Path root) throws Exception {
        Os.pixelRoot = Files.createDirectory(root);
        Files.setAttribute(root, "unix:mode", 0750);
        Path source = Files.createDirectory(root.resolve("source"));
        Files.setAttribute(source, "unix:mode", 02770);
        Path returns = Files.createDirectory(root.resolve("return"));
        Files.setAttribute(returns, "unix:mode", 02770);
        Path lease = Files.createDirectory(root.resolve("lease"));
        Files.setAttribute(lease, "unix:mode", 0750);
        Path control = lease.resolve("session.properties");
        try (CloudFrameRelay pixel = new CloudFrameRelay(root.toFile(), true, root)) {
            Field workerField = CloudFrameRelay.class.getDeclaredField("worker");
            workerField.setAccessible(true);
            var worker = (ScheduledExecutorService) workerField.get(pixel);
            worker.shutdownNow();
            check(worker.awaitTermination(2, TimeUnit.SECONDS), "Pixel automatic polling stopped");
            Method poll = CloudFrameRelay.class.getDeclaredMethod("poll");
            poll.setAccessible(true);
            Method write = CloudFrameRelay.class.getDeclaredMethod("atomic", String.class, byte[].class);
            write.setAccessible(true);
            poll.invoke(pixel);
            check(!pixel.wantsUnfilteredInput(), "missing Pixel lease keeps local effects");
            Files.writeString(control, "session=" + TOKEN + "\nexpiresElapsedMs=100000\n");
            Files.setAttribute(control, "unix:mode", 0644);
            poll.invoke(pixel);
            check(!pixel.wantsUnfilteredInput(), "world-readable lease rejected");
            Files.setAttribute(control, "unix:mode", 0640);
            Os.foreignOwner = control;
            poll.invoke(pixel);
            check(!pixel.wantsUnfilteredInput(), "ordinary UID lease rejected");
            Os.foreignOwner = null;
            Os.wrongContext = control;
            poll.invoke(pixel);
            check(!pixel.wantsUnfilteredInput(), "generic SELinux label rejected");
            Os.wrongContext = null;
            poll.invoke(pixel);
            check(pixel.wantsUnfilteredInput(), "typed system lease enables original-color session");
            write.invoke(pixel, "source.jpg", new byte[]{1});
            write.invoke(pixel, "source.json", ("{\"session\":\"" + TOKEN + "\"}").getBytes(StandardCharsets.UTF_8));
            check(Files.getPosixFilePermissions(source.resolve("source.jpg")).equals(
                    PosixFilePermissions.fromString("rw-r-----")), "source file is shared read-only with broker");
            try {
                write.invoke(pixel, "remote.jpg", new byte[]{2});
                throw new AssertionError("effect may not publish broker-owned frames");
            } catch (InvocationTargetException expected) {
                check(expected.getCause() instanceof IllegalArgumentException, "effect cannot write return mailbox");
            }
            Files.delete(control);
            poll.invoke(pixel);
            check(!pixel.wantsUnfilteredInput() && !Files.exists(source.resolve("source.jpg")),
                    "lease stop restores local processing and cleans owned source");
        }
    }
    public static void main(String[] args) throws Exception {
        SystemClock.setElapsedRealtime(10000);
        CloudRelayPublicationHostTest test = new CloudRelayPublicationHostTest(Path.of(args[0]));
        try { test.publicationRaces(); test.safetyInvalidation(); }
        finally { test.relay.close(); }
        pixelMailboxes(Path.of(args[0]).resolveSibling("pixel"));
        System.out.println("PASS " + assertions + " assertions: production poll/applyLatest publication races, bounded retention and safety invalidation");
    }
}

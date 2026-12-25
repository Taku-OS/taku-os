package org.agentos.assistant;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.imageio.ImageIO;
import org.json.JSONObject;

/** Real store publication with a host MediaProvider boundary, including rollback and exact readback. */
public final class CameraStoreTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Work { void run() throws Exception; }
    private static void fails(String code, Work work) throws Exception {
        try { work.run(); throw new AssertionError("Expected " + code); }
        catch (IOException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    private static final class Resolver extends ContentResolver {
        Object[] row;
        byte[] bytes;
        int inserts, deletes;
        String fail = "";
        final CountDownLatch writing = new CountDownLatch(1), resume = new CountDownLatch(1);
        String path;
        @Override public Uri insert(Uri uri, ContentValues values) {
            check(uri.toString().equals("content://media/external/images/media"), "Shared Photos MediaStore collection");
            check(values.get("is_pending").equals(1) && values.get("mime_type").equals("image/jpeg"), "New JPEG stays pending");
            path = values.get("relative_path").toString();
            check(path.equals("DCIM/Camera") || path.equals("Pictures/Taku"), "Exact approved destination");
            if (fail.equals("insert")) return null;
            inserts++;
            row = new Object[]{42L, values.get("_display_name"), path + "/", values.get("mime_type"), 0L,
                    values.get("width"), values.get("height"), values.get("datetaken"), 0, 1};
            return ContentUris.withAppendedId(uri, 42);
        }
        @Override public OutputStream openOutputStream(Uri uri) {
            check(ContentUris.parseId(uri) == 42 && row[9].equals(1), "Only write the exact pending row");
            if (fail.equals("slow")) {
                writing.countDown();
                try {
                    if (!resume.await(5, TimeUnit.SECONDS)) throw new AssertionError("Slow save not released");
                } catch (InterruptedException cancelled) { Thread.currentThread().interrupt(); }
            }
            if (fail.equals("output")) return null;
            if (fail.equals("write")) return new OutputStream() { @Override public void write(int value) throws IOException { throw new IOException("disk full"); } };
            return new ByteArrayOutputStream() {
                @Override public void close() { bytes = toByteArray(); row[4] = (long) bytes.length; }
            };
        }
        @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
            check(ContentUris.parseId(uri) == 42 && values.get("is_pending").equals(0) && bytes != null, "Publish only after output closes");
            if (fail.equals("update")) return 0;
            row[9] = 0;
            switch (fail) {
                case "id" -> row[0] = 43L;
                case "path" -> row[2] = "Pictures/Elsewhere/";
                case "mime" -> row[3] = "image/png";
                case "size" -> row[4] = (long) bytes.length - 1;
                case "width" -> row[5] = 1;
                case "height" -> row[6] = 1;
                case "trash" -> row[8] = 1;
                case "pending" -> row[9] = 1;
                case "rotated" -> { Object width = row[5]; row[5] = row[6]; row[6] = width; }
                default -> { }
            }
            return 1;
        }
        @Override public Cursor query(Uri uri, String[] columns, String selection, String[] args, String order) {
            check(ContentUris.parseId(uri) == 42, "Read exact new media ID");
            if (fail.equals("cursor")) return null;
            int[] position = {-1};
            return (Cursor) Proxy.newProxyInstance(Cursor.class.getClassLoader(), new Class<?>[]{Cursor.class}, (proxy, method, values) -> switch (method.getName()) {
                case "moveToFirst" -> { position[0] = 0; yield !fail.equals("missing"); }
                case "moveToNext" -> ++position[0] < (fail.equals("duplicate") ? 2 : 1);
                case "getString" -> (String) row[(int) values[0]];
                case "getLong" -> ((Number) row[(int) values[0]]).longValue();
                case "getInt" -> ((Number) row[(int) values[0]]).intValue();
                case "close" -> null;
                default -> throw new AssertionError(method.getName());
            });
        }
        @Override public int delete(Uri uri, String selection, String[] args) {
            check(ContentUris.parseId(uri) == 42 && inserts == 1, "Rollback only our newly inserted row");
            deletes++; row = null; return 1;
        }
    }
    private static JSONObject approved(String key) {
        JSONObject fields = new JSONObject().put("lens", "front").put("flashMode", "off").put("saveTo", "taku");
        JSONObject params = new JSONObject().put("tool", "camera").put("arguments", new JSONObject(fields.toString()).put("action", "capture_photo"));
        String voucher = UiConfirmationVouchers.issue(key, "thread", "turn", UiConfirmationVouchers.phoneApprovalDecision(params));
        return fields.put("confirmation", new JSONObject().put("key", key).put("threadId", "thread").put("turnId", "turn").put("voucher", voucher));
    }

    private static JSONObject await(JSONObject ticket) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (System.nanoTime() < until) {
            JSONObject result = CameraStore.call(null, 2000, "operation/status", ticket);
            if (!result.optBoolean("pending")) return result;
            Thread.sleep(5);
        }
        throw new AssertionError("Camera operation did not finish");
    }

    private static void captureJobs(byte[] jpeg) throws Exception {
        for (boolean cancel : new boolean[]{false, true}) {
            Resolver resolver = new Resolver(); resolver.fail = "slow";
            JSONObject input = approved("save-" + cancel);
            JSONObject pending = CameraStore.submit(2000, input, (lens, flash, destination) ->
                    CameraStore.publish(resolver, jpeg, CameraLogic.relativePath(destination), 123456L));
            check(pending.getBoolean("pending") && pending.length() == 2, "Only an operation ID is exposed while pending");
            JSONObject ticket = new JSONObject().put("operationId", pending.getString("operationId"));
            try {
                check(resolver.writing.await(2, TimeUnit.SECONDS), "Worker reached the slow output stream");
                check(CameraStore.call(null, 2000, "operation/status", ticket).similar(pending), "Status is available during slow publication");
                for (String method : new String[]{"operation/status", "operation/cancel"}) {
                    try { CameraStore.call(null, 1000, method, ticket); throw new AssertionError("Different caller"); }
                    catch (IllegalArgumentException expected) { check("OPERATION_NOT_FOUND".equals(expected.getMessage()), "Owner only: " + method); }
                }
                try { CameraStore.submit(2000, input, (l, f, d) -> null); throw new AssertionError("Approval replay"); }
                catch (IllegalArgumentException expected) { check("CAMERA_CONFIRMATION_REQUIRED".equals(expected.getMessage()), "No duplicate capture"); }
                fails("CAMERA_BUSY", () -> CameraStore.submit(1000, approved("busy-" + cancel), (l, f, d) -> null));
                if (cancel) CameraStore.call(null, 2000, "operation/cancel", ticket);
            } finally { resolver.resume.countDown(); }
            if (cancel) {
                for (int i = 0; i < 2; i++) {
                    try { await(ticket); throw new AssertionError("Expected cancellation"); }
                    catch (IllegalStateException expected) { check("OPERATION_CANCELLED".equals(expected.getMessage()), "Stable cancellation result"); }
                }
                check(resolver.inserts == 1 && resolver.deletes == 1 && resolver.row == null, "Cancellation rolls back our pending image");
            } else {
                JSONObject saved = await(ticket);
                check(saved.getLong("mediaId") == 42 && saved.similar(await(ticket)), "Idempotent terminal result");
                check(CameraStore.call(null, 2000, "operation/cancel", ticket).similar(saved)
                        && resolver.inserts == 1 && resolver.deletes == 0, "Late cancellation preserves one committed image");
            }
        }
        Resolver late = new Resolver();
        fails("CAMERA_SAVE_TIMEOUT", () -> CameraStore.publish(late, jpeg, "DCIM/Camera", 1L, System.nanoTime() - 1));
        check(late.inserts == 0, "Expired publication cannot create a pending row");
    }

    private static void serviceDestroyed() throws Exception {
        CompletableFuture<CameraCaptureService.Session> running = new CompletableFuture<>();
        JSONObject ticket = CameraStore.submit(2000, approved("service"), (l, f, d) -> {
            var session = new CameraCaptureService.Session();
            session.ready.complete(null); // Startup has succeeded, the worker is now waiting on Camera2.
            running.complete(session);
            try {
                new CountDownLatch(1).await(5, TimeUnit.SECONDS);
                throw new AssertionError("Destroy failed to interrupt active capture");
            } finally { session.release(); }
        });
        running.get(2, TimeUnit.SECONDS).destroyed();
        fails("CAMERA_SERVICE_UNAVAILABLE", () -> await(ticket));
        var completed = new CameraCaptureService.Session();
        completed.release();
        completed.destroyed();
        check(!Thread.currentThread().isInterrupted(), "Late service destruction cannot interrupt the next job");
    }

    public static void main(String[] ignored) throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        ImageIO.write(new BufferedImage(12, 8, BufferedImage.TYPE_INT_RGB), "jpeg", output);
        byte[] jpeg = output.toByteArray();
        for (String path : new String[]{"DCIM/Camera", "Pictures/Taku"}) {
            Resolver resolver = new Resolver(); JSONObject saved = CameraStore.publish(resolver, jpeg, path, 123456L);
            check(saved.getLong("mediaId") == 42 && saved.getLong("sizeBytes") == jpeg.length && saved.getInt("width") == 12 && saved.getInt("height") == 8, "Exact published bytes/dimensions");
            check(saved.getString("relativePath").equals(path + "/") && saved.getString("displayName").equals("IMG_TAKU_123456.jpg")
                    && saved.getString("mimeType").equals("image/jpeg") && saved.getLong("dateTakenMs") == 123456L, "Published metadata");
            check(saved.getString("contentUri").equals("content://media/external/images/media/42")
                    && saved.getString("readUri").equals("content://org.agentos.assistant.photos/images/42"), "Photos-compatible IDs/URIs");
            check(Arrays.equals(resolver.bytes, jpeg) && resolver.deletes == 0, "Original JPEG copied without re-encoding");
        }
        Resolver rotated = new Resolver(); rotated.fail = "rotated";
        check(CameraStore.publish(rotated, jpeg, "DCIM/Camera", 123456L).getInt("width") == 8, "Preserve authoritative EXIF-oriented readback");
        for (String failure : new String[]{"insert", "output", "write", "update", "id", "path", "mime", "size", "width", "height", "trash", "pending", "cursor", "missing", "duplicate"}) {
            Resolver resolver = new Resolver(); resolver.fail = failure;
            String code = java.util.Set.of("insert", "output", "write").contains(failure) ? "CAMERA_SAVE_FAILED" : "CAMERA_SAVE_NOT_VERIFIED";
            fails(code, () -> CameraStore.publish(resolver, jpeg, "Pictures/Taku", 123456L));
            check(resolver.row == null && resolver.deletes == (failure.equals("insert") ? 0 : 1), "Failed publication rolls back: " + failure);
        }
        for (byte[] invalid : new byte[][]{null, {}, {1}, {0, 1, 2}, {(byte) 255, (byte) 216, 0}}) {
            Resolver resolver = new Resolver(); fails("CAMERA_CAPTURE_FAILED", () -> CameraStore.publish(resolver, invalid, "DCIM/Camera", 123456L));
            check(resolver.inserts == 0, "Bad JPEG rejected before MediaStore mutation");
        }
        // Provider-side single-use UI confirmation voucher checks for capture_photo.
        JSONObject camParams = new JSONObject().put("tool", "taku_phone.camera")
                .put("arguments", new JSONObject().put("action", "capture_photo").put("lens", "front").put("flashMode", "off").put("saveTo", "taku"));
        String decision = UiConfirmationVouchers.phoneApprovalDecision(camParams);
        String voucher = UiConfirmationVouchers.issue("cam-card", "cam-thread", "cam-turn", decision);
        JSONObject valid = new JSONObject().put("lens", "front").put("flashMode", "off").put("saveTo", "taku")
                .put("confirmation", new JSONObject().put("key", "cam-card").put("threadId", "cam-thread").put("turnId", "cam-turn").put("voucher", voucher));
        for (Work bad : new Work[]{
                () -> CameraStore.call(null, 2000, "capture_photo", new JSONObject().put("lens", "front").put("flashMode", "off").put("saveTo", "taku")),
                () -> CameraStore.consumeConfirmation(new JSONObject(), "front", "off", "taku"),
                () -> CameraStore.consumeConfirmation(valid, "back", "off", "taku"),
                () -> CameraStore.consumeConfirmation(valid, "front", "on", "taku"),
                () -> CameraStore.consumeConfirmation(valid, "front", "off", "camera")
        }) {
            try { bad.run(); throw new AssertionError("Expected CAMERA_CONFIRMATION_REQUIRED"); }
            catch (IllegalArgumentException expected) { check("CAMERA_CONFIRMATION_REQUIRED".equals(expected.getMessage()), expected.toString()); }
        }
        CameraStore.consumeConfirmation(valid, "front", "off", "taku");
        try { CameraStore.consumeConfirmation(valid, "front", "off", "taku"); throw new AssertionError("Expected replay denial"); }
        catch (IllegalArgumentException expected) { check("CAMERA_CONFIRMATION_REQUIRED".equals(expected.getMessage()), "Voucher single-use"); }
        captureJobs(jpeg);
        serviceDestroyed();
        System.out.println("CameraStoreTest: " + checks + " checks passed");
    }
}

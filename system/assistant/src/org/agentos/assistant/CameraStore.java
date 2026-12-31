package org.agentos.assistant;

import android.Manifest;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.BitmapFactory;
import android.graphics.ImageFormat;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Size;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.TimeUnit;
import org.agentos.lab.SensitiveActionConfirmation;
import org.json.JSONArray;
import org.json.JSONObject;

/** CameraManager owns hardware state; MediaStore owns every published image. */
final class CameraStore {
    private static final Map<String, Set<String>> FIELDS = Map.of("status", Set.of(),
            "record_video", Set.of("lens", "durationSeconds", "withAudio", "saveTo", "confirmation"),
            "torch", Set.of("enabled", "cameraId"), "capture_photo", Set.of("lens", "flashMode", "saveTo", "confirmation"));
    private static final NativeProviderJobs CAPTURES = new NativeProviderJobs("camera-operation", 1, 1);
    private static final Map<String, Boolean> TORCH_STATES = new ConcurrentHashMap<>();
    private static CameraManager.TorchCallback torchCallback;

    static JSONObject call(Context context, int uid, String method, JSONObject input) throws Exception {
        if (NativeProviderJobs.handles(method)) return CAPTURES.call(uid, method, input, null, true, null);
        Set<String> fields = FIELDS.get(method == null ? "" : method);
        if (fields == null) throw new IllegalArgumentException("CAMERA_ACTION_UNSUPPORTED");
        for (var keys = input.keys(); keys.hasNext();) if (!fields.contains(keys.next())) throw new IllegalArgumentException("INVALID_ARGUMENT");
        if (method.equals("capture_photo"))
            return submit(uid, input, (lens, flash, destination) -> capture(context, lens, flash, destination));
        if (method.equals("record_video")) {
            consumeVideoConfirmation(input);
            JSONObject request = new JSONObject(input.toString());
            request.remove("confirmation");
            try {
                return CAPTURES.call(uid, method, request, "camera", true, () -> {
                    CameraManager camera = context.getSystemService(CameraManager.class);
                    if (camera == null) throw new IOException("CAMERA_SOURCE_UNAVAILABLE");
                    try { return recordVideo(context, camera, request); }
                    catch (CameraAccessException failure) { throw CameraPhotoCapture.accessFailure(failure, false); }
                });
            } catch (IllegalStateException busy) {
                if ("OPERATION_BUSY".equals(busy.getMessage())) throw new IOException("CAMERA_BUSY");
                throw busy;
            }
        }
        CameraManager manager = context.getSystemService(CameraManager.class);
        if (manager == null) throw new IOException("CAMERA_SOURCE_UNAVAILABLE");
        try {
            return switch (method) {
                case "status" -> status(context, manager);
                case "torch" -> torch(manager, input);
                default -> throw new IllegalArgumentException("CAMERA_ACTION_UNSUPPORTED");
            };
        } catch (CameraAccessException failure) { throw CameraPhotoCapture.accessFailure(failure, method.equals("torch")); }
    }

    private static List<CameraLogic.LensInfo> cameras(CameraManager manager) throws CameraAccessException {
        List<CameraLogic.LensInfo> cameras = new ArrayList<>();
        for (String id : manager.getCameraIdList()) {
            CameraCharacteristics info = manager.getCameraCharacteristics(id);
            Integer facing = info.get(CameraCharacteristics.LENS_FACING), orientation = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
            String name = facing != null && facing == CameraCharacteristics.LENS_FACING_BACK ? "back"
                    : facing != null && facing == CameraCharacteristics.LENS_FACING_FRONT ? "front" : "external";
            StreamConfigurationMap streams = info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            Size[] sizes = streams == null ? null : streams.getOutputSizes(ImageFormat.JPEG);
            int width = 0, height = 0;
            if (sizes != null) for (Size size : sizes) if ((long) size.getWidth() * size.getHeight() > (long) width * height) {
                width = size.getWidth(); height = size.getHeight();
            }
            cameras.add(new CameraLogic.LensInfo(id, name, Boolean.TRUE.equals(info.get(CameraCharacteristics.FLASH_INFO_AVAILABLE)),
                    orientation == null ? 0 : orientation, width, height));
        }
        return cameras;
    }
    private static synchronized void observeTorch(CameraManager manager) {
        if (torchCallback != null) return;
        CameraManager.TorchCallback callback = new CameraManager.TorchCallback() {
            @Override public void onTorchModeChanged(String id, boolean enabled) { TORCH_STATES.put(id, enabled); }
            @Override public void onTorchModeUnavailable(String id) { TORCH_STATES.remove(id); }
        };
        manager.registerTorchCallback(callback, new Handler(Looper.getMainLooper()));
        torchCallback = callback;
    }
    private static JSONObject status(Context context, CameraManager manager) throws Exception {
        observeTorch(manager);
        JSONArray rows = new JSONArray(); boolean back = false, front = false, flash = false;
        for (CameraLogic.LensInfo camera : cameras(manager)) {
            Boolean enabled = TORCH_STATES.get(camera.cameraId());
            rows.put(new JSONObject().put("cameraId", camera.cameraId()).put("facing", camera.facing())
                    .put("flashAvailable", camera.flashAvailable()).put("sensorOrientation", camera.sensorOrientation())
                    .put("maxWidth", camera.maxWidth()).put("maxHeight", camera.maxHeight())
                    .put("torchEnabled", enabled == null ? JSONObject.NULL : enabled));
            back |= camera.facing().equals("back"); front |= camera.facing().equals("front"); flash |= camera.flashAvailable();
        }
        return new JSONObject().put("cameraPermissionGranted", cameraGranted(context)).put("cameras", rows)
                .put("hasBackCamera", back).put("hasFrontCamera", front).put("hasFlashlight", flash);
    }
    private static JSONObject torch(CameraManager manager, JSONObject input) throws Exception {
        boolean enabled = CameraLogic.enabled(input.opt("enabled"));
        CameraLogic.LensInfo camera = CameraLogic.selectTorch(cameras(manager), CameraLogic.cameraId(input.opt("cameraId")));
        try { manager.setTorchMode(camera.cameraId(), enabled); }
        catch (IllegalArgumentException unavailable) { throw new IOException("TORCH_UNAVAILABLE", unavailable); }
        // A successful request is not an observed state: only TorchCallback updates status.
        return new JSONObject().put("cameraId", camera.cameraId()).put("facing", camera.facing()).put("enabled", enabled).put("applied", true);
    }

    @FunctionalInterface interface Capture {
        JSONObject run(String lens, String flash, String destination) throws Exception;
    }

    /** Consume approval once at admission. The worker retains only the three approved values. */
    static JSONObject submit(int uid, JSONObject input, Capture operation) throws Exception {
        requireConfirmation(input);
        if (!input.has("lens") || !input.has("flashMode") || !input.has("saveTo")) {
            throw new IllegalArgumentException("CAMERA_CONFIRMATION_REQUIRED");
        }
        String lens = CameraLogic.lens(input.opt("lens")), flash = CameraLogic.flashMode(input.opt("flashMode"));
        String destination = CameraLogic.saveTo(input.opt("saveTo"));
        consumeConfirmation(input, lens, flash, destination);
        try {
            return CAPTURES.call(uid, "capture_photo", input, "camera", true, () -> operation.run(lens, flash, destination));
        } catch (IllegalStateException busy) {
            if ("OPERATION_BUSY".equals(busy.getMessage())) throw new IOException("CAMERA_BUSY");
            throw busy;
        }
    }

    private static JSONObject capture(Context context, String lens, String flash, String destination) throws Exception {
        if (!cameraGranted(context)) throw new SecurityException("CAMERA_PERMISSION_DENIED");
        CameraManager manager = context.getSystemService(CameraManager.class);
        if (manager == null) throw new IOException("CAMERA_SOURCE_UNAVAILABLE");
        long deadline = SystemClock.elapsedRealtime() + 10_000;
        CameraLogic.LensInfo camera;
        byte[] jpeg;
        try {
            camera = CameraLogic.selectCamera(cameras(manager), lens);
            if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
            try {
                try { CameraCaptureService.acquire(context); }
                catch (Exception unavailable) { throw new IOException("CAMERA_SERVICE_UNAVAILABLE", unavailable); }
                try (CameraPhotoCapture capture = new CameraPhotoCapture()) { jpeg = capture.capture(manager, camera, flash, deadline); }
                catch (TimeoutException timeout) { throw new IOException("CAMERA_CAPTURE_TIMEOUT", timeout); }
            } finally { CameraCaptureService.release(context); }
        } catch (CameraAccessException failure) { throw CameraPhotoCapture.accessFailure(failure, false); }
        // Release the sensor and notification before touching MediaStore.
        return publish(context.getContentResolver(), jpeg, CameraLogic.relativePath(destination), System.currentTimeMillis())
                .put("captured", true).put("lens", lens).put("cameraId", camera.cameraId()).put("flashMode", flash);
    }

    private static void checkPublication(long deadline) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new IOException("OPERATION_CANCELLED");
        if (System.nanoTime() - deadline >= 0) throw new IOException("CAMERA_SAVE_TIMEOUT");
    }

    static void consumeVideoConfirmation(JSONObject input) {
        requireConfirmation(input);
        if (!input.has("lens") || !input.has("durationSeconds") || !input.has("withAudio") || !input.has("saveTo"))
            throw new IllegalArgumentException("CAMERA_CONFIRMATION_REQUIRED");
        String decision = SensitiveActionConfirmation.cameraRecordVideoDecision(CameraLogic.lens(input.opt("lens")),
                CameraLogic.durationSeconds(input.opt("durationSeconds")), CameraLogic.enabled(input.opt("withAudio")), CameraLogic.saveTo(input.opt("saveTo")));
        JSONObject c = input.optJSONObject("confirmation");
        if (!UiConfirmationVouchers.consume(c.optString("key"), c.optString("threadId"), c.optString("turnId"), decision, c.optString("voucher")))
            throw new IllegalArgumentException("CAMERA_CONFIRMATION_REQUIRED");
    }

    private static JSONObject recordVideo(Context context, CameraManager manager, JSONObject input) throws Exception {
        String lens = CameraLogic.lens(input.opt("lens")), destination = CameraLogic.saveTo(input.opt("saveTo"));
        int seconds = CameraLogic.durationSeconds(input.opt("durationSeconds"));
        boolean audio = CameraLogic.enabled(input.opt("withAudio"));
        if (!cameraGranted(context)) throw new SecurityException("CAMERA_PERMISSION_DENIED");
        if (audio && context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("MICROPHONE_PERMISSION_DENIED");
        if (Thread.currentThread().isInterrupted()) throw new IOException("OPERATION_CANCELLED");
        ContentResolver resolver = context.getContentResolver();
        String path = CameraLogic.videoPath(destination);
        Uri pendingUri = null;
        boolean handedToPublish = false;
        try {
            CameraLogic.LensInfo camera = CameraLogic.selectCamera(cameras(manager), lens);
            pendingUri = CameraVideoCapture.createPending(resolver, path, System.currentTimeMillis());
            try {
                try { CameraCaptureService.acquire(context, audio, true); }
                catch (Exception unavailable) { throw new IOException("CAMERA_SERVICE_UNAVAILABLE", unavailable); }
                try (android.os.ParcelFileDescriptor pfd = resolver.openFileDescriptor(pendingUri, "rw")) {
                    if (pfd == null) throw new IOException("CAMERA_SAVE_FAILED");
                    try (CameraVideoCapture capture = new CameraVideoCapture()) {
                        capture.record(manager, camera, pfd.getFileDescriptor(), seconds, audio);
                    }
                }
                catch (TimeoutException timeout) { throw new IOException("CAMERA_CAPTURE_TIMEOUT", timeout); }
                catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); throw new IOException("CAMERA_CAPTURE_FAILED", interrupted); }
            } finally { CameraCaptureService.release(context); }
            if (Thread.currentThread().isInterrupted()) throw new IOException("OPERATION_CANCELLED");
            handedToPublish = true;
            return CameraVideoCapture.publishPending(resolver, pendingUri, path, audio)
                    .put("recorded", true).put("lens", lens).put("cameraId", camera.cameraId()).put("durationSeconds", seconds).put("withAudio", audio);
        } finally {
            if (pendingUri != null && !handedToPublish) {
                try { resolver.delete(pendingUri, null, null); }
                catch (RuntimeException ignored) { android.util.Log.w("TakuCamera", "Could not remove unpublished video"); }
            }

        }
    }

    static JSONObject publish(ContentResolver resolver, byte[] jpeg, String path, long now) throws Exception {
        return publish(resolver, jpeg, path, now, System.nanoTime() + TimeUnit.SECONDS.toNanos(20));
    }

    static JSONObject publish(ContentResolver resolver, byte[] jpeg, String path, long now, long deadline) throws Exception {
        checkPublication(deadline);
        if (jpeg == null || jpeg.length < 2 || jpeg.length > CameraLogic.MAX_JPEG_BYTES || (jpeg[0] & 255) != 255 || (jpeg[1] & 255) != 216)
            throw new IOException("CAMERA_CAPTURE_FAILED");
        BitmapFactory.Options bounds = new BitmapFactory.Options(); bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0 || Math.max(bounds.outWidth, bounds.outHeight) > CameraLogic.MAX_DIMENSION)
            throw new IOException("CAMERA_CAPTURE_FAILED");
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, path);
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, "IMG_TAKU_" + now + ".jpg");
        values.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
        values.put(MediaStore.Images.Media.DATE_TAKEN, now);
        values.put(MediaStore.MediaColumns.WIDTH, bounds.outWidth); values.put(MediaStore.MediaColumns.HEIGHT, bounds.outHeight);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        checkPublication(deadline);
        Uri uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("CAMERA_SAVE_FAILED");
        boolean published = false;
        try {
            checkPublication(deadline);
            try (OutputStream output = resolver.openOutputStream(uri)) {
                if (output == null) throw new IOException("CAMERA_SAVE_FAILED");
                for (int offset = 0; offset < jpeg.length; offset += 65536) {
                    checkPublication(deadline);
                    output.write(jpeg, offset, Math.min(65536, jpeg.length - offset));
                }
            }
            // Before publication a cancellation rolls back the pending row. Once committed,
            // always report the verified image rather than treating a late cancel as a retry.
            checkPublication(deadline);
            ContentValues done = new ContentValues(); done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            if (resolver.update(uri, done, null, null) != 1) throw new IOException("CAMERA_SAVE_NOT_VERIFIED");
            String[] columns = {"_id", "_display_name", "relative_path", "mime_type", "_size", "width", "height", "datetaken", "is_trashed", "is_pending"};
            try (Cursor row = resolver.query(uri, columns, null, null, null)) {
                if (row == null || !row.moveToFirst()) throw new IOException("CAMERA_SAVE_NOT_VERIFIED");
                long id = row.getLong(0); int width = row.getInt(5), height = row.getInt(6);
                // Scanners can expose EXIF-oriented dimensions; both must match the encoded JPEG exactly.
                boolean dimensions = width == bounds.outWidth && height == bounds.outHeight || width == bounds.outHeight && height == bounds.outWidth;
                if (id != ContentUris.parseId(uri) || row.getLong(4) != jpeg.length || !dimensions
                        || !(path + "/").equals(row.getString(2)) || !"image/jpeg".equals(row.getString(3))
                        || row.getInt(8) != 0 || row.getInt(9) != 0) throw new IOException("CAMERA_SAVE_NOT_VERIFIED");
                JSONObject result = new JSONObject().put("mediaId", id).put("displayName", row.getString(1))
                        .put("relativePath", row.getString(2)).put("mimeType", row.getString(3)).put("sizeBytes", row.getLong(4))
                        .put("width", width).put("height", height).put("dateTakenMs", row.getLong(7)).put("contentUri", uri.toString())
                        .put("readUri", "content://org.agentos.assistant.photos/images/" + id);
                if (row.moveToNext()) throw new IOException("CAMERA_SAVE_NOT_VERIFIED");
                published = true;
                return result;
            }
        } catch (IOException failure) {
            if ("CAMERA_SAVE_NOT_VERIFIED".equals(failure.getMessage()) || "CAMERA_SAVE_FAILED".equals(failure.getMessage())
                    || "CAMERA_SAVE_TIMEOUT".equals(failure.getMessage()) || "OPERATION_CANCELLED".equals(failure.getMessage())) throw failure;
            throw new IOException("CAMERA_SAVE_FAILED", failure);
        }
        catch (Exception failure) { throw new IOException("CAMERA_SAVE_FAILED", failure); }
        finally {
            if (!published) try { resolver.delete(uri, null, null); }
            catch (Exception cleanup) { android.util.Log.w("TakuCamera", "Failed to remove an unpublished photo", cleanup); }
        }
    }
    static void requireConfirmation(JSONObject input) {
        JSONObject confirmation = input.optJSONObject("confirmation");
        if (confirmation == null) throw new IllegalArgumentException("CAMERA_CONFIRMATION_REQUIRED");
        for (String field : new String[]{"key", "threadId", "turnId", "voucher"}) {
            if (!(confirmation.opt(field) instanceof String value) || value.isEmpty()) {
                throw new IllegalArgumentException("CAMERA_CONFIRMATION_REQUIRED");
            }
        }
    }

    static void consumeConfirmation(JSONObject input, String lens, String flashMode, String saveTo) {
        requireConfirmation(input);
        JSONObject confirmation = input.optJSONObject("confirmation");
        if (!UiConfirmationVouchers.consume(confirmation.optString("key"), confirmation.optString("threadId"),
                confirmation.optString("turnId"),
                SensitiveActionConfirmation.cameraCaptureDecision(lens, flashMode, saveTo),
                confirmation.optString("voucher"))) {
            throw new IllegalArgumentException("CAMERA_CONFIRMATION_REQUIRED");
        }
    }

    private static boolean cameraGranted(Context context) {
        return context.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }
    private CameraStore() {}
}

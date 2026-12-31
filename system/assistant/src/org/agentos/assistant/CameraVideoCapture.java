package org.agentos.assistant;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.database.Cursor;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaMetadataRetriever;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.MediaStore;
import android.util.Size;
import android.view.Surface;
import java.io.File;
import java.io.FileDescriptor;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.json.JSONObject;

/** A single Camera2 record session; the store owns the shared capture lock and cache-file lifetime. */
final class CameraVideoCapture implements AutoCloseable {
    static final long MAX_BYTES = 128L * 1024 * 1024;
    private final CompletableFuture<CameraDevice> opened = new CompletableFuture<>();
    private final CompletableFuture<CameraCaptureSession> configured = new CompletableFuture<>();
    private final CompletableFuture<Void> failed = new CompletableFuture<>();
    private CameraDevice device;
    private CameraCaptureSession session;
    private MediaRecorder recorder;
    private Surface surface;
    private FileOutputStream output;
    private boolean closed;

    void record(CameraManager manager, CameraLogic.LensInfo lens, FileDescriptor fd, int seconds, boolean audio) throws Exception {
        StreamConfigurationMap streams = manager.getCameraCharacteristics(lens.cameraId())
                .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        Size[] sizes = streams == null ? null : streams.getOutputSizes(MediaRecorder.class);
        if (sizes == null) throw new IOException("CAMERA_OUTPUT_UNSUPPORTED");
        int[] size = CameraLogic.chooseVideoSize(Arrays.stream(sizes).map(s -> new int[]{s.getWidth(), s.getHeight()}).toList());
        recorder = new MediaRecorder();
        if (audio) recorder.setAudioSource(MediaRecorder.AudioSource.CAMCORDER);
        recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
        recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
        recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
        recorder.setVideoSize(size[0], size[1]);
        recorder.setVideoFrameRate(30);
        recorder.setVideoEncodingBitRate(8_000_000);
        if (audio) {
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC);
            recorder.setAudioEncodingBitRate(128_000);
            recorder.setAudioSamplingRate(44100);
        }
        recorder.setOrientationHint(CameraLogic.jpegOrientation(lens.sensorOrientation(), lens.facing()));
        // Write directly to the pending MediaStore FD (FUSE/media_rw_data_file); mediaserver is denied system_app_data_file.
        recorder.setOutputFile(fd);
        recorder.setMaxFileSize(MAX_BYTES);
        recorder.setOnErrorListener((r, what, extra) -> fail(new IOException("CAMERA_CAPTURE_FAILED")));
        recorder.setOnInfoListener((r, what, extra) -> {
            if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_FILESIZE_REACHED) fail(new IOException("CAMERA_CAPTURE_FAILED"));
        });
        recorder.prepare();
        surface = recorder.getSurface();
        long deadline = SystemClock.elapsedRealtime() + 10_000;
        manager.openCamera(lens.cameraId(), Runnable::run, new CameraDevice.StateCallback() {
            @Override public void onOpened(CameraDevice camera) {
                synchronized (CameraVideoCapture.this) {
                    if (!closed) { device = camera; opened.complete(camera); return; }
                }
                camera.close();
            }
            @Override public void onDisconnected(CameraDevice camera) { camera.close(); fail(new IOException("CAMERA_DISCONNECTED")); }
            @Override public void onError(CameraDevice camera, int error) {
                camera.close(); fail(new IOException(switch (error) {
                    case ERROR_CAMERA_IN_USE, ERROR_MAX_CAMERAS_IN_USE -> "CAMERA_IN_USE";
                    case ERROR_CAMERA_DISABLED -> "CAMERA_DISABLED";
                    default -> "CAMERA_CAPTURE_FAILED";
                }));
            }
        });
        CameraDevice camera = await(opened, deadline);
        camera.createCaptureSession(new SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                List.of(new OutputConfiguration(surface)), Runnable::run, new CameraCaptureSession.StateCallback() {
            @Override public void onConfigured(CameraCaptureSession ready) {
                synchronized (CameraVideoCapture.this) {
                    if (!closed) { session = ready; configured.complete(ready); return; }
                }
                ready.close();
            }
            @Override public void onConfigureFailed(CameraCaptureSession broken) { broken.close(); fail(new IOException("CAMERA_CAPTURE_FAILED")); }
        }));
        CameraCaptureSession ready = await(configured, deadline);
        CaptureRequest.Builder request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
        request.addTarget(surface);
        ready.setRepeatingRequest(request.build(), null, null);
        recorder.start();
        try { await(failed, SystemClock.elapsedRealtime() + seconds * 1000L); }
        catch (TimeoutException completedDuration) { /* A full, failure-free recording interval elapsed. */ }
        ready.stopRepeating();
        try { recorder.stop(); }
        catch (RuntimeException emptyOrBroken) { throw new IOException("CAMERA_CAPTURE_FAILED", emptyOrBroken); }
    }
    private void fail(Exception failure) {
        opened.completeExceptionally(failure); configured.completeExceptionally(failure); failed.completeExceptionally(failure);
    }
    private static <T> T await(CompletableFuture<T> future, long deadline) throws Exception {
        long ms = deadline - SystemClock.elapsedRealtime();
        if (ms <= 0) throw new TimeoutException("CAMERA_CAPTURE_TIMEOUT");
        try { return future.get(ms, TimeUnit.MILLISECONDS); }
        catch (ExecutionException error) {
            if (error.getCause() instanceof Exception cause) throw cause;
            throw new IOException("CAMERA_CAPTURE_FAILED", error);
        }
    }
    @Override public void close() {
        synchronized (this) { if (closed) return; closed = true; }
        cleanup(() -> { if (session != null) session.close(); });
        cleanup(() -> { if (device != null) device.close(); });
        cleanup(() -> { if (recorder != null) recorder.release(); });
        cleanup(() -> { if (surface != null) surface.release(); });
        if (output != null) try { output.close(); } catch (IOException ignored) { }
    }
    private static void cleanup(Runnable close) {
        try { close.run(); } catch (RuntimeException error) { android.util.Log.w("TakuCamera", "Video resource cleanup failed"); }
    }

    static Uri createPending(ContentResolver resolver, String path, long now) throws IOException {
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, path);
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, "VID_TAKU_" + now + ".mp4");
        values.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
        values.put(MediaStore.Video.Media.DATE_TAKEN, now);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("CAMERA_SAVE_FAILED");
        return uri;
    }

    static JSONObject publishPending(ContentResolver resolver, Uri uri, String path, boolean audio) throws Exception {
        boolean published = false;
        try {
            long bytes;
            int width, height;
            long duration;
            try (ParcelFileDescriptor headPfd = resolver.openFileDescriptor(uri, "r")) {
                if (headPfd == null) throw new IOException("CAMERA_CAPTURE_FAILED");
                bytes = headPfd.getStatSize();
                if (bytes < 12 || bytes > MAX_BYTES) throw new IOException("CAMERA_CAPTURE_FAILED");
                try (FileInputStream input = new FileInputStream(headPfd.getFileDescriptor())) {
                    byte[] head = new byte[12];
                    if (input.read(head) != 12 || head[4] != 'f' || head[5] != 't' || head[6] != 'y' || head[7] != 'p')
                        throw new IOException("CAMERA_CAPTURE_FAILED");
                }
            }
            try (ParcelFileDescriptor metaPfd = resolver.openFileDescriptor(uri, "r");
                 MediaMetadataRetriever metadata = new MediaMetadataRetriever()) {
                if (metaPfd == null) throw new IOException("CAMERA_CAPTURE_FAILED");
                metadata.setDataSource(metaPfd.getFileDescriptor());
                width = Integer.parseInt(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
                height = Integer.parseInt(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
                duration = Long.parseLong(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
                if (width <= 0 || height <= 0 || Math.max(width, height) > 1920 || Math.min(width, height) > 1080 || duration <= 0
                        || audio != "yes".equals(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)))
                    throw new IOException("CAMERA_CAPTURE_FAILED");
            } catch (RuntimeException invalid) { throw new IOException("CAMERA_CAPTURE_FAILED", invalid); }
            ContentValues done = new ContentValues();
            done.put(MediaStore.Video.Media.DURATION, duration);
            done.put(MediaStore.MediaColumns.WIDTH, width);
            done.put(MediaStore.MediaColumns.HEIGHT, height);
            done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            NativeProviderJobs.checkCancelled();
            if (resolver.update(uri, done, null, null) != 1) throw new IOException("CAMERA_SAVE_NOT_VERIFIED");
            String[] columns = {"_id", "_display_name", "relative_path", "mime_type", "_size", "width", "height", "duration", "datetaken", "is_trashed", "is_pending"};
            try (Cursor row = resolver.query(uri, columns, null, null, null)) {
                if (row == null || !row.moveToFirst()) throw new IOException("CAMERA_SAVE_NOT_VERIFIED");
                boolean dimensions = row.getInt(5) == width && row.getInt(6) == height || row.getInt(5) == height && row.getInt(6) == width;
                if (row.getLong(0) != ContentUris.parseId(uri) || !dimensions || row.getLong(4) != bytes
                        || !(path + "/").equals(row.getString(2)) || !"video/mp4".equals(row.getString(3))
                        || row.getLong(7) <= 0 || Math.abs(row.getLong(7) - duration) > 1000 || row.getInt(9) != 0 || row.getInt(10) != 0)
                    throw new IOException("CAMERA_SAVE_NOT_VERIFIED");
                JSONObject result = new JSONObject().put("mediaId", row.getLong(0)).put("displayName", row.getString(1))
                        .put("relativePath", row.getString(2)).put("mimeType", row.getString(3)).put("sizeBytes", row.getLong(4))
                        .put("width", row.getInt(5)).put("height", row.getInt(6)).put("durationMs", row.getLong(7))
                        .put("dateTakenMs", row.getLong(8)).put("contentUri", uri.toString());
                if (row.moveToNext()) throw new IOException("CAMERA_SAVE_NOT_VERIFIED");
                published = true;
                return result;
            }
        } finally {
            if (!published) try { resolver.delete(uri, null, null); } catch (RuntimeException ignored) { android.util.Log.w("TakuCamera", "Could not remove unpublished video"); }
        }
    }

    static JSONObject publish(ContentResolver resolver, File file, String path, long now, boolean audio) throws Exception {
        long bytes = file.length();
        if (bytes < 12 || bytes > MAX_BYTES) throw new IOException("CAMERA_CAPTURE_FAILED");
        try (FileInputStream input = new FileInputStream(file)) {
            byte[] head = new byte[12];
            if (input.read(head) != 12 || head[4] != 'f' || head[5] != 't' || head[6] != 'y' || head[7] != 'p')
                throw new IOException("CAMERA_CAPTURE_FAILED");
        }
        int width, height; long duration;
        try (MediaMetadataRetriever metadata = new MediaMetadataRetriever()) {
            metadata.setDataSource(file.getAbsolutePath());
            width = Integer.parseInt(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
            height = Integer.parseInt(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
            duration = Long.parseLong(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
            if (width <= 0 || height <= 0 || Math.max(width, height) > 1920 || Math.min(width, height) > 1080 || duration <= 0
                    || audio != "yes".equals(metadata.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)))
                throw new IOException("CAMERA_CAPTURE_FAILED");
        } catch (RuntimeException invalid) { throw new IOException("CAMERA_CAPTURE_FAILED", invalid); }
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.RELATIVE_PATH, path);
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, "VID_TAKU_" + now + ".mp4");
        values.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
        values.put(MediaStore.Video.Media.DATE_TAKEN, now);
        values.put(MediaStore.Video.Media.DURATION, duration);
        values.put(MediaStore.MediaColumns.WIDTH, width); values.put(MediaStore.MediaColumns.HEIGHT, height);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("CAMERA_SAVE_FAILED");
        boolean published = false;
        try {
            try (FileInputStream input = new FileInputStream(file); OutputStream out = resolver.openOutputStream(uri)) {
                if (out == null) throw new IOException("CAMERA_SAVE_FAILED");
                byte[] buffer = new byte[16384]; int count;
                while ((count = input.read(buffer)) != -1) out.write(buffer, 0, count);
            }
            ContentValues done = new ContentValues(); done.put(MediaStore.MediaColumns.IS_PENDING, 0);
            NativeProviderJobs.checkCancelled();
            if (resolver.update(uri, done, null, null) != 1) throw new IOException("CAMERA_SAVE_NOT_VERIFIED");
            String[] columns = {"_id", "_display_name", "relative_path", "mime_type", "_size", "width", "height", "duration", "datetaken", "is_trashed", "is_pending"};
            try (Cursor row = resolver.query(uri, columns, null, null, null)) {
                if (row == null || !row.moveToFirst()) throw new IOException("CAMERA_SAVE_NOT_VERIFIED");
                boolean dimensions = row.getInt(5) == width && row.getInt(6) == height || row.getInt(5) == height && row.getInt(6) == width;
                if (row.getLong(0) != ContentUris.parseId(uri) || !dimensions || row.getLong(4) != bytes
                        || !(path + "/").equals(row.getString(2)) || !"video/mp4".equals(row.getString(3))
                        || row.getLong(7) <= 0 || Math.abs(row.getLong(7) - duration) > 1000 || row.getInt(9) != 0 || row.getInt(10) != 0)
                    throw new IOException("CAMERA_SAVE_NOT_VERIFIED");
                JSONObject result = new JSONObject().put("mediaId", row.getLong(0)).put("displayName", row.getString(1))
                        .put("relativePath", row.getString(2)).put("mimeType", row.getString(3)).put("sizeBytes", row.getLong(4))
                        .put("width", row.getInt(5)).put("height", row.getInt(6)).put("durationMs", row.getLong(7))
                        .put("dateTakenMs", row.getLong(8)).put("contentUri", uri.toString());
                if (row.moveToNext()) throw new IOException("CAMERA_SAVE_NOT_VERIFIED");
                published = true; return result;
            }
        } finally {
            if (!published) try { resolver.delete(uri, null, null); } catch (RuntimeException ignored) { android.util.Log.w("TakuCamera", "Could not remove unpublished video"); }
        }
    }
}

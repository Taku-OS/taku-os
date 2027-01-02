// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.content.Context;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import org.json.JSONObject;

/** Permission-checked, device-local binary transport. Call only on a bounded I/O worker. */
final class CallTryOnBridge implements TryOnFrameBridge {
    static final int MAX_JPEG = 400 * 1024;
    private static final Uri URI = Uri.parse("content://org.agentos.assistant.camera-tryon");
    private final Context context;
    // Retained for the full session: provider links death to this exact process lifetime.
    private final Binder deathAnchor = new Binder();
    private String session;
    private boolean recoveryRequired;

    static final class Failure extends Exception {
        final String code;
        Failure(String code) { super(code); this.code = code; }
    }
    static final class Frame {
        final byte[] jpeg;
        final long sequence, camera, stream, generation, copiedNs;
        final int width, height;
        Frame(byte[] jpeg, JSONObject json) throws Exception {
            this.jpeg = jpeg;
            sequence = number(json, "sourceSeq"); camera = number(json, "camera");
            stream = number(json, "stream"); generation = number(json, "generation");
            copiedNs = number(json, "copiedNs");
            width = dimension(json, "width"); height = dimension(json, "height");
        }
        boolean sameIdentity(Frame other) {
            return other != null && camera == other.camera && stream == other.stream && generation == other.generation;
        }
    }
    CallTryOnBridge(Context context) { this.context = context.getApplicationContext(); }
    boolean available() {
        try { return "available".equals(call("available", new Bundle()).getString("code")); }
        catch (Failure unavailable) { return false; }
    }

    @Override public String start(long durationMs) throws Failure {
        if (durationMs < 1 || durationMs > 180_000L) throw new Failure("bridge_invalid_duration");
        Bundle extras = new Bundle();
        extras.putLong("durationMs", durationMs); extras.putBinder("clientToken", deathAnchor);
        Bundle result;
        try { result = call("start", extras); }
        catch (Failure failure) {
            recoveryRequired = "recovery_required".equals(failure.code);
            throw failure;
        }
        try {
            String value = json(result).getString("session");
            if (!value.matches("[0-9a-f]{32}")) throw new IllegalArgumentException();
            session = value; return value;
        } catch (Exception ignored) { throw new Failure("bridge_invalid_response"); }
    }
    @Override public synchronized Frame source(long lastSequence) throws Failure {
        Bundle extras = sessionExtras(); extras.putLong("lastSourceSeq", lastSequence);
        Bundle result = call("source", extras);
        if (!result.getBoolean("available", false)) return null;
        try {
            byte[] jpeg = result.getByteArray("jpeg");
            validateJpeg(jpeg);
            Frame frame = new Frame(jpeg, json(result));
            if (frame.sequence <= lastSequence) throw new IllegalArgumentException();
            return frame;
        } catch (Exception ignored) { throw new Failure("bridge_invalid_frame"); }
    }
    @Override public synchronized boolean submit(byte[] jpeg, int width, int height, long sequence, Frame source) throws Failure {
        try {
            validateJpeg(jpeg);
            if (width < 1 || height < 1 || width > 1920 || height > 1920 || sequence < 1)
                throw new IllegalArgumentException();
            JSONObject header = new JSONObject().put("session", session).put("sequence", sequence)
                    .put("camera", source.camera).put("stream", source.stream).put("sourceStream", source.stream)
                    .put("generation", source.generation).put("width", width).put("height", height);
            Bundle extras = sessionExtras(); extras.putString("json", header.toString()); extras.putByteArray("jpeg", jpeg);
            Bundle result = call("return", extras);
            String code = result.getString("code", "");
            if ("accepted".equals(code)) return true;
            if ("stale_return".equals(code)) return false;
            throw new Failure("bridge_invalid_response");
        } catch (Failure failure) { throw failure; }
        catch (Exception ignored) { throw new Failure("bridge_invalid_return"); }
    }
    @Override public synchronized boolean stop() {
        if (session == null) return !recoveryRequired;
        try {
            Bundle result = call("stop", sessionExtras());
            boolean restored = json(result).optBoolean("restored", false);
            session = null; return restored;
        }
        catch (Exception ignored) { return false; }
    }
    private Bundle sessionExtras() throws Failure {
        if (session == null) throw new Failure("bridge_not_started");
        Bundle extras = new Bundle(); extras.putString("session", session); return extras;
    }
    private Bundle call(String method, Bundle extras) throws Failure {
        try {
            Bundle result = context.getContentResolver().call(URI, method, null, extras);
            if (result == null || !result.getBoolean("ok", false)) {
                String code = result == null ? "bridge_unavailable" : result.getString("code", "bridge_failed");
                throw new Failure(code != null && code.matches("[a-z_]{1,64}") ? code : "bridge_failed");
            }
            return result;
        } catch (Failure failure) { throw failure; }
        catch (Exception ignored) { throw new Failure("bridge_unavailable"); }
    }
    private static JSONObject json(Bundle result) throws Exception {
        String value = result.getString("json");
        if (value == null || value.length() > 16 * 1024) throw new IllegalArgumentException();
        return new JSONObject(value);
    }
    private static long number(JSONObject json, String key) throws Exception {
        Object raw = json.get(key);
        if (!(raw instanceof Long) && !(raw instanceof Integer)) throw new IllegalArgumentException();
        long value = ((Number) raw).longValue();
        if (value < 0) throw new IllegalArgumentException();
        return value;
    }
    private static int dimension(JSONObject json, String key) throws Exception {
        long value = number(json, key);
        if (value < 1 || value > 1920) throw new IllegalArgumentException();
        return (int) value;
    }
    private static void validateJpeg(byte[] value) {
        if (value == null || value.length < 4 || value.length > MAX_JPEG ||
                (value[0] & 255) != 255 || (value[1] & 255) != 216 ||
                (value[value.length - 2] & 255) != 255 || (value[value.length - 1] & 255) != 217)
            throw new IllegalArgumentException();
    }
}

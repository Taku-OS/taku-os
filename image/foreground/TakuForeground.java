/* Copyright (C) 2026 Taku OS. SPDX-License-Identifier: Apache-2.0 */
package com.android.server.wm;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.os.Binder;
import android.os.Process;
import android.os.UserHandle;
import android.util.Base64;
import android.view.Display;
import android.view.SurfaceControl;
import android.window.ScreenCaptureInternal;
import java.io.ByteArrayOutputStream;
import java.io.PrintWriter;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;

/** Authoritative display-0 protection facts. No accessibility content is read here. */
public final class TakuForeground {
    private static final AtomicLong KEYS = new AtomicLong();
    private static final AtomicLong FOCUS = new AtomicLong();
    private TakuForeground() {}
    public static void physicalKey() { KEYS.incrementAndGet(); }
    static void focusChanged(int displayId) { if (displayId == 0) FOCUS.incrementAndGet(); }

    private static JSONObject state(WindowManagerService service) throws Exception {
        DisplayContent display = service.mRoot.getDisplayContent(0);
        WindowState window = display == null ? null : display.mCurrentFocus;
        boolean[] secure = {false};
        if (display != null) display.forAllWindows(w -> {
            if (w.isVisible() && w.isSecureLocked()) secure[0] = true;
        }, true);
        boolean locked = service.isKeyguardLocked() || service.mPolicy.isKeyguardShowing();
        boolean on = display != null && display.getDisplayInfo().state == Display.STATE_ON;
        String code = locked ? "DEVICE_LOCKED" : secure[0] ? "SCREEN_SECURE" : !on ? "SCREEN_OFF"
                : window == null || window.mActivityRecord == null ? "FOREGROUND_UNAVAILABLE" : "OK";
        JSONObject result = new JSONObject().put("version", 1).put("code", code)
                .put("locked", locked).put("secure", secure[0]).put("on", on)
                .put("keyEpoch", KEYS.get()).put("focusEpoch", FOCUS.get());
        if (window != null && window.mActivityRecord != null) {
            Rect frame = window.getFrame();
            result.put("packageName", window.getOwningPackage()).put("uid", window.getOwningUid())
                    .put("userId", UserHandle.getUserId(window.getOwningUid()))
                    .put("activity", window.mActivityRecord.mActivityComponent.flattenToShortString())
                    .put("window", Integer.toHexString(System.identityHashCode(window)))
                    .put("left", frame.left).put("top", frame.top)
                    .put("width", frame.width()).put("height", frame.height())
                    .put("rotation", display.getDisplayInfo().rotation);
        }
        return result;
    }

    static int run(WindowManagerService service, String operation, PrintWriter out) {
        int uid = Binder.getCallingUid();
        if (uid != Process.SYSTEM_UID && uid != Process.SHELL_UID && uid != Process.ROOT_UID)
            throw new SecurityException("Taku foreground requires system or shell");
        if (!"state".equals(operation) && !"capture".equals(operation)) return -1;
        try {
            JSONObject before;
            SurfaceControl surface = null;
            Rect crop = null;
            synchronized (service.mGlobalLock) {
                before = state(service);
                if ("capture".equals(operation) && "OK".equals(before.getString("code"))) {
                    WindowState window = service.mRoot.getDisplayContent(0).mCurrentFocus;
                    surface = new SurfaceControl(window.getSurfaceControl(), "TakuForegroundCapture");
                    crop = new Rect(0, 0, before.getInt("width"), before.getInt("height"));
                }
            }
            if (surface != null) {
                ScreenCaptureInternal.ScreenshotHardwareBuffer capture = null;
                Bitmap bitmap = null;
                try {
                    // Capture the app surface only: our animated glow/takeover controls are siblings.
                    // Secure layers are never requested, including during a concurrent transition.
                    capture = ScreenCaptureInternal.captureLayers(new ScreenCaptureInternal.LayerCaptureArgs.Builder(surface)
                            .setSourceCrop(crop).setChildrenOnly(false)
                            .setSecureContentPolicy(android.window.ScreenCapture.ScreenCaptureParams.SECURE_CONTENT_POLICY_THROW_EXCEPTION)
                            .setProtectedContentPolicy(android.window.ScreenCapture.ScreenCaptureParams.PROTECTED_CONTENT_POLICY_THROW_EXCEPTION)
                            .build());
                    if (capture == null || capture.containsSecureLayers()) throw new IllegalStateException();
                    bitmap = capture.asBitmap();
                    if (bitmap == null) throw new IllegalStateException();
                    ByteArrayOutputStream png = new ByteArrayOutputStream();
                    if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, png) || png.size() > 4 * 1024 * 1024)
                        throw new IllegalStateException();
                    synchronized (service.mGlobalLock) {
                        JSONObject after = state(service);
                        if (!before.toString().equals(after.toString())) {
                            out.println(new JSONObject().put("version", 1).put("code", "FRAME_CHANGED"));
                            return 0;
                        }
                    }
                    before.put("png", Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP));
                } finally {
                    if (bitmap != null) bitmap.recycle();
                    if (capture != null && capture.getHardwareBuffer() != null) capture.getHardwareBuffer().close();
                    surface.release();
                }
            }
            out.println(before);
        } catch (Exception failure) {
            out.println("{\"version\":1,\"code\":\"FOREGROUND_UNAVAILABLE\"}");
        }
        return 0;
    }
}

// SPDX-License-Identifier: Apache-2.0
package org.agentos.hardware;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import org.json.JSONObject;

import java.io.FileNotFoundException;
import java.util.List;

/**
 * `content://org.agentos.hardware.open-access`. `call(method, json)` returns `Bundle.result` JSON with
 * `ok`; frames come from `openFile` pipes (`content read --uri …`). Contract:
 * system/hardware/contract/open-access.schema.json; agent guide: the taku-hardware skill.
 */
public final class HardwareProvider extends ContentProvider {
    @Override public boolean onCreate() {
        return true;
    }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        int uid = Binder.getCallingUid();
        Bundle out = new Bundle();
        JSONObject result;
        try {
            HardwareBroker broker = HardwareBroker.get(getContext());
            JSONObject request = arg == null || arg.isEmpty() ? new JSONObject() : new JSONObject(arg);
            long token = Binder.clearCallingIdentity();
            try {
                result = dispatch(broker, method, uid, request, extras);
            } finally {
                Binder.restoreCallingIdentity(token);
            }
        } catch (HardwareError error) {
            result = error(error.code, error.getMessage());
        } catch (org.json.JSONException bad) {
            result = error(HardwareError.INVALID_ARGUMENT, bad.getMessage());
        } catch (Exception failure) {
            Log.e(HardwareBroker.TAG, method, failure);
            result = error(HardwareError.IO_ERROR, String.valueOf(failure.getMessage()));
        }
        out.putString("result", result.toString());
        return out;
    }

    private static JSONObject dispatch(HardwareBroker broker, String method, int uid, JSONObject request, Bundle extras) throws Exception {
        switch (method == null ? "" : method) {
            case "status":
                broker.gate.requireAny(uid, AccessGate.SCOPE_CAMERA_READ, AccessGate.SCOPE_PERIPHERAL_IO);
                return broker.status();
            case "camera/info":
                broker.gate.require(uid, AccessGate.SCOPE_CAMERA_READ);
                return broker.cameraInfo();
            case "camera/snapshot":
                return broker.snapshot(uid, request);
            case "camera/stream/open":
                return broker.streamOpen(uid, request);
            case "camera/consumer/attach":
                return broker.attachConsumer(uid, extras);
            case "camera/consumer/detach":
                return broker.detachConsumer(uid, request);
            case "lease/heartbeat":
                return broker.heartbeat(uid, request);
            case "lease/close":
                return broker.close(uid, request);
            case "estop":
                broker.gate.requireAny(uid, AccessGate.SCOPE_CAMERA_READ, AccessGate.SCOPE_PERIPHERAL_IO);
                return broker.emergencyStop(request.optString("reason", "agent request uid " + uid));
            case "estop/clear":
                if (!broker.trustedUid(uid)) throw new HardwareError(HardwareError.PERMISSION_DENIED, "clear needs a system caller and the user's confirmation");
                return broker.requestClear();
            default:
                throw new HardwareError(HardwareError.INVALID_ARGUMENT, "unknown method " + method);
        }
    }

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        int uid = Binder.getCallingUid();
        if (!"r".equals(mode)) throw new FileNotFoundException("read-only");
        List<String> path = uri.getPathSegments();
        long token = Binder.clearCallingIdentity();
        try {
            HardwareBroker broker = HardwareBroker.get(getContext());
            if (path.size() == 3 && "camera".equals(path.get(0)) && "snapshot".equals(path.get(1))) return broker.openSnapshot(uid, path.get(2));
            if (path.size() == 3 && "camera".equals(path.get(0)) && "stream".equals(path.get(1))) return broker.openStream(uid, path.get(2));
            throw new FileNotFoundException("unknown uri");
        } catch (HardwareError error) {
            throw new FileNotFoundException(error.getMessage());
        } catch (FileNotFoundException missing) {
            throw missing;
        } catch (Exception failure) {
            throw new FileNotFoundException(String.valueOf(failure.getMessage()));
        } finally {
            Binder.restoreCallingIdentity(token);
        }
    }

    static JSONObject error(String code, String message) {
        try {
            return new JSONObject().put("ok", false).put("code", code).put("message", message == null ? code : message);
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String sort) { return null; }
    @Override public String getType(Uri uri) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int delete(Uri uri, String selection, String[] args) { return 0; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { return 0; }
}

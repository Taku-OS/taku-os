// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.agentos.assistant;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.os.SystemClock;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Signed-caller-only Binder bridge allowing org.taku.tryon to use the device's signed-in Taku account
 * for DevKit realtime sessions and image services without ever exposing the user's Supabase JWT.
 */
public final class TryOnDevkitProvider extends ContentProvider {
    public static final String AUTHORITY = "org.agentos.assistant.tryon-devkit";
    private static final String TRYON_PACKAGE = "org.taku.tryon";
    private static final String PERMISSION = "org.agentos.assistant.permission.CALL_TRY_ON";

    private static final ExecutorService CLEANUP = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "tryon-devkit-io");
        t.setDaemon(true);
        return t;
    });

    private static final class ActiveLease {
        final IBinder token;
        final IBinder.DeathRecipient death;
        final long startedElapsedMs;
        ActiveLease(IBinder token, IBinder.DeathRecipient death, long startedElapsedMs) {
            this.token = token;
            this.death = death;
            this.startedElapsedMs = startedElapsedMs;
        }
    }

    private static final Map<String, ActiveLease> ACTIVE_LEASES = new ConcurrentHashMap<>();

    @Override public boolean onCreate() {
        return true;
    }

    private boolean trustedCaller() {
        Context ctx = getContext();
        if (ctx == null) return false;
        int uid = Binder.getCallingUid();
        if (!TRYON_PACKAGE.equals(getCallingPackage())
                || ctx.checkCallingPermission(PERMISSION) != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        try {
            return uid == ctx.getPackageManager().getPackageUid(TRYON_PACKAGE, 0);
        } catch (PackageManager.NameNotFoundException absent) {
            return false;
        }
    }

    private static Bundle failure(String code) {
        Bundle out = new Bundle();
        out.putBoolean("ok", false);
        out.putString("code", code != null && code.matches("[a-z0-9_]{1,64}") ? code : "taku_service_unavailable");
        return out;
    }

    @Override public Bundle call(String method, String arg, Bundle extras) {
        if (!trustedCaller()) return failure("caller_denied");
        if (arg != null || method == null) return failure("invalid_request");
        Context ctx = getContext();
        if (ctx == null) return failure("taku_service_unavailable");
        final long identity = Binder.clearCallingIdentity();
        try {
            TryOnDevkitGateway gateway = new TryOnDevkitGateway(ctx);
            switch (method) {
                case "status": {
                    Bundle out = new Bundle();
                    out.putBoolean("ok", true);
                    out.putBoolean("signedIn", gateway.isSignedIn());
                    return out;
                }
                case "startSession":
                    return handleStartSession(ctx, gateway, extras);
                case "completeSession":
                    return handleCompleteSession(gateway, extras);
                case "generateGarment":
                    return handleGenerateGarment(gateway, extras);
                case "matteReference":
                    return handleMatteReference(gateway, extras);
                default:
                    return failure("invalid_request");
            }
        } catch (TryOnDevkitGateway.Failure f) {
            return failure(f.code);
        } catch (IllegalArgumentException bad) {
            return failure("invalid_request");
        } catch (Exception unexpected) {
            return failure("taku_service_unavailable");
        } finally {
            Binder.restoreCallingIdentity(identity);
        }
    }

    private Bundle handleStartSession(Context ctx, TryOnDevkitGateway gateway, Bundle extras)
            throws TryOnDevkitGateway.Failure {
        if (extras == null) return failure("invalid_request");
        String capabilityId = extras.getString("capabilityId", "");
        String region = extras.getString("region", null);
        String requestId = extras.getString("requestId", null);
        IBinder clientToken = extras.getBinder("clientToken");
        if (clientToken == null || !clientToken.isBinderAlive()) return failure("client_gone");

        TryOnDevkitGateway.SessionLease lease = gateway.startSession(capabilityId, region, requestId);
        long startedAt = SystemClock.elapsedRealtime();
        Context appCtx = ctx.getApplicationContext();
        IBinder.DeathRecipient death = () -> settleDeadLease(appCtx, lease.leaseId, startedAt);
        try {
            clientToken.linkToDeath(death, 0);
            ACTIVE_LEASES.put(lease.leaseId, new ActiveLease(clientToken, death, startedAt));
        } catch (RemoteException dead) {
            settleDeadLease(appCtx, lease.leaseId, startedAt);
            return failure("client_gone");
        }

        Bundle out = new Bundle();
        out.putBoolean("ok", true);
        out.putString("leaseId", lease.leaseId);
        out.putString("capabilityId", lease.capabilityId);
        out.putString("ephemeralToken", lease.ephemeralToken);
        out.putString("authMode", lease.authMode);
        out.putString("upstreamEndpoint", lease.upstreamEndpoint);
        out.putString("pricingMode", lease.pricingMode);
        out.putInt("maxDurationSeconds", lease.maxDurationSeconds);
        return out;
    }

    private Bundle handleCompleteSession(TryOnDevkitGateway gateway, Bundle extras) {
        if (extras == null) return failure("invalid_request");
        String leaseId = extras.getString("leaseId", "");
        String status = extras.getString("status", "completed");
        int duration = extras.getInt("reportedDurationSeconds", 0);
        releaseLeaseAnchor(leaseId);
        boolean ok = gateway.completeSession(leaseId, status, duration);
        Bundle out = new Bundle();
        out.putBoolean("ok", ok);
        out.putString("code", ok ? "completed" : "taku_service_unavailable");
        return out;
    }

    private Bundle handleGenerateGarment(TryOnDevkitGateway gateway, Bundle extras)
            throws TryOnDevkitGateway.Failure, IOException {
        if (extras == null) return failure("invalid_request");
        String prompt = extras.getString("prompt", "");
        byte[] imageBytes = gateway.generateGarment(prompt);
        ParcelFileDescriptor readEnd = pipeBytes(imageBytes);
        Bundle out = new Bundle();
        out.putBoolean("ok", true);
        out.putParcelable("imageFd", readEnd);
        return out;
    }

    private Bundle handleMatteReference(TryOnDevkitGateway gateway, Bundle extras)
            throws TryOnDevkitGateway.Failure, IOException {
        if (extras == null) return failure("invalid_request");
        String mode = extras.getString("mode", "");
        String garment = extras.getString("garment", null);
        ParcelFileDescriptor inputFd = extras.getParcelable("inputFd", ParcelFileDescriptor.class);
        if (inputFd == null) return failure("invalid_request");
        byte[] croppedJpeg = readBoundedFd(inputFd, TryOnDevkitGateway.MAX_MATTING_INPUT_BYTES);
        try {
            byte[] pngBytes = gateway.matteReference(mode, croppedJpeg, garment);
            ParcelFileDescriptor readEnd = pipeBytes(pngBytes);
            Bundle out = new Bundle();
            out.putBoolean("ok", true);
            out.putParcelable("imageFd", readEnd);
            return out;
        } finally {
            Arrays.fill(croppedJpeg, (byte) 0);
        }
    }

    private static void releaseLeaseAnchor(String leaseId) {
        if (leaseId == null) return;
        ActiveLease active = ACTIVE_LEASES.remove(leaseId);
        if (active != null) {
            try { active.token.unlinkToDeath(active.death, 0); }
            catch (NoSuchElementException ignored) { }
        }
    }

    private static void settleDeadLease(Context appCtx, String leaseId, long startedAt) {
        releaseLeaseAnchor(leaseId);
        int elapsed = (int) Math.max(0, (SystemClock.elapsedRealtime() - startedAt + 999) / 1000);
        CLEANUP.execute(() -> new TryOnDevkitGateway(appCtx).completeSession(leaseId, "completed", elapsed));
    }

    private static ParcelFileDescriptor pipeBytes(byte[] bytes) throws IOException {
        ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createReliablePipe();
        ParcelFileDescriptor readEnd = pipe[0];
        ParcelFileDescriptor writeEnd = pipe[1];
        CLEANUP.execute(() -> {
            try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(writeEnd)) {
                out.write(bytes);
                out.flush();
            } catch (IOException ignored) {
                try { writeEnd.close(); } catch (IOException alsoIgnored) { }
            } finally {
                Arrays.fill(bytes, (byte) 0);
            }
        });
        return readEnd;
    }

    private static byte[] readBoundedFd(ParcelFileDescriptor fd, int maxBytes) throws IOException {
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(fd);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (out.size() + n > maxBytes) throw new IllegalArgumentException("input_too_large");
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        }
    }

    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String sort) {
        throw new UnsupportedOperationException();
    }
    @Override public String getType(Uri u) { return "application/vnd.taku.tryon-devkit+json"; }
    @Override public Uri insert(Uri u, ContentValues v) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri u, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}

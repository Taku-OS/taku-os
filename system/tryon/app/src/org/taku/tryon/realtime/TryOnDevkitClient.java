// SPDX-License-Identifier: LicenseRef-Taku-OS-Internal
package org.taku.tryon.realtime;

import android.content.Context;
import android.content.pm.ProviderInfo;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.UUID;

/**
 * Binder client for org.agentos.assistant.tryon-devkit.
 * Keeps the user's Taku Supabase JWT isolated inside org.agentos.assistant.
 */
final class TryOnDevkitClient {
    static final String AUTHORITY = "org.agentos.assistant.tryon-devkit";
    private static final String ASSISTANT_PACKAGE = "org.agentos.assistant";
    private static final Uri ENDPOINT = Uri.parse("content://" + AUTHORITY);
    private static final int MAX_GARMENT_BYTES = 3 * 1024 * 1024;
    private static final int MAX_MATTING_BYTES = 8 * 1024 * 1024;

    private TryOnDevkitClient() {}

    static final class Failure extends Exception {
        final String code;
        Failure(String code) {
            super(code);
            this.code = code == null || code.isBlank() ? "taku_service_unavailable" : code;
        }
    }

    static final class Lease {
        final String leaseId;
        final String capabilityId;
        final String ephemeralToken;
        final String authMode;
        final String upstreamEndpoint;
        final String pricingMode;
        final int maxDurationSeconds;

        Lease(String leaseId, String capabilityId, String ephemeralToken, String authMode,
                String upstreamEndpoint, String pricingMode, int maxDurationSeconds) {
            this.leaseId = leaseId;
            this.capabilityId = capabilityId;
            this.ephemeralToken = ephemeralToken;
            this.authMode = authMode;
            this.upstreamEndpoint = upstreamEndpoint;
            this.pricingMode = pricingMode;
            this.maxDurationSeconds = maxDurationSeconds;
        }
    }

    private static boolean providerTrusted(Context context) {
        if (context == null) return false;
        try {
            ProviderInfo info = context.getPackageManager().resolveContentProvider(AUTHORITY, 0);
            return info != null && ASSISTANT_PACKAGE.equals(info.packageName);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    static boolean isSignedIn(Context context) {
        return Boolean.TRUE.equals(signInStatus(context));
    }

    // Only a confirmed sign-out can authorize the saved-key fallback.
    static Boolean signInStatus(Context context) {
        if (!providerTrusted(context)) return null;
        try {
            Bundle reply = context.getContentResolver().call(ENDPOINT, "status", null, new Bundle());
            if (reply == null || !reply.getBoolean("ok", false)) return null;
            return reply.get("signedIn") instanceof Boolean value ? value : null;
        } catch (RuntimeException unavailable) {
            return null;
        }
    }

    static Lease startSession(Context context, String capabilityId, String region, IBinder clientToken)
            throws Failure {
        if (!providerTrusted(context)) throw new Failure("taku_not_signed_in");
        Bundle args = new Bundle();
        args.putString("capabilityId", capabilityId);
        if (region != null && !region.isEmpty()) args.putString("region", region);
        args.putString("requestId", UUID.randomUUID().toString());
        args.putBinder("clientToken", clientToken);
        Bundle reply;
        try {
            reply = context.getContentResolver().call(ENDPOINT, "startSession", null, args);
        } catch (RuntimeException unavailable) {
            throw new Failure("taku_service_unavailable");
        }
        if (reply == null) throw new Failure("taku_service_unavailable");
        if (!reply.getBoolean("ok", false)) {
            throw new Failure(reply.getString("code", "taku_service_unavailable"));
        }
        String leaseId = reply.getString("leaseId", "");
        String token = reply.getString("ephemeralToken", "");
        if (leaseId.isEmpty() || token.isEmpty()) throw new Failure("taku_service_unavailable");
        return new Lease(
                leaseId,
                reply.getString("capabilityId", capabilityId),
                token,
                reply.getString("authMode", ""),
                reply.getString("upstreamEndpoint", ""),
                reply.getString("pricingMode", ""),
                Math.max(1, reply.getInt("maxDurationSeconds", 60)));
    }

    static boolean completeSession(Context context, String leaseId, String status, int reportedDurationSeconds) {
        if (leaseId == null || leaseId.isEmpty() || !providerTrusted(context)) return false;
        Bundle args = new Bundle();
        args.putString("leaseId", leaseId);
        args.putString("status", status);
        args.putInt("reportedDurationSeconds", Math.max(0, reportedDurationSeconds));
        try {
            Bundle reply = context.getContentResolver().call(ENDPOINT, "completeSession", null, args);
            return reply != null && reply.getBoolean("ok", false);
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    static byte[] generateGarment(Context context, String prompt) throws Failure {
        if (!providerTrusted(context)) throw new Failure("taku_not_signed_in");
        Bundle args = new Bundle();
        args.putString("prompt", prompt);
        Bundle reply;
        try {
            reply = context.getContentResolver().call(ENDPOINT, "generateGarment", null, args);
        } catch (RuntimeException unavailable) {
            throw new Failure("taku_service_unavailable");
        }
        return readImageReply(reply, MAX_GARMENT_BYTES);
    }

    static byte[] matteReference(Context context, String mode, byte[] croppedJpeg, String garment) throws Failure {
        if (!providerTrusted(context)) throw new Failure("taku_not_signed_in");
        ParcelFileDescriptor readEnd = null;
        try {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createReliablePipe();
            readEnd = pipe[0];
            ParcelFileDescriptor writeEnd = pipe[1];
            byte[] copy = croppedJpeg.clone();
            Thread writer = new Thread(() -> {
                try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(writeEnd)) {
                    out.write(copy);
                    out.flush();
                } catch (IOException ignored) {
                    try { writeEnd.close(); } catch (IOException alsoIgnored) { }
                } finally {
                    Arrays.fill(copy, (byte) 0);
                }
            }, "tryon-devkit-matte-in");
            writer.setDaemon(true);
            writer.start();

            Bundle args = new Bundle();
            args.putString("mode", mode);
            if (garment != null) args.putString("garment", garment);
            args.putParcelable("inputFd", readEnd);
            Bundle reply = context.getContentResolver().call(ENDPOINT, "matteReference", null, args);
            return readImageReply(reply, MAX_MATTING_BYTES);
        } catch (Failure expected) {
            throw expected;
        } catch (Exception unavailable) {
            throw new Failure("taku_service_unavailable");
        } finally {
            if (readEnd != null) {
                try { readEnd.close(); } catch (IOException ignored) { }
            }
        }
    }

    private static byte[] readImageReply(Bundle reply, int maxBytes) throws Failure {
        if (reply == null) throw new Failure("taku_service_unavailable");
        if (!reply.getBoolean("ok", false)) {
            throw new Failure(reply.getString("code", "taku_service_unavailable"));
        }
        ParcelFileDescriptor fd = reply.getParcelable("imageFd", ParcelFileDescriptor.class);
        if (fd == null) throw new Failure("taku_service_unavailable");
        try (InputStream in = new ParcelFileDescriptor.AutoCloseInputStream(fd);
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[16 * 1024];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (out.size() + n > maxBytes) throw new Failure("taku_service_unavailable");
                out.write(buf, 0, n);
            }
            byte[] bytes = out.toByteArray();
            if (bytes.length < 16) throw new Failure("taku_service_unavailable");
            return bytes;
        } catch (Failure expected) {
            throw expected;
        } catch (IOException io) {
            throw new Failure("taku_service_unavailable");
        }
    }
}

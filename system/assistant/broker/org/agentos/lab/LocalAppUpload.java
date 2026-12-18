package org.agentos.lab;

import android.os.Bundle;
import android.os.SystemClock;
import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.util.Arrays;
import java.util.Set;

/**
 * The system local app installer's upload protocol: stage the APK in bounded chunks, then wait
 * while the installer shows its approval card. LocalAppCli and the Assistant both submit here.
 */
public final class LocalAppUpload {
    private static final long MAX_BYTES = 64 * 1024 * 1024;
    private static final int CHUNK_BYTES = 131072;
    private static final long DECISION_MS = 420_000;

    /** One call to content://org.agentos.localinstaller as the trusted caller. */
    public interface Installer {
        Bundle call(String method, String arg, Bundle extras) throws Exception;
    }

    /** Told once, when the approval card is up. */
    public interface Waiting {
        void forUser(String packageName);
    }

    public record Result(boolean installed, String packageName) {}

    /** An install that did not happen although the user did not decline it: a short code and its detail. */
    public static final class Failure extends IOException {
        public static final String INSTALLER_BUSY = "INSTALLER_BUSY";
        public static final String APPROVAL_TIMEOUT = "APPROVAL_TIMEOUT";
        public static final String APPROVAL_FAILED = "APPROVAL_FAILED";
        public static final String INSTALL_FAILED = "INSTALL_FAILED";
        private static final Set<String> CODES = Set.of(INSTALLER_BUSY, APPROVAL_TIMEOUT, APPROVAL_FAILED, INSTALL_FAILED);
        private final String code;

        public Failure(String code, String detail) {
            super(code + ": " + detail);
            this.code = CODES.contains(code) ? code : INSTALL_FAILED;
        }

        public String code() {
            return code;
        }
    }

    /**
     * Installed or declined by the user; anything else throws a [Failure]. The caller opens [apk],
     * so it decides how the path may resolve. With a [packageName] the installer rejects an APK
     * that declares any other package.
     */
    public static Result submit(Installer installer, FileChannel apk, String owner, String packageName, Waiting waiting) throws Failure {
        try {
            return upload(installer, apk, owner, packageName, waiting);
        } catch (Failure coded) {
            throw coded;
        } catch (Exception failed) {
            throw new Failure(Failure.INSTALL_FAILED, String.valueOf(failed));
        }
    }

    private static Result upload(Installer installer, FileChannel apk, String owner, String packageName, Waiting waiting) throws Exception {
        long size = apk.size();
        if (size <= 0 || size > MAX_BYTES) throw new IOException("APK exceeds the size limit");
        Bundle request = new Bundle();
        if (owner != null && !owner.isBlank()) request.putString("owner", owner);
        if (packageName != null) request.putString("package", packageName);
        String id;
        try {
            id = installer.call("begin", null, request).getString("id");
        } catch (IllegalStateException refused) {
            if (Failure.INSTALLER_BUSY.equals(refused.getMessage()))
                throw new Failure(Failure.INSTALLER_BUSY, "Another install is in progress");
            throw refused;
        }
        InputStream bytes = Channels.newInputStream(apk);
        byte[] buffer = new byte[CHUNK_BYTES];
        int offset = 0, count;
        while ((count = bytes.read(buffer)) != -1) {
            Bundle chunk = new Bundle();
            chunk.putInt("offset", offset);
            chunk.putByteArray("bytes", count == buffer.length ? buffer : Arrays.copyOf(buffer, count));
            installer.call("append", id, chunk);
            offset += count;
        }
        Bundle complete = new Bundle();
        complete.putLong("size", size);
        installer.call("finish", id, complete);
        long deadline = SystemClock.elapsedRealtime() + DECISION_MS;
        boolean shown = false;
        while (SystemClock.elapsedRealtime() < deadline) {
            Bundle status = installer.call("status", id, null);
            String state = status.getString("state"), name = status.getString("package");
            if ("installed".equals(state)) return new Result(true, name);
            if ("cancelled".equals(state)) return new Result(false, name);
            // An installer from before failure codes reports none: its failure counts as a failed install.
            if ("failed".equals(state)) throw new Failure(status.getString("code", Failure.INSTALL_FAILED), status.getString("error"));
            if ("waiting_for_user".equals(state) && !shown) {
                waiting.forUser(name);
                shown = true;
            }
            SystemClock.sleep(250);
        }
        throw new Failure(Failure.INSTALL_FAILED, "Timed out waiting for installation");
    }

    private LocalAppUpload() {}
}

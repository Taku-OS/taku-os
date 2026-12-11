package org.agentos.lab;

import android.app.ActivityManager;
import android.content.AttributionSource;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.Arrays;

public final class LocalAppCli {
    private static final String SERVICE = "org.agentos.localinstaller";

    // app_process uses an external provider token, like the Android content command.
    private static final class Provider implements AutoCloseable {
        final IBinder token = new Binder();
        final Class<?> managerType = Class.forName("android.app.IActivityManager");
        final Object manager = ActivityManager.class.getMethod("getService").invoke(null);
        final Method call = Class.forName("android.content.IContentProvider").getMethod("call",
                AttributionSource.class, String.class, String.class, String.class, Bundle.class);
        final AttributionSource identity = new AttributionSource.Builder(android.os.Process.myUid())
                .setPackageName(android.os.Process.myUid() == 1000 ? "android"
                        : android.os.Process.myUid() == 2000 ? "com.android.shell" : null).build();
        final Object provider;
        Provider() throws Exception {
            Object holder = managerType.getMethod("getContentProviderExternal", String.class, int.class, IBinder.class, String.class)
                    .invoke(manager, SERVICE, 0, token, "taku-local-install");
            if (holder == null) throw new IOException("Local app installer unavailable");
            provider = holder.getClass().getField("provider").get(holder);
        }
        Bundle call(String method, String arg, Bundle extras) throws Exception {
            return (Bundle) call.invoke(provider, identity, SERVICE, method, arg, extras);
        }
        @Override public void close() throws Exception {
            managerType.getMethod("removeContentProviderExternalAsUser", String.class, IBinder.class, int.class)
                    .invoke(manager, SERVICE, token, 0);
        }
    }

    private static int submit(String[] args) throws Exception {
        if (args.length != 1) throw new IllegalArgumentException("Pass one aligned, unsigned APK");
        int uid = android.os.Process.myUid();
        if (uid != 0 && uid != android.os.Process.SYSTEM_UID && uid != android.os.Process.SHELL_UID) {
            throw new SecurityException("Untrusted installer caller");
        }
        Looper.prepareMainLooper();
        Object thread = Class.forName("android.app.ActivityThread").getMethod("systemMain").invoke(null);
        Context context = (Context) thread.getClass().getMethod("getSystemContext").invoke(thread);
        PackageManager pm = context.getPackageManager();
        var provider = pm.resolveContentProvider(SERVICE, 0);
        if (provider == null || !SERVICE.equals(provider.packageName)
                || (provider.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) == 0
                || pm.checkSignatures("android", SERVICE) != PackageManager.SIGNATURE_MATCH) {
            throw new SecurityException("Trusted local app installer unavailable");
        }
        try (Provider client = new Provider()) {
            if ("--check".equals(args[0])) {
                if (!client.call("check", null, null).getBoolean("ready")) throw new IOException("Installer unavailable");
                return 0;
            }
            return upload(client, new File(args[0]));
        }
    }

    private static int upload(Provider client, File file) throws Exception {
        try (FileInputStream apk = new FileInputStream(file)) {
            long size = apk.getChannel().size();
            if (size <= 0 || size > 64 * 1024 * 1024) throw new IOException("APK exceeds the size limit");
            Bundle request = new Bundle();
            String thread = System.getenv("CODEX_THREAD_ID");
            if (thread != null && !thread.isBlank()) request.putString("owner", thread);
            String id = client.call("begin", null, request).getString("id");
            byte[] buffer = new byte[131072];
            int offset = 0, count;
            while ((count = apk.read(buffer)) != -1) {
                Bundle chunk = new Bundle();
                chunk.putInt("offset", offset);
                chunk.putByteArray("bytes", count == buffer.length ? buffer : Arrays.copyOf(buffer, count));
                client.call("append", id, chunk);
                offset += count;
            }
            Bundle complete = new Bundle();
            complete.putLong("size", size);
            client.call("finish", id, complete);
            long deadline = SystemClock.elapsedRealtime() + 420000;
            boolean shown = false;
            while (SystemClock.elapsedRealtime() < deadline) {
                Bundle status = client.call("status", id, null);
                String state = status.getString("state"), name = status.getString("package");
                if ("installed".equals(state)) {
                    System.out.println("INSTALL_STATUS=installed PACKAGE=" + name);
                    return 0;
                }
                if ("cancelled".equals(state)) {
                    System.err.println("INSTALL_STATUS=cancelled PACKAGE=" + name);
                    return 4;
                }
                if ("failed".equals(state)) throw new IOException(status.getString("error"));
                if ("waiting_for_user".equals(state) && !shown) {
                    System.err.println("INSTALL_STATUS=waiting_for_user PACKAGE=" + name);
                    shown = true;
                }
                SystemClock.sleep(250);
            }
            throw new IOException("Timed out waiting for installation");
        }
    }

    public static void main(String[] args) {
        try {
            System.exit(submit(args));
        } catch (Exception failure) {
            Throwable cause = failure instanceof java.lang.reflect.InvocationTargetException && failure.getCause() != null
                    ? failure.getCause() : failure;
            System.err.println("INSTALL_STATUS=failed " + cause);
            System.exit(1);
        }
    }
}

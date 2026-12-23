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
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.channels.FileChannel;
import java.nio.file.StandardOpenOption;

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
        /** The installer's own exception, as a direct provider call would throw it. */
        Bundle call(String method, String arg, Bundle extras) throws Exception {
            try {
                return (Bundle) call.invoke(provider, identity, SERVICE, method, arg, extras);
            } catch (java.lang.reflect.InvocationTargetException thrown) {
                throw thrown.getCause() instanceof Exception cause ? cause : thrown;
            }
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
        LocalAppUpload.Result result;
        try (FileChannel apk = FileChannel.open(file.toPath(), StandardOpenOption.READ)) {
            result = LocalAppUpload.submit(client::call, apk, System.getenv("CODEX_THREAD_ID"), null,
                    name -> System.err.println("INSTALL_STATUS=waiting_for_user PACKAGE=" + name));
        }
        if (!result.installed()) {
            System.err.println("INSTALL_STATUS=cancelled PACKAGE=" + result.packageName());
            return 4;
        }
        System.out.println("INSTALL_STATUS=installed PACKAGE=" + result.packageName());
        return 0;
    }

    public static void main(String[] args) {
        try {
            System.exit(submit(args));
        } catch (Exception failure) {
            Throwable cause = failure instanceof java.lang.reflect.InvocationTargetException && failure.getCause() != null
                    ? failure.getCause() : failure;
            System.err.println("INSTALL_STATUS=failed " + (cause instanceof LocalAppUpload.Failure coded ? coded.getMessage() : cause));
            System.exit(1);
        }
    }
}

package org.taku.camera.effect;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.res.XmlResourceParser;
import android.os.Bundle;
import android.os.Process;
import android.util.TypedValue;
import com.google.mlkit.common.internal.CommonComponentRegistrar;
import com.google.mlkit.common.sdkinternal.MlKitContext;
import com.google.mlkit.vision.common.internal.VisionCommonRegistrar;
import com.google.mlkit.vision.segmentation.internal.SegmentationRegistrar;
import java.io.File;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import org.xmlpull.v1.XmlPullParser;

/** Development-only app_process payload; never installs or launches a camera app. */
public final class MlKitRuntime {
    private MlKitRuntime() {}

    /** Creates real APK-backed resources and private ContextImpl storage without installation. */
    public static Context createContext(Context ignoredBase) throws Exception {
        String classpath = System.getenv("CLASSPATH");
        if (classpath == null) throw new IllegalStateException("Runtime APK CLASSPATH is absent");
        File apk = null;
        for (String entry : classpath.split(File.pathSeparator)) {
            File candidate = new File(entry).getCanonicalFile();
            if (candidate.getName().equals("taku-camera-effect.apk") && candidate.isFile()) {
                if (apk != null) throw new IllegalStateException("Ambiguous runtime APK CLASSPATH");
                apk = candidate;
            }
        }
        String backend = (String) Class.forName("android.os.SystemProperties").getMethod("get", String.class)
                .invoke(null, "ro.taku.camera.bridge");
        EffectBridgeProfile profile = EffectBridgeProfile.select(backend);
        boolean systemRuntime = profile.framework && apk != null
                && "/system_ext/framework/taku-camera-effect.apk".equals(apk.getPath());
        if (apk == null || (profile.framework ? !systemRuntime
                : !apk.getPath().startsWith("/data/local/tmp/taku-camera-effect/runtime-")))
            throw new IllegalStateException("Expected a controlled MLKit runtime APK");
        if (systemRuntime && (java.nio.file.Files.isSymbolicLink(apk.toPath()) || apk.canWrite()))
            throw new IllegalStateException("Pixel camera runtime must be a read-only system APK");
        File data = systemRuntime ? new File(profile.runtimeRoot, "mlkit-data")
                : new File(apk.getParentFile(), "mlkit-data");
        if (java.nio.file.Files.isSymbolicLink(data.toPath()) || !data.getCanonicalPath().equals(data.getPath()))
            throw new IllegalStateException("MLKit data link refused");
        if (!data.isDirectory() && !data.mkdirs()) throw new IllegalStateException("Private MLKit data unavailable");
        ApplicationInfo info = new ApplicationInfo();
        info.packageName = "org.taku.camera.effect.runtime";
        info.sourceDir = apk.getPath();
        info.publicSourceDir = apk.getPath();
        info.dataDir = data.getPath();
        info.deviceProtectedDataDir = data.getPath();
        ApplicationInfo.class.getField("credentialProtectedDataDir").set(info, data.getPath());
        info.nativeLibraryDir = systemRuntime ? "/system_ext/lib64/taku-camera-effect"
                : new File(apk.getParentFile(), "lib").getPath();
        info.uid = Process.myUid();
        info.targetSdkVersion = 36;
        info.flags = ApplicationInfo.FLAG_HAS_CODE;
        info.enabled = true;
        Class<?> activityThread = Class.forName("android.app.ActivityThread");
        Object thread = activityThread.getMethod("currentActivityThread").invoke(null);
        if (thread == null) throw new IllegalStateException("ActivityThread must be prepared before MLKit context");
        Class<?> compatibility = Class.forName("android.content.res.CompatibilityInfo");
        Object defaults = compatibility.getField("DEFAULT_COMPATIBILITY_INFO").get(null);
        Object loaded = activityThread.getMethod("getPackageInfoNoCheck", ApplicationInfo.class, compatibility)
                .invoke(thread, info, defaults);
        // app_process already loaded the same APK. A second package classloader
        // would notify PackageManager about this deliberately uninstalled payload.
        // Reuse the existing loader without granting package_service access.
        for (String name : new String[] {"mClassLoader", "mDefaultClassLoader"}) {
            java.lang.reflect.Field field = loaded.getClass().getDeclaredField(name);
            field.setAccessible(true);
            field.set(loaded, MlKitRuntime.class.getClassLoader());
        }
        Class<?> contextImpl = Class.forName("android.app.ContextImpl");
        Method create = contextImpl.getDeclaredMethod("createAppContext", activityThread,
                Class.forName("android.app.LoadedApk"));
        create.setAccessible(true);
        Context application = (Context) create.invoke(null, thread, loaded);
        // This root payload has a private device-protected directory, so SDK
        // preferences do not depend on UserManager's credential-unlock state.
        application = application.createDeviceProtectedStorageContext();
        if (application == null || !application.isDeviceProtectedStorage())
            throw new IllegalStateException("Private device-protected MLKit context unavailable");
        PackageManager localMetadata = packageMetadata(application, info);
        return new ContextWrapper(application) {
            @Override public Context getApplicationContext() { return this; }
            @Override public ClassLoader getClassLoader() { return MlKitRuntime.class.getClassLoader(); }
            @Override public PackageManager getPackageManager() { return localMetadata; }
        };
    }

    /** Reads this uninstalled payload's own manifest; never queries installed packages. */
    private static PackageManager packageMetadata(Context application, ApplicationInfo info) throws Exception {
        final String android = "http://schemas.android.com/apk/res/android";
        PackageInfo own = new PackageInfo();
        own.applicationInfo = info;
        info.metaData = new Bundle();
        ArrayList<String> permissions = new ArrayList<>();
        int applicationDepth = -1;
        try (XmlResourceParser parser = application.getAssets().openXmlResourceParser("AndroidManifest.xml")) {
            for (int event = parser.getEventType(); event != XmlPullParser.END_DOCUMENT; event = parser.next()) {
                if (event == XmlPullParser.END_TAG && parser.getDepth() == applicationDepth) applicationDepth = -1;
                if (event != XmlPullParser.START_TAG) continue;
                if ("manifest".equals(parser.getName())) {
                    own.packageName = parser.getAttributeValue(null, "package");
                    int low = parser.getAttributeIntValue(android, "versionCode", 0);
                    int high = parser.getAttributeIntValue(android, "versionCodeMajor", 0);
                    own.setLongVersionCode(((long) high << 32) | (low & 0xffffffffL));
                    int versionName = parser.getAttributeResourceValue(android, "versionName", 0);
                    own.versionName = versionName == 0 ? parser.getAttributeValue(android, "versionName")
                            : application.getString(versionName);
                } else if ("application".equals(parser.getName())) {
                    applicationDepth = parser.getDepth();
                    if (parser.getAttributeBooleanValue(android, "debuggable", false)) info.flags |= ApplicationInfo.FLAG_DEBUGGABLE;
                    if (parser.getAttributeBooleanValue(android, "allowBackup", true)) info.flags |= ApplicationInfo.FLAG_ALLOW_BACKUP;
                    info.enabled = parser.getAttributeBooleanValue(android, "enabled", true);
                } else if ("uses-permission".equals(parser.getName())) {
                    permissions.add(parser.getAttributeValue(android, "name"));
                } else if ("meta-data".equals(parser.getName()) && parser.getDepth() == applicationDepth + 1) {
                    String name = parser.getAttributeValue(android, "name");
                    int resource = parser.getAttributeResourceValue(android, "resource", 0);
                    if (resource != 0) {
                        info.metaData.putInt(name, resource);
                        continue;
                    }
                    int valueResource = parser.getAttributeResourceValue(android, "value", 0);
                    if (valueResource != 0) {
                        TypedValue value = new TypedValue();
                        application.getResources().getValue(valueResource, value, true);
                        if (value.type == TypedValue.TYPE_STRING) info.metaData.putString(name, value.string.toString());
                        else if (value.type == TypedValue.TYPE_INT_BOOLEAN) info.metaData.putBoolean(name, value.data != 0);
                        else if (value.type >= TypedValue.TYPE_FIRST_INT && value.type <= TypedValue.TYPE_LAST_INT)
                            info.metaData.putInt(name, value.data);
                    } else {
                        String value = parser.getAttributeValue(android, "value");
                        if ("true".equals(value) || "false".equals(value)) info.metaData.putBoolean(name, Boolean.parseBoolean(value));
                        else info.metaData.putString(name, value);
                    }
                }
            }
        }
        if (!info.packageName.equals(own.packageName) || own.getLongVersionCode() < 1 || own.versionName == null)
            throw new IllegalStateException("Runtime APK package/version metadata is invalid");
        own.requestedPermissions = permissions.toArray(new String[0]);
        own.requestedPermissionsFlags = new int[own.requestedPermissions.length];
        Class<?> ipm = Class.forName("android.content.pm.IPackageManager");
        Object local = Proxy.newProxyInstance(MlKitRuntime.class.getClassLoader(), new Class<?>[] {ipm},
                (proxy, method, args) -> {
                    String name = method.getName();
                    String requested = args != null && args.length > 0 && args[0] instanceof String ? (String) args[0] : null;
                    if ("getPackageInfo".equals(name)) return info.packageName.equals(requested) ? own : null;
                    if ("getApplicationInfo".equals(name)) return info.packageName.equals(requested) ? info : null;
                    if ("checkPermission".equals(name) || "checkUidPermission".equals(name)) return PackageManager.PERMISSION_DENIED;
                    if ("checkSignatures".equals(name) || "checkUidSignatures".equals(name)) return PackageManager.SIGNATURE_UNKNOWN_PACKAGE;
                    if ("getPackageUid".equals(name)) return info.packageName.equals(requested) ? info.uid : -1;
                    if ("toString".equals(name)) return "Local APK metadata: " + info.packageName;
                    if ("hashCode".equals(name)) return System.identityHashCode(proxy);
                    if ("equals".equals(name)) return args != null && args.length == 1 && proxy == args[0];
                    Class<?> type = method.getReturnType();
                    if (type == boolean.class) return false;
                    if (type == int.class) return 0;
                    if (type == long.class) return 0L;
                    if (type == float.class) return 0f;
                    if (type == double.class) return 0d;
                    if (type == byte.class) return (byte) 0;
                    if (type == short.class) return (short) 0;
                    if (type == char.class) return (char) 0;
                    if (type.isArray()) return java.lang.reflect.Array.newInstance(type.getComponentType(), 0);
                    return null;
                });
        // Android 16 PackageManager's static info caches use this process-local
        // IPM rather than the ApplicationPackageManager instance's mPM. Keep
        // those queries on the same own-payload-only adapter, without Binder.
        java.lang.reflect.Field processPackageManager = Class.forName("android.app.ActivityThread")
                .getDeclaredField("sPackageManager");
        processPackageManager.setAccessible(true);
        processPackageManager.set(null, local);
        java.lang.reflect.Constructor<?> constructor = Class.forName("android.app.ApplicationPackageManager")
                .getDeclaredConstructor(Class.forName("android.app.ContextImpl"), ipm);
        constructor.setAccessible(true);
        return (PackageManager) constructor.newInstance(application, local);
    }

    /** Called lazily by the real MLKit engine, never by fake/status/context creation. */
    public static synchronized void initialize(Context context) {
        MlKitContext.initializeIfNeeded(context, Arrays.asList(new CommonComponentRegistrar(),
                new VisionCommonRegistrar(), new SegmentationRegistrar()));
    }
}

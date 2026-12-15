#!/usr/bin/env python3
"""Host behavioral regression for TakuMusic VideoSource persistence/matching and InlineVideoHost."""
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
MUSIC_SRC = ROOT / 'system/desktop-widgets/music/src/org/taku/musicwidgets'
HOME_UI_SRC = ROOT / 'system/agent-app/modules/taku-home/android/src/main/java/org/agentos/agent/home/ui'


def find_jdk():
    candidates = []
    if os.environ.get('JAVA_HOME'):
        candidates.append(Path(os.environ['JAVA_HOME']))
    which_javac = shutil.which('javac')
    if which_javac:
        resolved = Path(which_javac).resolve()
        if resolved.parent.name == 'bin':
            candidates.append(resolved.parent.parent)
    for pattern in (
        '/opt/homebrew/opt/openjdk*/libexec/openjdk.jdk/Contents/Home',
        '/usr/local/opt/openjdk*/libexec/openjdk.jdk/Contents/Home',
        '/Library/Java/JavaVirtualMachines/*/Contents/Home',
    ):
        for match in sorted(Path('/').glob(pattern.lstrip('/')), reverse=True):
            candidates.append(match)
    gradle_jdks = Path(os.environ.get('GRADLE_USER_HOME', Path.home() / '.gradle')) / 'jdks'
    for pattern in ('*/*/Contents/Home', '*/Contents/Home', '*'):
        candidates.extend(sorted(gradle_jdks.glob(pattern)))
    for home in candidates:
        javac = home / 'bin/javac'
        java = home / 'bin/java'
        if javac.is_file() and java.is_file():
            probe = subprocess.run([str(javac), '-version'], capture_output=True, text=True)
            version = re.search(r'\bjavac (\d+)', probe.stdout + probe.stderr)
            if probe.returncode == 0 and version and int(version[1]) >= 17:
                return str(javac), str(java)
    raise RuntimeError('JDK 17+ not found; set JAVA_HOME or install OpenJDK.')


def find_org_json_jar():
    local = ROOT / 'out/ime-replies-host/json-20240303.jar'
    if local.is_file():
        return local
    cache = Path(os.environ.get('GRADLE_USER_HOME', str(Path.home() / '.gradle'))) / 'caches/modules-2/files-2.1/org.json/json'
    if cache.is_dir():
        jars = sorted(cache.glob('*/*/*.jar'), reverse=True)
        if jars:
            return jars[0]
    return None


ANDROID_STUBS = {
    'android/os/Process.java': '''package android.os;
public final class Process {
    public static final int SYSTEM_UID = 1000, SHELL_UID = 2000;
    public static int myUid() { return 11000; }
}''',
    'android/graphics/BitmapFactory.java': '''package android.graphics;
public final class BitmapFactory {
    public static Bitmap decodeFile(String path) { return Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888); }
    public static Bitmap decodeByteArray(byte[] data, int start, int size) { return decodeFile(null); }
}''',
    'android/util/LruCache.java': '''package android.util;
public class LruCache<K, V> extends java.util.HashMap<K, V> {
    public LruCache(int size) {}
    protected int sizeOf(K key, V value) { return 1; }
}''',
    'org/taku/widgets/ClockData.java': '''package org.taku.widgets;
import android.content.*;
public final class ClockData {
    public static void onSessionThread(Runnable work) { work.run(); }
    public static org.json.JSONObject read(Context c) { return new org.json.JSONObject(); }
    public static Intent alarmIntent(Context c) { return new Intent(); }
    public static Intent clockIntent(Context c) { return new Intent(); }
    public static Intent actionIntent(Context c, String command) { return new Intent(); }
    public static boolean requiresActivity(String command) { return false; }
    public static void command(Context c, String command) {}
    public static android.media.session.MediaController active;
    public static android.media.session.MediaController controller(MusicSource source) { return active; }
}''',
    'org/taku/widgets/MusicShelfWidget.java': '''package org.taku.widgets;
public final class MusicShelfWidget {
    public static int updates;
    public static void update(android.content.Context c) { updates++; }
}''',
    'android/Manifest.java': '''package android;
public final class Manifest {
    public static final class permission {
        public static final String MEDIA_CONTENT_CONTROL = "android.permission.MEDIA_CONTENT_CONTROL";
    }
}
''',
    'android/R.java': '''package android;
public final class R {
    public static final class color {
        public static final int transparent = 0x0106000d;
    }
    public static final class drawable {
        public static final int ic_media_play = 0x01080024;
        public static final int ic_media_pause = 0x01080023;
    }
}
''',
    'org/taku/musicwidgets/R.java': '''package org.taku.musicwidgets;
public final class R {
    public static final class id {
        public static final int root = 0x7f080001;
        public static final int song = 0x7f080002;
        public static final int artist = 0x7f080003;
        public static final int media = 0x7f080004;
        public static final int picture = 0x7f080005;
        public static final int empty = 0x7f080006;
        public static final int inline_spec = 0x7f080007;
        public static final int inline_pause = 0x7f080008;
        public static final int toggle = 0x7f080009;
        public static final int back = 0x7f08000a;
        public static final int forward = 0x7f08000b;
        public static final int backdrop = 0x7f08000c;
        public static final int still = 0x7f08000d;
        public static final int spin = 0x7f08000e;
        public static final int disc1 = 0x7f08000f;
        public static final int disc2 = 0x7f080010;
    }
    public static final class layout {
        public static final int entry = 0x7f0a0001;
        public static final int vinyl = 0x7f0a0002;
        public static final int video = 0x7f0a0003;
    }
    public static final class drawable {
        public static final int music_play = 0x7f070001;
        public static final int pause = 0x7f070002;
    }
    public static final class font {
        public static final int space_grotesk_regular = 0x7f090001;
        public static final int hanken_grotesk_regular = 0x7f090002;
    }
}
''',
    'android/annotation/SuppressLint.java': '''package android.annotation;
public @interface SuppressLint { String[] value(); }
''',
    'android/accessibilityservice/AccessibilityService.java': '''package android.accessibilityservice;
import android.content.Context;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
public abstract class AccessibilityService extends Context {
    protected void onServiceConnected() {}
    public void onInterrupt() {}
    public void onDestroy() {}
    public void onAccessibilityEvent(AccessibilityEvent event) {}
    public AccessibilityNodeInfo getRootInActiveWindow() { return null; }
}
''',
    'android/app/Activity.java': '''package android.app;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.view.Window;
public class Activity extends Context {
    public static final int RESULT_CANCELED = 0;
    public static final int RESULT_OK = -1;
    private Intent intent = new Intent();
    private final Window window = new Window();
    public void onCreate(Bundle b) {}
    public void onWindowFocusChanged(boolean focused) {}
    public Intent getIntent() { return intent; }
    public void setIntent(Intent i) { intent = i; }
    public int resultCode;
    public Intent resultIntent;
    public boolean finished;
    public void setResult(int code) { resultCode = code; }
    public void setResult(int code, Intent i) { resultCode = code; resultIntent = i; }
    public void setContentView(android.view.View v) {}
    public Window getWindow() { return window; }
    public void finish() { finished = true; }
}
''',
    'android/app/AlertDialog.java': '''package android.app;
import android.content.Context;
import android.content.DialogInterface;
public class AlertDialog {
    public void show() {}
    public static class Builder {
        public Builder(Context c) {}
        public Builder setTitle(CharSequence t) { return this; }
        public Builder setMessage(CharSequence m) { return this; }
        public Builder setPositiveButton(CharSequence t, DialogInterface.OnClickListener l) { return this; }
        public Builder setNegativeButton(CharSequence t, DialogInterface.OnClickListener l) { return this; }
        public Builder setOnCancelListener(DialogInterface.OnCancelListener l) { return this; }
        public AlertDialog show() { return new AlertDialog(); }
    }
}
''',
    'android/app/NotificationManager.java': '''package android.app;
import android.content.ComponentName;
import java.util.HashSet;
import java.util.Set;
public class NotificationManager {
    private final Set<ComponentName> granted = new HashSet<>();
    public void setGranted(ComponentName cn, boolean allow) {
        if (allow) granted.add(cn); else granted.remove(cn);
    }
    public boolean isNotificationListenerAccessGranted(ComponentName cn) { return granted.contains(cn); }
}
''',
    'android/app/PendingIntent.java': '''package android.app;
import android.content.Context;
import android.content.Intent;
public final class PendingIntent {
    public static final int FLAG_IMMUTABLE = 1 << 26;
    public static final int FLAG_UPDATE_CURRENT = 1 << 27;
    public final Intent intent;
    public final int flags;
    private PendingIntent(Intent i, int flags) { this.intent = i; this.flags = flags; }
    public static PendingIntent getActivity(Context c, int req, Intent i, int flags) { return new PendingIntent(i, flags); }
    public static PendingIntent getBroadcast(Context c, int req, Intent i, int flags) { return new PendingIntent(i, flags); }
}
''',
    'android/appwidget/AppWidgetManager.java': '''package android.appwidget;
import android.content.ComponentName;
import android.content.Context;
import android.os.Bundle;
import android.widget.RemoteViews;
import java.util.HashMap;
import java.util.Map;
public class AppWidgetManager {
    public static final String EXTRA_APPWIDGET_ID = "appWidgetId";
    private static AppWidgetManager instance;
    private final Map<Integer, AppWidgetProviderInfo> infoMap = new HashMap<>();
    private final Map<ComponentName, int[]> idsByComponent = new HashMap<>();
    private final Map<Integer, RemoteViews> lastUpdates = new HashMap<>();
    public static AppWidgetManager getInstance(Context c) {
        if (instance == null) instance = new AppWidgetManager();
        return instance;
    }
    public static void reset() { instance = new AppWidgetManager(); }
    public void register(int id, ComponentName provider) {
        AppWidgetProviderInfo info = new AppWidgetProviderInfo();
        info.provider = provider;
        infoMap.put(id, info);
        int[] existing = idsByComponent.getOrDefault(provider, new int[0]);
        int[] next = new int[existing.length + 1];
        System.arraycopy(existing, 0, next, 0, existing.length);
        next[existing.length] = id;
        idsByComponent.put(provider, next);
    }
    public AppWidgetProviderInfo getAppWidgetInfo(int id) { return infoMap.get(id); }
    public int[] getAppWidgetIds(ComponentName provider) { return idsByComponent.getOrDefault(provider, new int[0]); }
    public void updateAppWidget(int id, RemoteViews rv) { lastUpdates.put(id, rv); }
    public RemoteViews getLastUpdate(int id) { return lastUpdates.get(id); }
}
''',
    'android/appwidget/AppWidgetProvider.java': '''package android.appwidget;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
public class AppWidgetProvider extends BroadcastReceiver {
    @Override public void onReceive(Context c, Intent i) {}
    public void onUpdate(Context c, AppWidgetManager a, int[] ids) {}
    public void onAppWidgetOptionsChanged(Context c, AppWidgetManager a, int id, Bundle o) {}
    public void onDeleted(Context c, int[] ids) {}
}
''',
    'android/appwidget/AppWidgetProviderInfo.java': '''package android.appwidget;
import android.content.ComponentName;
public class AppWidgetProviderInfo {
    public ComponentName provider;
}
''',
    'android/appwidget/AppWidgetHostView.java': '''package android.appwidget;
import android.content.Context;
import android.widget.FrameLayout;
public class AppWidgetHostView extends FrameLayout {
    private AppWidgetProviderInfo info;
    public AppWidgetHostView(Context c, AppWidgetProviderInfo info) { super(c); this.info = info; }
    public AppWidgetProviderInfo getAppWidgetInfo() { return info; }
    public void setAppWidgetInfo(AppWidgetProviderInfo info) { this.info = info; }
}
''',
    'android/content/ActivityNotFoundException.java': '''package android.content;
public class ActivityNotFoundException extends RuntimeException {}
''',
    'android/content/BroadcastReceiver.java': '''package android.content;
public abstract class BroadcastReceiver {
    public abstract void onReceive(Context context, Intent intent);
}
''',
    'android/content/ComponentName.java': '''package android.content;
import java.util.Objects;
public final class ComponentName {
    private final String pkg, cls;
    public ComponentName(Context c, Class<?> cl) { this(c.getPackageName(), cl.getName()); }
    public ComponentName(String pkg, String cls) { this.pkg = pkg; this.cls = cls; }
    public String getPackageName() { return pkg; }
    public String getClassName() { return cls; }
    @Override public boolean equals(Object o) {
        return o instanceof ComponentName && Objects.equals(pkg, ((ComponentName) o).pkg)
            && Objects.equals(cls, ((ComponentName) o).cls);
    }
    @Override public int hashCode() { return Objects.hash(pkg, cls); }
}
''',
    'android/content/ContentProvider.java': '''package android.content;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
public abstract class ContentProvider {
    private Context context;
    public void attach(Context c) { context = c; }
    public Context getContext() { return context; }
    public abstract boolean onCreate();
    public abstract Bundle call(String method, String arg, Bundle extras);
    public abstract Cursor query(Uri u, String[] p, String s, String[] a, String sort);
    public abstract Uri insert(Uri u, ContentValues values);
    public abstract int update(Uri u, ContentValues values, String s, String[] a);
    public abstract int delete(Uri u, String s, String[] a);
    public abstract String getType(Uri u);
}
''',
    'android/content/ContentValues.java': 'package android.content; public class ContentValues {}',
    'android/database/Cursor.java': 'package android.database; public interface Cursor {}',
    'android/os/Binder.java': '''package android.os;
public class Binder {
    public static int uid = 1000;
    public static int getCallingUid() { return uid; }
    public static long clearCallingIdentity() { int before = uid; uid = Process.myUid(); return before; }
    public static void restoreCallingIdentity(long identity) { uid = (int) identity; }
}''',
    'android/content/ContentResolver.java': '''package android.content;
import android.graphics.Bitmap;
import android.net.Uri;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.util.Size;
public class ContentResolver {
    public Bitmap loadThumbnail(Uri u, Size s, CancellationSignal c) { return null; }
    public Bundle call(Uri u, String m, String a, Bundle e) { return null; }
}
''',
    'android/content/Context.java': '''package android.content;
import android.app.NotificationManager;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.media.session.MediaSessionManager;
import java.io.File;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
public class Context {
    public static final int MODE_PRIVATE = 0;
    private Context appContext;
    private String packageName = "org.taku.musicwidgets";
    private File prefsDir;
    private final Map<String, SharedPreferences> prefsCache = new HashMap<>();
    private final Set<String> grantedPermissions = new HashSet<>();
    private final PackageManager pm = new PackageManager();
    private final Resources res = new Resources();
    private final ContentResolver resolver = new ContentResolver();
    private final NotificationManager notificationManager = new NotificationManager();
    private final MediaSessionManager mediaSessionManager = new MediaSessionManager();

    public void setAppContext(Context c) { this.appContext = c; }
    public Context getApplicationContext() { return appContext != null ? appContext : this; }
    public void setPackageName(String pkg) { this.packageName = pkg; }
    public String getPackageName() { return packageName; }
    public void setPrefsDir(File dir) { this.prefsDir = dir; }
    public File getFilesDir() { return prefsDir; }
    public File getPrefsDir() { return prefsDir; }
    public void grantPermission(String perm, boolean grant) {
        if (grant) grantedPermissions.add(perm); else grantedPermissions.remove(perm);
    }
    public void enforceCallingOrSelfPermission(String perm, String message) {
        if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) throw new SecurityException(message);
    }
    public int checkSelfPermission(String perm) {
        return grantedPermissions.contains(perm) ? PackageManager.PERMISSION_GRANTED : PackageManager.PERMISSION_DENIED;
    }
    public SharedPreferences getSharedPreferences(String name, int mode) {
        return prefsCache.computeIfAbsent(name, k -> new SharedPreferences(prefsDir == null ? null : new File(prefsDir, k + ".prefs")));
    }
    public PackageManager getPackageManager() { return pm; }
    public Resources getResources() { return res; }
    public ContentResolver getContentResolver() { return resolver; }
    public void startActivity(Intent i) {}
    @SuppressWarnings("unchecked")
    public <T> T getSystemService(Class<T> serviceClass) {
        if (appContext != null && appContext != this) return appContext.getSystemService(serviceClass);
        if (serviceClass == NotificationManager.class) return (T) notificationManager;
        if (serviceClass == MediaSessionManager.class) return (T) mediaSessionManager;
        return null;
    }
}
''',
    'android/content/DialogInterface.java': '''package android.content;
public interface DialogInterface {
    interface OnClickListener { void onClick(DialogInterface d, int w); }
    interface OnCancelListener { void onCancel(DialogInterface d); }
}
''',
    'android/content/Intent.java': '''package android.content;
import android.net.Uri;
import java.util.HashMap;
import java.util.Map;
public class Intent {
    public static final String ACTION_VIEW = "android.intent.action.VIEW";
    public static final String ACTION_SEND = "android.intent.action.SEND";
    public static final String EXTRA_TEXT = "android.intent.extra.TEXT";
    public static final int FLAG_ACTIVITY_NEW_TASK = 0x10000000;
    private String action;
    private Uri data;
    private String pkg;
    private final Map<String, Object> extras = new HashMap<>();
    public Intent() {}
    public Intent(String action) { this.action = action; }
    public Intent(String action, Uri data) { this.action = action; this.data = data; }
    public Class<?> componentClass;
    public Intent(Context c, Class<?> cls) { componentClass = cls; }
    public Intent setAction(String a) { action = a; return this; }
    public String getAction() { return action; }
    public Intent setData(Uri d) { data = d; return this; }
    public Uri getData() { return data; }
    public Intent setPackage(String p) { pkg = p; return this; }
    public String getPackage() { return pkg; }
    public ComponentName resolveActivity(android.content.pm.PackageManager pm) { return null; }
    public Intent addFlags(int f) { return this; }
    public Intent putExtra(String k, String v) { extras.put(k, v); return this; }
    public Intent putExtra(String k, int v) { extras.put(k, v); return this; }
    public String getStringExtra(String k) { Object v = extras.get(k); return v instanceof String ? (String) v : null; }
    public int getIntExtra(String k, int d) { Object v = extras.get(k); return v instanceof Integer ? (Integer) v : d; }
}
''',
    'android/content/SharedPreferences.java': '''package android.content;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.util.HashMap;
import java.util.Map;
public class SharedPreferences {
    private final File backing;
    private final Map<String, Object> data = new HashMap<>();
    @SuppressWarnings("unchecked")
    public SharedPreferences(File backing) {
        this.backing = backing;
        if (backing != null && backing.isFile()) {
            try (ObjectInputStream in = new ObjectInputStream(new FileInputStream(backing))) {
                data.putAll((Map<String, Object>) in.readObject());
            } catch (Exception ignored) {}
        }
    }
    public String getString(String k, String def) { Object v = data.get(k); return v instanceof String ? (String) v : def; }
    public boolean getBoolean(String k, boolean def) { Object v = data.get(k); return v instanceof Boolean ? (Boolean) v : def; }
    public Editor edit() { return new Editor(); }
    public static Runnable beforeApply = () -> {};
    public final class Editor {
        private final Map<String, Object> updates = new HashMap<>();
        private final Map<String, Boolean> removals = new HashMap<>();
        public Editor putString(String k, String v) { removals.remove(k); updates.put(k, v); return this; }
        public Editor putBoolean(String k, boolean v) { removals.remove(k); updates.put(k, v); return this; }
        public Editor remove(String k) { updates.remove(k); removals.put(k, true); return this; }
        public void apply() { beforeApply.run(); commit(); }
        public boolean commit() {
            for (String k : removals.keySet()) data.remove(k);
            data.putAll(updates);
            if (backing != null) {
                try {
                    if (backing.getParentFile() != null) backing.getParentFile().mkdirs();
                    try (ObjectOutputStream out = new ObjectOutputStream(new FileOutputStream(backing))) {
                        out.writeObject(new HashMap<>(data));
                    }
                } catch (Exception e) { return false; }
            }
            return true;
        }
    }
}
''',
    'android/content/pm/PackageManager.java': '''package android.content.pm;
import android.content.Intent;
import android.content.res.Resources;
import java.util.HashMap;
import java.util.Map;
public class PackageManager {
    public static final int PERMISSION_GRANTED = 0;
    public static final int PERMISSION_DENIED = -1;
    public static final int SIGNATURE_MATCH = 0;
    public int checkSignatures(int first, int second) { return second == 11001 ? SIGNATURE_MATCH : -1; }
    public String[] getPackagesForUid(int uid) { return new String[]{"test.app"}; }
    public static class NameNotFoundException extends Exception {}
    private final Map<String, Resources> appResources = new HashMap<>();
    public void setResourcesForApplication(String pkg, Resources res) { appResources.put(pkg, res); }
    public Resources getResourcesForApplication(String pkg) throws NameNotFoundException {
        Resources r = appResources.get(pkg);
        if (r == null) throw new NameNotFoundException();
        return r;
    }
    public Intent getLaunchIntentForPackage(String pkg) { return new Intent(); }
}
''',
    'android/content/res/ColorStateList.java': '''package android.content.res;
public class ColorStateList {
    public static ColorStateList valueOf(int c) { return new ColorStateList(); }
}
''',
    'android/content/res/Resources.java': '''package android.content.res;
import android.graphics.Typeface;
import android.util.DisplayMetrics;
import java.util.HashMap;
import java.util.Map;
public class Resources {
    private final DisplayMetrics metrics = new DisplayMetrics();
    private final Map<String, Integer> ids = new HashMap<>();
    public DisplayMetrics getDisplayMetrics() { return metrics; }
    public Typeface getFont(int id) { return new Typeface(); }
    public void putIdentifier(String name, String defType, String defPackage, int id) {
        ids.put(defPackage + ":" + defType + "/" + name, id);
    }
    public int getIdentifier(String name, String defType, String defPackage) {
        Integer v = ids.get(defPackage + ":" + defType + "/" + name);
        return v == null ? 0 : v;
    }
}
''',
    'android/graphics/Bitmap.java': '''package android.graphics;
public final class Bitmap {
    public enum CompressFormat { JPEG }
    public static Runnable beforeCompress = () -> {};
    public boolean compress(CompressFormat f, int q, java.io.OutputStream out) { beforeCompress.run(); return true; }
    public void recycle() {}
    public int getAllocationByteCount() { return w * h * 4; }
    public enum Config { ARGB_8888, HARDWARE }
    private final int w, h;
    private Bitmap(int w, int h) { this.w = w; this.h = h; }
    public static Bitmap createBitmap(int w, int h, Config c) { return new Bitmap(w, h); }
    public static Bitmap createScaledBitmap(Bitmap b, int w, int h, boolean f) { return new Bitmap(w, h); }
    public Bitmap copy(Config c, boolean m) { return this; }
    public int getWidth() { return w; }
    public int getHeight() { return h; }
    public boolean isRecycled() { return false; }
    public Config getConfig() { return Config.ARGB_8888; }
    public int getPixel(int x, int y) { return 0xff52535c; }
}
''',
    'android/graphics/BitmapShader.java': '''package android.graphics;
public class BitmapShader extends Shader {
    public BitmapShader(Bitmap b, TileMode tx, TileMode ty) {}
    public void setLocalMatrix(Matrix m) {}
}
''',
    'android/graphics/Canvas.java': '''package android.graphics;
public class Canvas {
    public Canvas() {}
    public Canvas(Bitmap b) {}
    public void drawRect(float l, float t, float r, float b, Paint p) {}
    public void drawCircle(float cx, float cy, float r, Paint p) {}
    public void drawRoundRect(float l, float t, float r, float b, float rx, float ry, Paint p) {}
    public void drawLine(float x1, float y1, float x2, float y2, Paint p) {}
    public void drawPath(Path path, Paint p) {}
    public void save() {}
    public void restore() {}
    public void translate(float dx, float dy) {}
    public void scale(float sx, float sy) {}
}
''',
    'android/graphics/Color.java': '''package android.graphics;
public class Color {
    public static void colorToHSV(int color, float[] hsv) {}
    public static int rgb(int r, int g, int b) { return 0xff000000 | (r << 16) | (g << 8) | b; }
    public static int red(int c) { return (c >> 16) & 0xff; }
    public static int green(int c) { return (c >> 8) & 0xff; }
    public static int blue(int c) { return c & 0xff; }
}
''',
    'android/graphics/Matrix.java': '''package android.graphics;
public class Matrix {
    public void setScale(float sx, float sy) {}
    public void postTranslate(float dx, float dy) {}
}
''',
    'android/graphics/Paint.java': '''package android.graphics;
public class Paint {
    public static final int ANTI_ALIAS_FLAG = 1;
    public static final int FILTER_BITMAP_FLAG = 2;
    public enum Style { FILL, STROKE }
    public enum Cap { ROUND }
    public Paint() {}
    public Paint(int flags) {}
    public void setShader(Shader s) {}
    public void setStyle(Style s) {}
    public void setStrokeWidth(float w) {}
    public void setColor(int c) {}
    public void setStrokeCap(Cap c) {}
}
''',
    'android/graphics/Path.java': '''package android.graphics;
public class Path {
    public void moveTo(float x, float y) {}
    public void lineTo(float x, float y) {}
    public void cubicTo(float x1, float y1, float x2, float y2, float x3, float y3) {}
}
''',
    'android/graphics/RadialGradient.java': '''package android.graphics;
public class RadialGradient extends Shader {
    public RadialGradient(float cx, float cy, float r, int c0, int c1, TileMode m) {}
}
''',
    'android/graphics/Rect.java': '''package android.graphics;
public final class Rect {
    public int left, top, right, bottom;
    public Rect() {}
    public Rect(int l, int t, int r, int b) { set(l, t, r, b); }
    public void set(int l, int t, int r, int b) { left = l; top = t; right = r; bottom = b; }
    public void set(Rect o) { left = o.left; top = o.top; right = o.right; bottom = o.bottom; }
    public void setEmpty() { left = top = right = bottom = 0; }
    public int width() { return right - left; }
    public int height() { return bottom - top; }
    public int centerX() { return (left + right) / 2; }
    public int centerY() { return (top + bottom) / 2; }
    @Override public boolean equals(Object o) {
        if (!(o instanceof Rect)) return false;
        Rect r = (Rect) o;
        return left == r.left && top == r.top && right == r.right && bottom == r.bottom;
    }
}
''',
    'android/graphics/Shader.java': '''package android.graphics;
public class Shader {
    public enum TileMode { CLAMP }
}
''',
    'android/graphics/SweepGradient.java': '''package android.graphics;
public class SweepGradient extends Shader {
    public SweepGradient(float cx, float cy, int[] colors, float[] pos) {}
}
''',
    'android/graphics/Typeface.java': '''package android.graphics;
public class Typeface {}
''',
    'android/graphics/drawable/Drawable.java': '''package android.graphics.drawable;
public class Drawable {}
''',
    'android/graphics/drawable/GradientDrawable.java': '''package android.graphics.drawable;
public class GradientDrawable extends Drawable {
    public void setColor(int c) {}
    public void setCornerRadius(float r) {}
}
''',
    'android/media/MediaDescription.java': '''package android.media;
import android.net.Uri;
public final class MediaDescription {
    private final String mediaId;
    private final CharSequence title;
    private final CharSequence subtitle;
    private final Uri mediaUri;
    private final Uri iconUri;
    private MediaDescription(String id, CharSequence t, CharSequence s, Uri mu, Uri iu) {
        mediaId = id; title = t; subtitle = s; mediaUri = mu; iconUri = iu;
    }
    public String getMediaId() { return mediaId; }
    public CharSequence getTitle() { return title; }
    public CharSequence getDescription() { return ""; }
    private android.graphics.Bitmap icon;
    public android.graphics.Bitmap getIconBitmap() { return icon; }
    public CharSequence getSubtitle() { return subtitle; }
    public Uri getMediaUri() { return mediaUri; }
    public Uri getIconUri() { return iconUri; }
    public static final class Builder {
        private String mediaId;
        private CharSequence title, subtitle;
        private Uri mediaUri, iconUri;
        private android.graphics.Bitmap icon;
        public Builder setIconBitmap(android.graphics.Bitmap value) { icon = value; return this; }
        public Builder setMediaId(String id) { mediaId = id; return this; }
        public Builder setTitle(CharSequence t) { title = t; return this; }
        public Builder setSubtitle(CharSequence s) { subtitle = s; return this; }
        public Builder setMediaUri(Uri u) { mediaUri = u; return this; }
        public Builder setIconUri(Uri u) { iconUri = u; return this; }
        public MediaDescription build() { MediaDescription d = new MediaDescription(mediaId, title, subtitle, mediaUri, iconUri); d.icon = icon; return d; }
    }
}
''',
    'android/media/MediaMetadata.java': '''package android.media;
import android.graphics.Bitmap;
import android.net.Uri;
import java.util.HashMap;
import java.util.Map;
public final class MediaMetadata {
    public static final String METADATA_KEY_TITLE = "android.media.metadata.TITLE";
    public static final String METADATA_KEY_DISPLAY_TITLE = "android.media.metadata.DISPLAY_TITLE";
    public static final String METADATA_KEY_ARTIST = "android.media.metadata.ARTIST";
    public static final String METADATA_KEY_ALBUM_ARTIST = "android.media.metadata.ALBUM_ARTIST";
    public static final String METADATA_KEY_AUTHOR = "android.media.metadata.AUTHOR";
    public static final String METADATA_KEY_DISPLAY_SUBTITLE = "android.media.metadata.DISPLAY_SUBTITLE";
    public static final String METADATA_KEY_ALBUM = "android.media.metadata.ALBUM";
    public static final String METADATA_KEY_DURATION = "android.media.metadata.DURATION";
    public static final String METADATA_KEY_MEDIA_ID = "android.media.metadata.MEDIA_ID";
    public static final String METADATA_KEY_MEDIA_URI = "android.media.metadata.MEDIA_URI";
    public static final String METADATA_KEY_ALBUM_ART = "android.media.metadata.ALBUM_ART";
    public static final String METADATA_KEY_ART = "android.media.metadata.ART";
    public static final String METADATA_KEY_DISPLAY_ICON = "android.media.metadata.DISPLAY_ICON";
    private final Map<String, Object> values = new HashMap<>();
    private MediaMetadata() {}
    public CharSequence getText(String k) { Object v = values.get(k); return v instanceof CharSequence ? (CharSequence) v : null; }
    public java.util.Set<String> keySet() { return values.keySet(); }
    public String getString(String k) { CharSequence c = getText(k); return c == null ? null : c.toString(); }
    public long getLong(String k) { Object v = values.get(k); return v instanceof Long ? (Long) v : 0L; }
    public Bitmap getBitmap(String k) { Object v = values.get(k); return v instanceof Bitmap ? (Bitmap) v : null; }
    public MediaDescription getDescription() {
        CharSequence title = getText(METADATA_KEY_DISPLAY_TITLE);
        if (title == null) title = getText(METADATA_KEY_TITLE);
        CharSequence sub = getText(METADATA_KEY_DISPLAY_SUBTITLE);
        if (sub == null) sub = getText(METADATA_KEY_ARTIST);
        String mu = getString(METADATA_KEY_MEDIA_URI);
        return new MediaDescription.Builder()
            .setMediaId(getString(METADATA_KEY_MEDIA_ID))
            .setTitle(title)
            .setSubtitle(sub)
            .setMediaUri(mu == null ? null : Uri.parse(mu))
            .build();
    }
    public static final class Builder {
        private final MediaMetadata m = new MediaMetadata();
        public Builder putString(String k, String v) { if (v != null) m.values.put(k, v); return this; }
        public Builder putLong(String k, long v) { m.values.put(k, v); return this; }
        public Builder putBitmap(String k, Bitmap b) { if (b != null) m.values.put(k, b); return this; }
        public MediaMetadata build() { return m; }
    }
}
''',
    'android/media/session/MediaSession.java': '''package android.media.session;
import android.media.MediaDescription;
import java.util.Objects;
public final class MediaSession {
    public static final class Token {
        private final String id;
        public Token(String id) { this.id = id; }
        @Override public boolean equals(Object o) {
            return o instanceof Token && Objects.equals(id, ((Token) o).id);
        }
        @Override public int hashCode() { return Objects.hashCode(id); }
    }
    public static final class QueueItem {
        public static final long UNKNOWN_ID = -1;
        private final MediaDescription desc;
        private final long id;
        public QueueItem(MediaDescription d, long id) { this.desc = d; this.id = id; }
        public MediaDescription getDescription() { return desc; }
        public long getQueueId() { return id; }
    }
}
''',
    'android/media/session/PlaybackState.java': '''package android.media.session;
public final class PlaybackState {
    public static final int STATE_STOPPED = 1;
    public static final int STATE_PAUSED = 2;
    public static final int STATE_PLAYING = 3;
    public static final long ACTION_PAUSE = 1 << 1;
    public static final long ACTION_PLAY = 1 << 2;
    public static final long ACTION_SKIP_TO_PREVIOUS = 1 << 4;
    public static final long ACTION_SKIP_TO_NEXT = 1 << 5;
    public static final long ACTION_PLAY_PAUSE = 1 << 9;
    private final int state;
    private final long actions;
    private final long updatedAt;
    private final long activeQueueItemId;
    public PlaybackState(int state, long actions, long updatedAt, long activeQueueItemId) {
        this.state = state; this.actions = actions; this.updatedAt = updatedAt; this.activeQueueItemId = activeQueueItemId;
    }
    public static final long ACTION_PLAY_FROM_URI = 1 << 13, ACTION_PLAY_FROM_MEDIA_ID = 1 << 10, ACTION_PLAY_FROM_SEARCH = 1 << 11;
    public long getPosition() { return 0; }
    public float getPlaybackSpeed() { return 1; }
    public int getState() { return state; }
    public long getActions() { return actions; }
    public long getLastPositionUpdateTime() { return updatedAt; }
    public long getActiveQueueItemId() { return activeQueueItemId; }
}
''',
    'android/media/session/MediaController.java': '''package android.media.session;
import android.media.MediaMetadata;
import android.os.Handler;
import java.util.List;
public class MediaController {
    private final String pkg;
    private MediaSession.Token token;
    private MediaMetadata metadata;
    private PlaybackState playbackState;
    private List<MediaSession.QueueItem> queue;
    private final TransportControls controls = new TransportControls();
    public MediaController(String pkg, MediaSession.Token token) { this.pkg = pkg; this.token = token; }
    public String getPackageName() { return pkg; }
    public MediaSession.Token getSessionToken() { return token; }
    public void setSessionToken(MediaSession.Token token) { this.token = token; }
    public MediaMetadata getMetadata() { return metadata; }
    public void setMetadata(MediaMetadata m) { this.metadata = m; }
    public PlaybackState getPlaybackState() { return playbackState; }
    public void setPlaybackState(PlaybackState s) { this.playbackState = s; }
    public List<MediaSession.QueueItem> getQueue() { return queue; }
    public void setQueue(List<MediaSession.QueueItem> q) { this.queue = q; }
    public TransportControls getTransportControls() { return controls; }
    public void registerCallback(Callback cb, Handler h) {}
    public void unregisterCallback(Callback cb) {}
    public static abstract class Callback {
        public void onMetadataChanged(MediaMetadata m) {}
        public void onPlaybackStateChanged(PlaybackState s) {}
        public void onSessionDestroyed() {}
    }
    public static class TransportControls {
        public void playFromUri(android.net.Uri uri, android.os.Bundle args) {}
        public void playFromMediaId(String id, android.os.Bundle args) {}
        public void playFromSearch(String query, android.os.Bundle args) {}
        public boolean paused;
        public void play() { paused = false; }
        public void pause() { paused = true; }
        public void skipToPrevious() {}
        public void skipToNext() {}
    }
}
''',
    'android/media/session/MediaSessionManager.java': '''package android.media.session;
import android.content.ComponentName;
import android.os.Handler;
import java.util.ArrayList;
import java.util.List;
public class MediaSessionManager {
    public interface OnActiveSessionsChangedListener { void onActiveSessionsChanged(List<MediaController> controllers); }
    private final List<MediaController> active = new ArrayList<>();
    private final List<OnActiveSessionsChangedListener> listeners = new ArrayList<>();
    public void setActiveSessions(List<MediaController> list) {
        active.clear();
        if (list != null) active.addAll(list);
    }
    public List<MediaController> getActiveSessions(ComponentName listener) {
        return new ArrayList<>(active);
    }
    public void addOnActiveSessionsChangedListener(OnActiveSessionsChangedListener l, ComponentName cn, Handler h) {
        if (!listeners.contains(l)) listeners.add(l);
    }
    public void removeOnActiveSessionsChangedListener(OnActiveSessionsChangedListener l) {
        listeners.remove(l);
    }
    public int listenerCount() { return listeners.size(); }
}
''',
    'android/net/Uri.java': '''package android.net;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
public final class Uri {
    private final String raw;
    private final URI uri;
    private Uri(String raw) {
        this.raw = raw;
        URI parsed = null;
        try { parsed = URI.create(raw); } catch (Exception ignored) {}
        this.uri = parsed;
    }
    public static Uri parse(String s) { return new Uri(s == null ? "" : s); }
    public static String encode(String s) { return URLEncoder.encode(s == null ? "" : s, StandardCharsets.UTF_8); }
    public String getScheme() { return uri == null ? null : uri.getScheme(); }
    public String getHost() { return uri == null ? null : uri.getHost(); }
    public String getPath() { return uri == null ? null : uri.getPath(); }
    public List<String> getPathSegments() {
        List<String> out = new ArrayList<>();
        String p = getPath();
        if (p == null) return out;
        for (String part : p.split("/")) if (!part.isEmpty()) out.add(part);
        return out;
    }
    public String getLastPathSegment() {
        List<String> s = getPathSegments();
        return s.isEmpty() ? null : s.get(s.size() - 1);
    }
    public String getQueryParameter(String key) {
        String q = uri == null ? null : uri.getRawQuery();
        if (q == null) return null;
        for (String pair : q.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            String k = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8);
            if (key.equals(k)) return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
        }
        return null;
    }
    @Override public String toString() { return raw; }
    public static final class Builder {
        private final StringBuilder sb = new StringBuilder();
        public Builder scheme(String s) { sb.append(s).append("://"); return this; }
        public Builder authority(String a) { sb.append(a); return this; }
        public Builder appendPath(String p) { sb.append('/').append(encode(p)); return this; }
        public Uri build() { return new Uri(sb.toString()); }
    }
}
''',
    'android/os/Bundle.java': '''package android.os;
public class Bundle {
    private final java.util.Map<String, Binder> binders = new java.util.HashMap<>();
    public void putBinder(String k, Binder b) { binders.put(k, b); }
    public Binder getBinder(String k) { return binders.get(k); }
    public String getString(String k) { return data.get(k); }
    private final java.util.Map<String, String> data = new java.util.HashMap<>();
    public void putString(String k, String v) { data.put(k, v); }
    public String getString(String k, String d) { return data.getOrDefault(k, d); }
}
''',
    'android/os/CancellationSignal.java': '''package android.os;
public class CancellationSignal {}
''',
    'android/os/Handler.java': '''package android.os;
import java.util.ArrayList;
import java.util.List;
public class Handler {
    private final List<Runnable> pending = new ArrayList<>();
    public Handler(Looper l) {}
    public boolean post(Runnable r) { pending.add(r); return true; }
    public boolean postDelayed(Runnable r, long delay) { pending.add(r); return true; }
    public void removeCallbacks(Runnable r) { pending.remove(r); }
    public boolean hasCallbacks(Runnable r) { return pending.contains(r); }
    public void drain() {
        List<Runnable> copy = new ArrayList<>(pending);
        pending.clear();
        for (Runnable r : copy) r.run();
    }
}
''',
    'android/os/Looper.java': '''package android.os;
public final class Looper {
    private static final Looper MAIN = new Looper();
    public static Looper getMainLooper() { return MAIN; }
}
''',
    'android/os/SystemClock.java': '''package android.os;
public class SystemClock {
    public static long elapsedRealtime() { return System.nanoTime() / 1_000_000L; }
    public static long uptimeMillis() { return System.currentTimeMillis(); }
}
''',
    'android/provider/Settings.java': '''package android.provider;
public class Settings {
    public static final String ACTION_NOTIFICATION_LISTENER_SETTINGS = "android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS";
}
''',
    'android/service/notification/NotificationListenerService.java': '''package android.service.notification;
import android.content.Context;
public class NotificationListenerService extends Context {
    public void onListenerConnected() {}
    public void onListenerDisconnected() {}
    public void onDestroy() {}
}
''',
    'android/text/TextUtils.java': '''package android.text;
import java.util.Objects;
public class TextUtils {
    public static boolean equals(CharSequence a, CharSequence b) {
        return Objects.equals(a == null ? null : a.toString(), b == null ? null : b.toString());
    }
}
''',
    'android/util/DisplayMetrics.java': '''package android.util;
public class DisplayMetrics {
    public float density = 2.625f;
    public int widthPixels = 1080;
    public int heightPixels = 2424;
}
''',
    'android/util/Log.java': '''package android.util;
public class Log {
    public static int w(String tag, String msg) { return 0; }
    public static int w(String tag, String msg, Throwable error) { return 0; }
    public static int i(String tag, String msg) { return 0; }
}
''',
    'android/util/Size.java': '''package android.util;
public final class Size {
    public Size(int w, int h) {}
}
''',
    'android/view/Gravity.java': '''package android.view;
public class Gravity {
    public static final int TOP = 0x30;
    public static final int LEFT = 0x03;
    public static final int BOTTOM = 0x50;
    public static final int CENTER_VERTICAL = 0x10;
}
''',
    'android/view/View.java': '''package android.view;
import android.content.Context;
import android.content.res.Resources;
import android.graphics.Rect;
import java.util.ArrayList;
import java.util.List;
public class View {
    public static final int VISIBLE = 0;
    public static final int INVISIBLE = 4;
    public static final int GONE = 8;
    public interface OnAttachStateChangeListener {
        void onViewAttachedToWindow(View v);
        void onViewDetachedFromWindow(View v);
    }
    public interface OnClickListener { void onClick(View v); }
    private final Context context;
    private int id;
    private Object tag;
    private int visibility = VISIBLE;
    private boolean attached = false;
    private boolean windowFocus = true;
    private int windowVisibility = VISIBLE;
    private ViewGroup parent;
    private ViewGroup.LayoutParams lp = new ViewGroup.LayoutParams(0, 0);
    private final Rect bounds = new Rect();
    private final Rect globalVisible = new Rect();
    private boolean globalVisibleResult = true;
    private CharSequence contentDescription;
    private float tx, ty;
    private OnClickListener clickListener;
    private final ViewTreeObserver vto = new ViewTreeObserver();
    private final List<OnAttachStateChangeListener> attachListeners = new ArrayList<>();
    public View(Context c) { this.context = c; }
    public Context getContext() { return context; }
    public Resources getResources() { return context.getResources(); }
    public void setId(int id) { this.id = id; }
    public int getId() { return id; }
    public void setTag(Object t) { this.tag = t; }
    public Object getTag() { return tag; }
    public void setVisibility(int v) { this.visibility = v; }
    public int getVisibility() { return visibility; }
    public void setBackgroundColor(int c) {}
    public void setBackground(android.graphics.drawable.Drawable d) {}
    public void setPadding(int l, int t, int r, int b) {}
    public void setContentDescription(CharSequence s) { this.contentDescription = s; }
    public CharSequence getContentDescription() { return contentDescription; }
    public void setTooltipText(CharSequence s) {}
    public int getWidth() { return bounds.width(); }
    public int getHeight() { return bounds.height(); }
    protected void onDraw(android.graphics.Canvas c) {}
    public void setTranslationX(float x) { tx = x; }
    public float getTranslationX() { return tx; }
    public void setTranslationY(float y) { ty = y; }
    public float getTranslationY() { return ty; }
    public void setEnabled(boolean e) {}
    public void setAlpha(float a) {}
    public void setOnClickListener(OnClickListener l) { clickListener = l; }
    public boolean performClick() {
        if (clickListener != null) { clickListener.onClick(this); return true; }
        return false;
    }
    public ViewGroup getParent() { return parent; }
    public void setParentInternal(ViewGroup p) { parent = p; }
    public void setLayoutParams(ViewGroup.LayoutParams p) { lp = p; }
    public ViewGroup.LayoutParams getLayoutParams() { return lp; }
    public void setBounds(int l, int t, int r, int b) { bounds.set(l, t, r, b); }
    public void getDrawingRect(Rect out) { out.set(0, 0, bounds.width(), bounds.height()); }
    public Rect rawBounds() { return bounds; }
    public void setGlobalVisible(boolean ok, int l, int t, int r, int b) {
        globalVisibleResult = ok; globalVisible.set(l, t, r, b);
    }
    public boolean getGlobalVisibleRect(Rect out) {
        if (!globalVisibleResult) return false;
        out.set(globalVisible);
        return true;
    }
    public boolean isShown() {
        if (visibility != VISIBLE) return false;
        return parent == null || parent.isShown();
    }
    public void setWindowFocus(boolean f) { windowFocus = f; }
    public boolean hasWindowFocus() { return parent != null ? parent.hasWindowFocus() : windowFocus; }
    public void setWindowVisibility(int v) { windowVisibility = v; }
    public int getWindowVisibility() { return parent != null ? parent.getWindowVisibility() : windowVisibility; }
    public boolean isAttachedToWindow() { return parent != null ? parent.isAttachedToWindow() : attached; }
    public void dispatchAttach(boolean attach) {
        this.attached = attach;
        for (OnAttachStateChangeListener l : new ArrayList<>(attachListeners)) {
            if (attach) l.onViewAttachedToWindow(this); else l.onViewDetachedFromWindow(this);
        }
    }
    public void addOnAttachStateChangeListener(OnAttachStateChangeListener l) { attachListeners.add(l); }
    public ViewTreeObserver getViewTreeObserver() { return vto; }
    public View findViewById(int targetId) { return targetId != 0 && this.id == targetId ? this : null; }
}
''',
    'android/view/ViewGroup.java': '''package android.view;
import android.content.Context;
import android.graphics.Rect;
import java.util.ArrayList;
import java.util.List;
public class ViewGroup extends View {
    public static class LayoutParams {
        public static final int MATCH_PARENT = -1;
        public static final int WRAP_CONTENT = -2;
        public int width, height;
        public LayoutParams(int w, int h) { width = w; height = h; }
    }
    public static class MarginLayoutParams extends LayoutParams {
        public int leftMargin, topMargin;
        public MarginLayoutParams(int w, int h) { super(w, h); }
    }
    private final List<View> children = new ArrayList<>();
    public boolean disallowInterceptCalled;
    public ViewGroup(Context c) { super(c); }
    public void addView(View v) { addView(v, children.size()); }
    public void addView(View v, int w, int h) { addView(v, new LayoutParams(w, h)); }
    public void addView(View v, LayoutParams lp) { v.setLayoutParams(lp); addView(v); }
    public void addView(View v, int index) {
        v.setParentInternal(this);
        children.add(index, v);
    }
    public void addView(View v, int index, LayoutParams lp) {
        v.setLayoutParams(lp);
        addView(v, index);
    }
    public void removeView(View v) {
        children.remove(v);
        v.setParentInternal(null);
    }
    public void removeAllViews() {
        for (View v : children) v.setParentInternal(null);
        children.clear();
    }
    public int getChildCount() { return children.size(); }
    public View getChildAt(int i) { return children.get(i); }
    public int indexOfChild(View v) { return children.indexOf(v); }
    public void requestDisallowInterceptTouchEvent(boolean disallowIntercept) {
        disallowInterceptCalled = disallowIntercept;
        if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(disallowIntercept);
    }
    public void offsetDescendantRectToMyCoords(View child, Rect rect) {
        int dx = 0, dy = 0;
        View cur = child;
        while (cur != null && cur != this) {
            dx += cur.rawBounds().left;
            dy += cur.rawBounds().top;
            cur = cur.getParent();
        }
        rect.left += dx; rect.right += dx; rect.top += dy; rect.bottom += dy;
    }
    @Override public View findViewById(int targetId) {
        View direct = super.findViewById(targetId);
        if (direct != null) return direct;
        for (View c : children) {
            View found = c.findViewById(targetId);
            if (found != null) return found;
        }
        return null;
    }
}
''',
    'android/view/ViewTreeObserver.java': '''package android.view;
import java.util.ArrayList;
import java.util.List;
public class ViewTreeObserver {
    public interface OnPreDrawListener { boolean onPreDraw(); }
    private final List<OnPreDrawListener> listeners = new ArrayList<>();
    private boolean alive = true;
    public boolean isAlive() { return alive; }
    public void setAlive(boolean a) { alive = a; }
    public void addOnPreDrawListener(OnPreDrawListener l) {
        if (!listeners.contains(l)) listeners.add(l);
    }
    public void removeOnPreDrawListener(OnPreDrawListener l) { listeners.remove(l); }
    public int listenerCount() { return listeners.size(); }
    public void dispatchPreDraw() {
        for (OnPreDrawListener l : new ArrayList<>(listeners)) l.onPreDraw();
    }
}
''',
    'android/view/Window.java': '''package android.view;
public class Window {
    private final WindowManager.LayoutParams lp = new WindowManager.LayoutParams();
    public void setBackgroundDrawableResource(int r) {}
    public void setLayout(int w, int h) {}
    public void setGravity(int g) {}
    public WindowManager.LayoutParams getAttributes() { return lp; }
    public void setAttributes(WindowManager.LayoutParams a) {}
}
''',
    'android/view/WindowManager.java': '''package android.view;
public class WindowManager {
    public static class LayoutParams {
        public static final int WRAP_CONTENT = -2;
        public int y;
    }
}
''',
    'android/view/accessibility/AccessibilityEvent.java': '''package android.view.accessibility;
public class AccessibilityEvent {
    public CharSequence getPackageName() { return null; }
}
''',
    'android/view/accessibility/AccessibilityNodeInfo.java': '''package android.view.accessibility;
import android.graphics.Rect;
public class AccessibilityNodeInfo {
    public static final int ACTION_CLICK = 16;
    public CharSequence getPackageName() { return null; }
    public CharSequence getText() { return null; }
    public CharSequence getContentDescription() { return null; }
    public String getViewIdResourceName() { return null; }
    public boolean isVisibleToUser() { return false; }
    public int getChildCount() { return 0; }
    public AccessibilityNodeInfo getChild(int i) { return null; }
    public AccessibilityNodeInfo getParent() { return null; }
    public void getBoundsInScreen(Rect r) {}
    public boolean isSelected() { return false; }
    public boolean isChecked() { return false; }
    public boolean isEnabled() { return false; }
    public boolean isClickable() { return false; }
    public boolean performAction(int a) { return false; }
}
''',
    'android/webkit/RenderProcessGoneDetail.java': '''package android.webkit;
public abstract class RenderProcessGoneDetail {}
''',
    'android/webkit/ValueCallback.java': '''package android.webkit;
public interface ValueCallback<T> { void onReceiveValue(T value); }
''',
    'android/webkit/WebChromeClient.java': '''package android.webkit;
public class WebChromeClient {}
''',
    'android/webkit/WebResourceRequest.java': '''package android.webkit;
import android.net.Uri;
public interface WebResourceRequest {
    boolean isForMainFrame();
    Uri getUrl();
}
''',
    'android/webkit/WebSettings.java': '''package android.webkit;
public class WebSettings {
    public static final int MIXED_CONTENT_NEVER_ALLOW = 1;
    public void setJavaScriptEnabled(boolean b) {}
    public void setDomStorageEnabled(boolean b) {}
    public void setAllowFileAccess(boolean b) {}
    public void setAllowContentAccess(boolean b) {}
    public void setMixedContentMode(int m) {}
    public void setMediaPlaybackRequiresUserGesture(boolean b) {}
}
''',
    'android/webkit/WebView.java': '''package android.webkit;
import android.content.Context;
import android.view.ViewGroup;
public class WebView extends ViewGroup {
    private final WebSettings settings = new WebSettings();
    private WebViewClient client;
    public boolean destroyed;
    public WebView(Context c) { super(c); }
    public WebSettings getSettings() { return settings; }
    public void setWebChromeClient(WebChromeClient c) {}
    public void setWebViewClient(WebViewClient c) { client = c; }
    public WebViewClient getWebViewClient() { return client; }
    public void loadDataWithBaseURL(String b, String d, String m, String e, String h) {}
    public void loadUrl(String url) {}
    public void evaluateJavascript(String script, ValueCallback<String> cb) {}
    public void stopLoading() {}
    public void onPause() {}
    public void destroy() {
        if (getParent() != null || destroyed) throw new AssertionError("Invalid WebView disposal");
        destroyed = true;
    }
}
''',
    'android/webkit/WebViewClient.java': '''package android.webkit;
public class WebViewClient {
    public boolean onRenderProcessGone(WebView v, RenderProcessGoneDetail detail) { return false; }
    public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) { return false; }
}
''',
    'android/widget/CheckBox.java': '''package android.widget;
import android.content.Context;
public class CheckBox extends CompoundButton {
    public CheckBox(Context c) { super(c); }
}
''',
    'android/widget/CompoundButton.java': '''package android.widget;
import android.content.Context;
import android.content.res.ColorStateList;
public class CompoundButton extends TextView {
    private boolean checked;
    public CompoundButton(Context c) { super(c); }
    public void setChecked(boolean b) { checked = b; }
    public boolean isChecked() { return checked; }
    public void setMinHeight(int h) {}
    public void setButtonTintList(ColorStateList l) {}
}
''',
    'android/widget/FrameLayout.java': '''package android.widget;
import android.content.Context;
import android.view.ViewGroup;
public class FrameLayout extends ViewGroup {
    public static class LayoutParams extends ViewGroup.MarginLayoutParams {
        public int gravity;
        public LayoutParams(int w, int h) { super(w, h); }
        public LayoutParams(int w, int h, int g) { super(w, h); gravity = g; }
    }
    public FrameLayout(Context c) { super(c); }
}
''',
    'android/widget/ImageButton.java': '''package android.widget;
import android.content.Context;
import android.view.View;
public class ImageButton extends View {
    public ImageButton(Context c) { super(c); }
    public void setColorFilter(int c) {}
    public void setImageResource(int res) {}
}
''',
    'android/widget/LinearLayout.java': '''package android.widget;
import android.content.Context;
import android.view.ViewGroup;
public class LinearLayout extends ViewGroup {
    public static class LayoutParams extends ViewGroup.MarginLayoutParams {
        public float weight;
        public LayoutParams(int w, int h) { super(w, h); }
        public LayoutParams(int w, int h, float wt) { super(w, h); weight = wt; }
    }
    public LinearLayout(Context c) { super(c); }
    public void setOrientation(int o) {}
    public void setGravity(int g) {}
}
''',
    'android/widget/RadioButton.java': '''package android.widget;
import android.content.Context;
public class RadioButton extends CompoundButton {
    public RadioButton(Context c) { super(c); }
}
''',
    'android/widget/RemoteViews.java': '''package android.widget;
import android.app.PendingIntent;
import android.graphics.Bitmap;
import java.util.HashMap;
import java.util.Map;
public class RemoteViews {
    public final int layoutId;
    public final Map<Integer, CharSequence> texts = new HashMap<>();
    public final Map<Integer, CharSequence> descriptions = new HashMap<>();
    public final Map<Integer, Integer> visibilities = new HashMap<>();
    public final Map<Integer, PendingIntent> clicks = new HashMap<>();
    public RemoteViews(String pkg, int layoutId) { this.layoutId = layoutId; }
    public void setTextViewText(int id, CharSequence t) { texts.put(id, t); }
    public void setOnClickPendingIntent(int id, PendingIntent p) { clicks.put(id, p); }
    public void setImageViewBitmap(int id, Bitmap b) {}
    public void setViewVisibility(int id, int v) { visibilities.put(id, v); }
    public void setContentDescription(int id, CharSequence d) { descriptions.put(id, d); }
    public void setBoolean(int id, String m, boolean b) {}
    public void setInt(int id, String m, int v) {}
    public void setImageViewResource(int id, int r) {}
}
''',
    'android/widget/TextView.java': '''package android.widget;
import android.content.Context;
import android.graphics.Typeface;
import android.view.View;
public class TextView extends View {
    private CharSequence text = "";
    private int maxWidth = Integer.MAX_VALUE;
    public TextView(Context c) { super(c); }
    public int textWrites, widthWrites;
    public void setText(CharSequence s) { textWrites++; text = s == null ? "" : s; }
    public CharSequence getText() { return text; }
    public void setTextSize(float s) {}
    public void setTextColor(int c) {}
    public void setTypeface(Typeface t) {}
    public void setGravity(int g) {}
    public void setMaxWidth(int w) { widthWrites++; maxWidth = w; }
    public int getMaxWidth() { return maxWidth; }
}
''',
    'android/widget/Toast.java': '''package android.widget;
import android.content.Context;
public class Toast {
    public static final int LENGTH_SHORT = 0;
    public static final int LENGTH_LONG = 1;
    public static Toast makeText(Context c, CharSequence s, int d) { return new Toast(); }
    public void show() {}
}
''',
}

JAVA_TESTS = '''package org.taku.tests;

import android.Manifest;
import android.app.NotificationManager;
import android.appwidget.AppWidgetHostView;
import android.appwidget.AppWidgetManager;
import android.appwidget.AppWidgetProviderInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.res.Resources;
import android.media.MediaDescription;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.Uri;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.RemoteViews;
import android.widget.TextView;
import java.io.File;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.Collections;
import org.agentos.agent.home.ui.InlineVideoHost;
import org.agentos.agent.home.ui.InlineVideoPlayer;

public final class VideoWindowHostTest {
    public static void main(String[] args) throws Exception {
        File tmpRoot = Files.createTempDirectory("taku-music-host-test").toFile();
        testBugScenarioAndPersistence(tmpRoot);
        testDirectSessionLinksAndOverride(tmpRoot);
        testTrackSwitchIsolationAndLinkDialogGuard(tmpRoot);
        testBoundedLru64Eviction(tmpRoot);
        testPermissionsAndWidgetRendering(tmpRoot);
        testInlineVideoHostAndPlayer(tmpRoot);
        org.taku.musicwidgets.MusicControlTest.run(newWidgetContext(new File(tmpRoot, "control"), true, false));
        System.out.println("VideoWindowHostTest: all assertions passed");
    }

    private static Context newWidgetContext(File prefsDir, boolean mediaControl, boolean listener) {
        Context app = new Context();
        app.setPrefsDir(prefsDir);
        app.setAppContext(app);
        app.grantPermission(Manifest.permission.MEDIA_CONTENT_CONTROL, mediaControl);
        NotificationManager nm = app.getSystemService(NotificationManager.class);
        nm.setGranted(new ComponentName(app.getPackageName(), "org.taku.musicwidgets.Sessions"), listener);
        Context act = new Context();
        act.setAppContext(app);
        act.setPrefsDir(prefsDir);
        act.grantPermission(Manifest.permission.MEDIA_CONTENT_CONTROL, mediaControl);
        return act;
    }

    private static MediaController ytmController(String tokenId, String title, String artist,
                                               String album, long duration, String mediaId, String mediaUri) {
        MediaController c = new MediaController("com.google.android.apps.youtube.music", new MediaSession.Token(tokenId));
        MediaMetadata.Builder mb = new MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
            .putString(MediaMetadata.METADATA_KEY_ALBUM, album)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, duration)
            .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, mediaId);
        if (mediaUri != null) mb.putString(MediaMetadata.METADATA_KEY_MEDIA_URI, mediaUri);
        c.setMetadata(mb.build());
        c.setPlaybackState(new PlaybackState(PlaybackState.STATE_PLAYING,
            PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_SKIP_TO_NEXT,
            100L, MediaSession.QueueItem.UNKNOWN_ID));
        return c;
    }

    private static Object callVideoSource(String method, Class<?>[] types, Object... args) throws Exception {
        Class<?> cls = Class.forName("org.taku.musicwidgets.VideoSource");
        Method m = cls.getDeclaredMethod(method, types);
        m.setAccessible(true);
        return m.invoke(null, args);
    }

    private static Object callWidget(String method, Class<?>[] types, Object... args) throws Exception {
        Class<?> cls = Class.forName("org.taku.musicwidgets.Widget");
        Method m = cls.getDeclaredMethod(method, types);
        m.setAccessible(true);
        return m.invoke(null, args);
    }

    private static void testBugScenarioAndPersistence(File tmpRoot) throws Exception {
        File prefsDir = new File(tmpRoot, "bug-repro");
        Context ctx = newWidgetContext(prefsDir, true, false);
        MediaController ytm = ytmController("tok-1", "Baby (feat. Ludacris)", "Justin Bieber",
            "My World 2.0", 214_000L, "ytm-withheld-track", null);

        // Before share: withheld session ID => unavailable
        checkEqual("unavailable", callVideoSource("descriptor", new Class[]{Context.class, MediaController.class}, ctx, ytm));

        String extracted = (String) callVideoSource("extractSharedYoutubeId",
            new Class[]{String.class}, "Watch Baby: https://music.youtube.com/watch?v=kffacxfA7G4&si=share123!");
        checkEqual("kffacxfA7G4", extracted);

        // LinkVideo opened on tok-1
        Object openedTrack = callVideoSource("current", new Class[]{MediaController.class}, ytm);

        // Simulate YouTube Music refreshing duration, mediaId, album, and MediaSession.Token before user clicks Link video
        ytm.setSessionToken(new MediaSession.Token("tok-2-refreshed"));
        ytm.setMetadata(new MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, "Baby (feat. Ludacris)")
            .putString(MediaMetadata.METADATA_KEY_ARTIST, "Justin Bieber")
            .putString(MediaMetadata.METADATA_KEY_ALBUM, "")
            .putLong(MediaMetadata.METADATA_KEY_DURATION, 219_500L)
            .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, "ytm-withheld-mv-refreshed")
            .build());
        Object nowTrack = callVideoSource("current", new Class[]{MediaController.class}, ytm);
        check((Boolean) callVideoSource("sameTrack", new Class[]{openedTrack.getClass(), nowTrack.getClass()}, openedTrack, nowTrack));

        callVideoSource("link", new Class[]{Context.class, nowTrack.getClass(), String.class}, ctx, nowTrack, extracted);
        checkEqual("youtube/kffacxfA7G4", callVideoSource("descriptor", new Class[]{Context.class, MediaController.class}, ctx, ytm));

        // Simulate full process restart: brand new Context backed by disk SharedPreferences, new token, different duration & MV title/artist formatting
        Context restartedCtx = newWidgetContext(prefsDir, true, false);
        MediaController restartedYtm = ytmController("tok-after-restart", "Baby [Official Music Video]",
            "Justin Bieber - Topic", "", 221_000L, "totally_different_id", null);
        checkEqual("youtube/kffacxfA7G4",
            callVideoSource("descriptor", new Class[]{Context.class, MediaController.class}, restartedCtx, restartedYtm));
    }

    private static void testDirectSessionLinksAndOverride(File tmpRoot) throws Exception {
        File prefsDir = new File(tmpRoot, "direct-links");
        Context ctx = newWidgetContext(prefsDir, true, false);

        // Direct MediaUri from YouTube Music without manual share
        MediaController directUri = ytmController("tok-u", "Blinding Lights", "The Weeknd",
            "After Hours", 200_000L, "not_an_id", "https://music.youtube.com/watch?v=fHI8X4OXluQ");
        checkEqual("youtube/fHI8X4OXluQ",
            callVideoSource("descriptor", new Class[]{Context.class, MediaController.class}, ctx, directUri));

        // Direct QueueItem link when metadata description lacks ID
        MediaController queueBacked = ytmController("tok-q", "Never Gonna Give You Up", "Rick Astley",
            "Whenever You Need Somebody", 213_000L, "queue_opaque", null);
        queueBacked.setPlaybackState(new PlaybackState(PlaybackState.STATE_PLAYING, PlaybackState.ACTION_PAUSE, 10L, 77L));
        queueBacked.setQueue(Collections.singletonList(new MediaSession.QueueItem(
            new MediaDescription.Builder()
                .setTitle("Never Gonna Give You Up (Official Video)")
                .setSubtitle("Rick Astley - Topic")
                .setMediaId("dQw4w9WgXcQ")
                .build(), 77L)));
        checkEqual("youtube/dQw4w9WgXcQ",
            callVideoSource("descriptor", new Class[]{Context.class, MediaController.class}, ctx, queueBacked));

        // Explicit confirmed link overrides Art Track session ID on the same track
        Object track = callVideoSource("current", new Class[]{MediaController.class}, directUri);
        callVideoSource("link", new Class[]{Context.class, track.getClass(), String.class}, ctx, track, "4NRXx6U8ABQ");
        checkEqual("youtube/4NRXx6U8ABQ",
            callVideoSource("descriptor", new Class[]{Context.class, MediaController.class}, ctx, directUri));
    }

    private static void testTrackSwitchIsolationAndLinkDialogGuard(File tmpRoot) throws Exception {
        File prefsDir = new File(tmpRoot, "isolation");
        Context ctx = newWidgetContext(prefsDir, true, false);
        MediaController baby = ytmController("tok-1", "Baby (feat. Ludacris)", "Justin Bieber",
            "My World 2.0", 214_000L, "x", null);
        Object babyTrack = callVideoSource("current", new Class[]{MediaController.class}, baby);
        callVideoSource("link", new Class[]{Context.class, babyTrack.getClass(), String.class}, ctx, babyTrack, "kffacxfA7G4");

        // Unlinked track by same artist -> unavailable (never bleeds Baby's MV)
        MediaController peaches = ytmController("tok-1", "Peaches", "Justin Bieber", "Justice", 198_000L, "y", null);
        checkEqual("unavailable", callVideoSource("descriptor", new Class[]{Context.class, MediaController.class}, ctx, peaches));

        // Same title by different artist -> unavailable
        MediaController otherBaby = ytmController("tok-1", "Baby", "Blueface", "", 180_000L, "z", null);
        checkEqual("unavailable", callVideoSource("descriptor", new Class[]{Context.class, MediaController.class}, ctx, otherBaby));

        // Spotify session -> unavailable
        MediaController spotify = new MediaController("com.spotify.music", new MediaSession.Token("tok-s"));
        spotify.setMetadata(new MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, "Baby")
            .putString(MediaMetadata.METADATA_KEY_ARTIST, "Justin Bieber")
            .build());
        checkEqual("unavailable", callVideoSource("descriptor", new Class[]{Context.class, MediaController.class}, ctx, spotify));

        // LinkVideo guard rejects track change while dialog is open
        Object peachesTrack = callVideoSource("current", new Class[]{MediaController.class}, peaches);
        check(!(Boolean) callVideoSource("sameTrack", new Class[]{babyTrack.getClass(), peachesTrack.getClass()}, babyTrack, peachesTrack));

        // Leading parenthetical preserved, not stripped to empty
        String crazy = (String) callVideoSource("normalizeTitle", new Class[]{String.class}, "(You Drive Me) Crazy (The Stop Remix!)");
        checkEqual("(you drive me) crazy", crazy);
    }

    private static void testBoundedLru64Eviction(File tmpRoot) throws Exception {
        File prefsDir = new File(tmpRoot, "lru");
        Context ctx = newWidgetContext(prefsDir, true, false);
        for (int i = 0; i < 65; i++) {
            String vid = String.format("vid%08d", i);
            MediaController c = ytmController("tok", "Track " + i, "Artist " + i, "", 1000L, "id", null);
            Object t = callVideoSource("current", new Class[]{MediaController.class}, c);
            callVideoSource("link", new Class[]{Context.class, t.getClass(), String.class}, ctx, t, vid);
        }
        Context reloaded = newWidgetContext(prefsDir, true, false);
        MediaController track0 = ytmController("tok2", "Track 0", "Artist 0", "", 1000L, "id", null);
        checkEqual("unavailable", callVideoSource("descriptor", new Class[]{Context.class, MediaController.class}, reloaded, track0));

        MediaController track1 = ytmController("tok2", "Track 1", "Artist 1", "", 1000L, "id", null);
        checkEqual("youtube/vid00000001", callVideoSource("descriptor", new Class[]{Context.class, MediaController.class}, reloaded, track1));

        // Touch track1 via re-link, then add track 65 -> track 2 gets evicted instead of track 1
        Object t1 = callVideoSource("current", new Class[]{MediaController.class}, track1);
        callVideoSource("link", new Class[]{Context.class, t1.getClass(), String.class}, reloaded, t1, "vid00000001");
        MediaController track65 = ytmController("tok2", "Track 65", "Artist 65", "", 1000L, "id", null);
        Object t65 = callVideoSource("current", new Class[]{MediaController.class}, track65);
        callVideoSource("link", new Class[]{Context.class, t65.getClass(), String.class}, reloaded, t65, "vid00000065");

        Context reloaded2 = newWidgetContext(prefsDir, true, false);
        MediaController track2 = ytmController("tok3", "Track 2", "Artist 2", "", 1000L, "id", null);
        checkEqual("unavailable", callVideoSource("descriptor", new Class[]{Context.class, MediaController.class}, reloaded2, track2));
        checkEqual("youtube/vid00000001", callVideoSource("descriptor", new Class[]{Context.class, MediaController.class}, reloaded2, track1));
        checkEqual("youtube/vid00000065", callVideoSource("descriptor", new Class[]{Context.class, MediaController.class}, reloaded2, track65));
    }

    private static void testPermissionsAndWidgetRendering(File tmpRoot) throws Exception {
        AppWidgetManager.reset();
        File prefsDir = new File(tmpRoot, "widget-render");
        Context ctx = newWidgetContext(prefsDir, true, false);
        AppWidgetManager awm = AppWidgetManager.getInstance(ctx);
        awm.register(48, new ComponentName("org.taku.musicwidgets", "org.taku.musicwidgets.Video"));
        org.taku.musicwidgets.MusicControlTest.bind(ctx, 48, "youtube_music");

        MediaController ytm = ytmController("tok-w", "Baby (feat. Ludacris)", "Justin Bieber",
            "My World 2.0", 214_000L, "opaque", null);
        ctx.getApplicationContext().getSystemService(MediaSessionManager.class)
            .setActiveSessions(Collections.singletonList(ytm));

        // Link the MV and render Widget.one -> RemoteViews inline_spec must contain youtube/kffacxfA7G4
        Object track = callVideoSource("current", new Class[]{MediaController.class}, ytm);
        callVideoSource("link", new Class[]{Context.class, track.getClass(), String.class}, ctx, track, "kffacxfA7G4");
        callWidget("one", new Class[]{Context.class, int.class}, ctx, 48);
        RemoteViews rv = awm.getLastUpdate(48);
        check(rv != null);
        checkEqual("youtube/kffacxfA7G4", rv.texts.get(org.taku.musicwidgets.R.id.inline_spec).toString());
        checkEqual("Album artwork for Baby (feat. Ludacris). Open YouTube Music",
            rv.descriptions.get(org.taku.musicwidgets.R.id.media).toString());
        check(ctx.getApplicationContext().getSystemService(MediaSessionManager.class).listenerCount() == 1);

        // Without MEDIA_CONTENT_CONTROL or NotificationListener: access is false, empty text instructs user
        Context deniedCtx = newWidgetContext(prefsDir, false, false);
        callWidget("one", new Class[]{Context.class, int.class}, deniedCtx, 48);
        RemoteViews deniedRv = awm.getLastUpdate(48);
        checkEqual("unavailable", deniedRv.texts.get(org.taku.musicwidgets.R.id.inline_spec).toString());
        checkEqual("Allow playback access", deniedRv.texts.get(org.taku.musicwidgets.R.id.empty).toString());

        // With NotificationListener fallback (developer-signed APK): access is true
        Context listenerCtx = newWidgetContext(prefsDir, false, true);
        listenerCtx.getApplicationContext().getSystemService(MediaSessionManager.class)
            .setActiveSessions(Collections.singletonList(ytm));
        callWidget("one", new Class[]{Context.class, int.class}, listenerCtx, 48);
        RemoteViews listenerRv = awm.getLastUpdate(48);
        checkEqual("youtube/kffacxfA7G4", listenerRv.texts.get(org.taku.musicwidgets.R.id.inline_spec).toString());

        // Keys inlinePause verifies current VideoSource.descriptor(c, m) before pausing
        org.taku.musicwidgets.Keys keys = new org.taku.musicwidgets.Keys();
        ytm.getTransportControls().paused = false;
        Intent stalePause = new Intent()
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 48)
            .putExtra("op", "inlinePause")
            .putExtra("src", "com.google.android.apps.youtube.music")
            .putExtra("descriptor", "youtube/other123456");
        keys.onReceive(listenerCtx, stalePause);
        check(!ytm.getTransportControls().paused);

        Intent validPause = new Intent()
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, 48)
            .putExtra("op", "inlinePause")
            .putExtra("src", "com.google.android.apps.youtube.music")
            .putExtra("descriptor", "youtube/kffacxfA7G4");
        keys.onReceive(listenerCtx, validPause);
        check(ytm.getTransportControls().paused);
    }

    private static void testInlineVideoHostAndPlayer(File tmpRoot) throws Exception {
        check(InlineVideoPlayer.valid("youtube/kffacxfA7G4"));
        check(!InlineVideoPlayer.valid("unavailable"));
        check(!InlineVideoPlayer.valid(""));
        check(!InlineVideoPlayer.valid(null));
        check(!InlineVideoPlayer.valid("youtube/short"));
        check(!InlineVideoPlayer.valid("vimeo/kffacxfA7G4"));

        Context homeCtx = new Context();
        homeCtx.setPackageName("org.agentos.agent");
        homeCtx.getResources().getDisplayMetrics().density = 2.625f; // Pixel 9: 420 dpi

        Resources musicRes = new Resources();
        musicRes.putIdentifier("inline_spec", "id", "org.taku.musicwidgets", 101);
        musicRes.putIdentifier("media", "id", "org.taku.musicwidgets", 102);
        musicRes.putIdentifier("toggle", "id", "org.taku.musicwidgets", 103);
        musicRes.putIdentifier("inline_pause", "id", "org.taku.musicwidgets", 104);
        homeCtx.getPackageManager().setResourcesForApplication("org.taku.musicwidgets", musicRes);

        FrameLayout touchFrame = new FrameLayout(homeCtx);
        touchFrame.setBounds(0, 0, 996, 736);
        touchFrame.dispatchAttach(true);

        AppWidgetProviderInfo info = new AppWidgetProviderInfo();
        info.provider = new ComponentName("org.taku.musicwidgets", "org.taku.musicwidgets.Video");
        AppWidgetHostView hosted = new AppWidgetHostView(homeCtx, info);
        hosted.setBounds(0, 0, 996, 736);

        FrameLayout widgetRoot = new FrameLayout(homeCtx);
        widgetRoot.setBounds(0, 0, 996, 736);
        TextView spec = new TextView(homeCtx);
        spec.setId(101);
        spec.setVisibility(View.GONE);
        spec.setText("unavailable");
        FrameLayout media = new FrameLayout(homeCtx);
        media.setId(102);
        // Pixel 9 4x3 media pane: ~369.5 x 226.3 dp -> 970 x 594 px
        media.setBounds(13, 13, 983, 607);
        media.setGlobalVisible(true, 13, 1200, 983, 1794);
        View toggle = new View(homeCtx);
        toggle.setId(103);
        toggle.setBounds(332, 620, 664, 736);

        widgetRoot.addView(spec);
        widgetRoot.addView(media);
        widgetRoot.addView(toggle);
        hosted.addView(widgetRoot);
        touchFrame.addView(hosted);

        InlineVideoHost.attach(touchFrame, hosted);
        check(touchFrame.getViewTreeObserver().listenerCount() == 1);

        // Initially unavailable -> transport null
        check(InlineVideoHost.transport(hosted) == null);

        // Repeated idle draws with the same unavailable message must not schedule another layout.
        TextView notice = (TextView) touchFrame.getChildAt(touchFrame.getChildCount() - 1);
        check(!notice.getText().toString().isEmpty());
        int textWrites = notice.textWrites, widthWrites = notice.widthWrites;
        touchFrame.getViewTreeObserver().dispatchPreDraw();
        check(notice.textWrites == textWrites && notice.widthWrites == widthWrites);

        // Update inline_spec directly before any onPreDraw -> transport() syncs immediately
        spec.setText("youtube/kffacxfA7G4");
        View transport = InlineVideoHost.transport(hosted);
        check(transport != null);
        checkEqual(InlineVideoHost.TRANSPORT, transport.getTag());
        check(transport.isShown());

        // Off-screen pager page (globalVisibleRect = false) -> transport null & hidden
        media.setGlobalVisible(false, 0, 0, 0, 0);
        check(InlineVideoHost.transport(hosted) == null);
        check(transport.getVisibility() == View.GONE);

        // Less than 95% visible -> transport null
        media.setGlobalVisible(true, 13, 1200, 500, 1794);
        check(InlineVideoHost.transport(hosted) == null);

        // Restored visible, but window unfocused -> transport null
        media.setGlobalVisible(true, 13, 1200, 983, 1794);
        touchFrame.setWindowFocus(false);
        check(InlineVideoHost.transport(hosted) == null);
        touchFrame.setWindowFocus(true);
        check(InlineVideoHost.transport(hosted) != null);

        // Sub-200x200 dp media pane -> transport null
        homeCtx.getResources().getDisplayMetrics().density = 3.0f; // 480 dpi => 594px = 198dp < 200dp
        check(InlineVideoHost.transport(hosted) == null);
        homeCtx.getResources().getDisplayMetrics().density = 2.625f;
        check(InlineVideoHost.transport(hosted) != null);

        // Click transport -> mounts PlayerContainer + InlineVideoPlayer; disallowIntercept stays inside PlayerContainer
        check(transport.performClick());
        ViewGroup playerContainer = null;
        for (int i = 0; i < touchFrame.getChildCount(); i++) {
            View child = touchFrame.getChildAt(i);
            if (child instanceof FrameLayout && child != hosted) {
                playerContainer = (FrameLayout) child;
                break;
            }
        }
        check(playerContainer != null);
        check(playerContainer.getChildAt(0) instanceof InlineVideoPlayer);
        InlineVideoPlayer mountedPlayer = (InlineVideoPlayer) playerContainer.getChildAt(0);
        touchFrame.disallowInterceptCalled = false;
        mountedPlayer.getParent().requestDisallowInterceptTouchEvent(true);
        check(!touchFrame.disallowInterceptCalled);

        android.webkit.WebViewClient oldClient = mountedPlayer.getWebViewClient();
        check(oldClient.onRenderProcessGone(mountedPlayer, null));
        check(mountedPlayer.destroyed);
        check(playerContainer.getParent() == null);
        touchFrame.getViewTreeObserver().dispatchPreDraw();
        check(notice.isShown());
        checkEqual("Video player stopped · Tap play to retry", notice.getText().toString());
        textWrites = notice.textWrites;
        widthWrites = notice.widthWrites;
        touchFrame.getViewTreeObserver().dispatchPreDraw();
        check(notice.textWrites == textWrites && notice.widthWrites == widthWrites);

        check(transport.performClick());
        ViewGroup retryContainer = (ViewGroup) touchFrame.getChildAt(touchFrame.indexOfChild(transport) - 1);
        InlineVideoPlayer retryPlayer = (InlineVideoPlayer) retryContainer.getChildAt(0);
        check(retryPlayer != mountedPlayer);
        check(oldClient.onRenderProcessGone(mountedPlayer, null));
        check(!retryPlayer.destroyed);
        touchFrame.getViewTreeObserver().dispatchPreDraw();
        check(!notice.isShown());
        InlineVideoHost.stop(touchFrame);
        check(retryPlayer.destroyed);

        // Re-inflate widget view with shifted resource IDs (adb install -r upgrade case) -> resolves new IDs dynamically
        Resources upgradedRes = new Resources();
        upgradedRes.putIdentifier("inline_spec", "id", "org.taku.musicwidgets", 201);
        upgradedRes.putIdentifier("media", "id", "org.taku.musicwidgets", 202);
        upgradedRes.putIdentifier("toggle", "id", "org.taku.musicwidgets", 203);
        upgradedRes.putIdentifier("inline_pause", "id", "org.taku.musicwidgets", 204);
        homeCtx.getPackageManager().setResourcesForApplication("org.taku.musicwidgets", upgradedRes);

        hosted.removeAllViews();
        FrameLayout newRoot = new FrameLayout(homeCtx);
        newRoot.setBounds(0, 0, 996, 736);
        TextView newSpec = new TextView(homeCtx);
        newSpec.setId(201);
        newSpec.setVisibility(View.GONE);
        newSpec.setText("youtube/fHI8X4OXluQ");
        FrameLayout newMedia = new FrameLayout(homeCtx);
        newMedia.setId(202);
        newMedia.setBounds(13, 13, 983, 607);
        newMedia.setGlobalVisible(true, 13, 1200, 983, 1794);
        View newToggle = new View(homeCtx);
        newToggle.setId(203);
        newToggle.setBounds(332, 620, 664, 736);
        newRoot.addView(newSpec);
        newRoot.addView(newMedia);
        newRoot.addView(newToggle);
        hosted.addView(newRoot);
        check(InlineVideoHost.transport(hosted) != null);

        // Detaching frame removes PreDraw listener
        touchFrame.dispatchAttach(false);
        check(touchFrame.getViewTreeObserver().listenerCount() == 0);
    }

    private static void check(boolean cond) {
        if (!cond) throw new AssertionError("Assertion failed");
    }

    private static void checkEqual(Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError("Expected <" + expected + "> but got <" + actual + ">");
        }
    }
}
'''

class VideoWindowHostTests(unittest.TestCase):
    def test_now_playing_and_record_shelf_have_separate_providers(self):
        clock = ROOT / 'system/desktop-widgets/clock'
        android = '{http://schemas.android.com/apk/res/android}'
        receivers = {r.get(android + 'name'): r for r in
                     ET.parse(clock / 'AndroidManifest.xml').findall('./application/receiver')}
        for name, label, size, layout in [
            ('.MusicWidget', 'Now playing', '2', 'widget'),
            ('.MusicShelfWidget', 'Record shelf', '4', 'music_shelf'),
        ]:
            with self.subTest(provider=name):
                receiver = receivers[name]
                self.assertEqual(receiver.get(android + 'label'), label)
                resource = receiver.find('meta-data').get(android + 'resource').removeprefix('@xml/')
                info = ET.parse(clock / 'res/xml' / f'{resource}.xml').getroot()
                self.assertEqual(info.get(android + 'targetCellWidth'), size)
                self.assertEqual(info.get(android + 'targetCellHeight'), size)
                self.assertEqual(info.get(android + 'initialLayout'), '@layout/' + layout)
                if name == '.MusicShelfWidget':
                    for dimension in ('minWidth', 'minHeight', 'minResizeWidth', 'minResizeHeight'):
                        self.assertEqual(info.get(android + dimension), '250dp')
                    self.assertEqual(info.get(android + 'resizeMode'), 'horizontal|vertical')

    def test_spotify_and_youtube_music_shelf(self):
        javac, java = find_jdk()
        widgets = ROOT / 'system/desktop-widgets'
        src = widgets / 'clock/src/org/taku/widgets'
        with tempfile.TemporaryDirectory() as classes:
            subprocess.run([javac, '--release', '17', '-d', classes, src / 'MusicSource.java',
                            src / 'ShelfSlots.java', widgets / 'tests/MusicShelfTest.java'], check=True)
            subprocess.run([java, '-cp', classes, 'org.taku.widgets.MusicShelfTest'], check=True)

    def test_video_window_widget_and_inline_host(self):
        javac, java = find_jdk()
        json_jar = find_org_json_jar()
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            stub_dir = root / 'stubs'
            classes_dir = root / 'classes'
            classes_dir.mkdir()
            for rel, code in ANDROID_STUBS.items():
                path = stub_dir / rel
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(code, encoding='utf-8')
            if json_jar is None:
                json_jar = root / 'json.jar'
                subprocess.run([sys.executable, ROOT / 'scripts/fetch-host-json.py', json_jar], check=True)
            test_java = stub_dir / 'org/taku/tests/VideoWindowHostTest.java'
            test_java.parent.mkdir(parents=True, exist_ok=True)
            test_java.write_text(JAVA_TESTS, encoding='utf-8')

            sources = [str(p) for p in sorted(stub_dir.rglob('*.java'))]
            sources.extend(str(p) for p in sorted(MUSIC_SRC.glob('*.java')))
            sources.append(str(ROOT / 'system/desktop-widgets/tests/MusicControlTest.java'))
            sources.append(str(HOME_UI_SRC / 'InlineVideoPlayer.java'))
            sources.append(str(HOME_UI_SRC / 'InlineVideoHost.java'))

            widgets = ROOT / 'system/desktop-widgets'
            shelf_src = widgets / 'clock/src/org/taku/widgets'
            sources.extend(str(shelf_src / f'{name}.java') for name in (
                'DataProvider', 'MusicShelfStore', 'MusicSource', 'ShelfSlots', 'ShelfWriteLimit', 'ShelfMetadataWorker'))
            sources.append(str(widgets / 'shared/org/taku/widgetkit/CallerAccess.java'))
            sources.extend(str(widgets / 'tests' / name) for name in ('ShelfStoreTest.java', 'MusicConnectionTest.java'))
            sources.append(str(HOME_UI_SRC.parent / 'MainMutation.java'))
            sources.append(str(HOME_UI_SRC.parent / 'widgets/VisibleMusicConnection.java'))

            cp = str(json_jar)
            compile_res = subprocess.run(
                [javac, '-Xlint:all,-rawtypes,-unchecked,-overrides,-serial', '--release', '17',
                 '-cp', cp, '-d', str(classes_dir), *sources],
                capture_output=True, text=True)
            self.assertEqual(compile_res.returncode, 0, compile_res.stdout + '\n' + compile_res.stderr)
            run_cp = f'{classes_dir}:{json_jar}'
            result = subprocess.run([java, '-cp', run_cp, 'org.taku.tests.VideoWindowHostTest'],
                                    capture_output=True, text=True)
            self.assertEqual(result.returncode, 0, result.stdout + '\n' + result.stderr)
            self.assertIn('VideoWindowHostTest: all assertions passed', result.stdout)
            for suite in ('org.taku.widgets.ShelfStoreTest', 'org.agentos.agent.home.widgets.MusicConnectionTest'):
                with self.subTest(suite=suite):
                    subprocess.run([java, '-ea', '-cp', run_cp, suite, str(root)], timeout=25, check=True)


if __name__ == '__main__':
    unittest.main()

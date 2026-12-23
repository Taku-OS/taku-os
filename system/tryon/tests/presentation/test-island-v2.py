#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Exercise the real notification publisher and SystemUI parser, with Android notification doubles."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile

ROOT = Path(__file__).resolve().parents[4]
COMMON = ROOT / 'system/tryon/common/org/taku/tryon/common'
ISLAND = ROOT / 'system/island'
JDK = Path(os.environ['JAVA_HOME']) / 'bin' if os.environ.get('JAVA_HOME') else Path()

# SystemUI renders the small icon as an alpha mask. Keep all three publishers on the
# same monochrome glyph. A missing resource used to pass the publisher's fallback.
mark = Path('res/drawable/tryon_island_mark.xml')
for module in ('proactivity', 'shopping-observer'):
    if (ROOT / 'system' / module / mark).read_bytes() != (ROOT / 'system/tryon/app' / mark).read_bytes():
        raise AssertionError(f'{module} uses a different LIVE notification mark')

STUBS = {
    'android/R.java': '''package android;
public class R { public static class drawable { public static int ic_menu_camera = 1; } }''',
    'android/graphics/drawable/Icon.java': 'package android.graphics.drawable; public class Icon {}',
    'android/os/Bundle.java': '''package android.os;
public class Bundle extends java.util.HashMap<String, Object> {
    public void putParcelable(String key, Object value) { put(key, value); }
    public void putString(String key, String value) { put(key, value); }
    public void putBundle(String key, Bundle value) { put(key, value); }
}''',
    'android/content/Context.java': '''package android.content;
import android.app.NotificationManager;
public class Context {
    public final NotificationManager manager = new NotificationManager();
    public Context getApplicationContext() { return this; }
    public <T> T getSystemService(Class<T> type) { return type.cast(manager); }
    public String getPackageName() { return "org.agentos.shopping"; }
    public Context getResources() { return this; }
    public int getIdentifier(String name, String kind, String pkg) {
        return "tryon_island_mark".equals(name) && "drawable".equals(kind) && getPackageName().equals(pkg) ? 19 : 0;
    }
    public Context getApplicationInfo() { return this; }
    public int uid = 10200;
}''',
    'android/app/PendingIntent.java': '''package android.app;
public record PendingIntent(String getCreatorPackage, int getCreatorUid) {}''',
    'android/app/NotificationChannel.java': '''package android.app;
public class NotificationChannel {
    public int importance;
    public NotificationChannel(String id, String name, int value) { importance = value; }
    public int getImportance() { return importance; }
}''',
    'android/app/NotificationManager.java': '''package android.app;
public class NotificationManager {
    public static final int IMPORTANCE_DEFAULT = 3, IMPORTANCE_NONE = 0;
    public NotificationChannel channel;
    public boolean enabled = true;
    public Notification posted;
    public void createNotificationChannel(NotificationChannel value) { channel = value; }
    public NotificationChannel getNotificationChannel(String id) { return channel; }
    public boolean areNotificationsEnabled() { return enabled; }
    public void notify(String tag, int id, Notification value) { posted = value; }
    public void cancel(String tag, int id) { posted = null; }
}''',
    'android/app/Notification.java': '''package android.app;
import android.os.Bundle;
import java.util.*;
public class Notification {
    public static final int VISIBILITY_PRIVATE = 0;
    public boolean ongoing;
    public long timeout;
    public int icon;
    public Bundle extras = new Bundle();
    public PendingIntent open, delete;
    public final List<Action> actions = new ArrayList<>();
    public record Action(String label, PendingIntent intent) {
        public record Builder(android.graphics.drawable.Icon icon, String label, PendingIntent intent) {
            public Action build() { return new Action(label, intent); }
        }
    }
    public static class BigTextStyle { public BigTextStyle bigText(String value) { return this; } }
    public static class Builder {
        private final Notification n = new Notification();
        public Builder(android.content.Context context, String channel) {}
        public Builder setSmallIcon(int value) { n.icon = value; return this; }
        public Builder setContentTitle(String value) { return this; }
        public Builder setContentText(String value) { return this; }
        public Builder setStyle(BigTextStyle style) { return this; }
        public Builder setOngoing(boolean value) { n.ongoing = value; return this; }
        public Builder setTimeoutAfter(long value) { n.timeout = value; return this; }
        public Builder setOnlyAlertOnce(boolean value) { return this; }
        public Builder setVisibility(int value) { return this; }
        public Builder setDeleteIntent(PendingIntent value) { n.delete = value; return this; }
        public Builder setContentIntent(PendingIntent value) { n.open = value; return this; }
        public Builder addAction(Action value) { n.actions.add(value); return this; }
        public Builder addExtras(Bundle value) { n.extras = value; return this; }
        public Notification build() { return n; }
    }
}''',
}

with tempfile.TemporaryDirectory() as folder:
    out = Path(folder)
    jar = out / 'json.jar'
    subprocess.run([sys.executable, '-B', ROOT / 'scripts/fetch-host-json.py', jar], check=True)
    for relative, contents in STUBS.items():
        target = out / relative
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_text(contents)
    subprocess.run([JDK / 'javac', '--release', '17', '-encoding', 'UTF-8', '-cp', jar, '-d', out,
                    *out.rglob('*.java'), *ISLAND.glob('tests/host-shims/android/util/*.java'),
                    ISLAND / 'src/com/android/systemui/taku/island/IslandPayload.java',
                    COMMON / 'IslandPayloadV2.java', COMMON / 'IslandPublisher.java',
                    Path(__file__).with_name('IslandPublisherTest.java')], check=True)
    subprocess.run([JDK / 'java', '-cp', os.pathsep.join([str(out), str(jar)]), 'IslandPublisherTest'], check=True)

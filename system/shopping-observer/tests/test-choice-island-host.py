#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Compile the observer-owned notification and exercise its real callbacks, without Android."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile
ROOT = Path(__file__).resolve().parents[3]
JSON = Path(sys.argv[1]).resolve(strict=True)
JDK = Path(os.environ['JAVA_HOME']) / 'bin' if os.getenv('JAVA_HOME') else Path()
STUBS = {'android.app.Notification': 'import android.os.Bundle;\n'
                             '    public class Notification {\n'
                             '        public static final int VISIBILITY_SECRET=-1;\n'
                             '        public Bundle extras;\n'
                             '        public boolean ongoing;\n'
                             '        public long timeout; public int visibility,icon;\n'
                             '        public PendingIntent deleteIntent,contentIntent;\n'
                             '        public final java.util.List<Action> actions=new '
                             'java.util.ArrayList<>();\n'
                             '        public record Action(String title,PendingIntent callback){\n'
                             '            public record Builder(android.graphics.drawable.Icon icon,String '
                             'title,PendingIntent callback){\n'
                             '                public Action build(){return new Action(title,callback);}\n'
                             '            }\n'
                             '        }\n'
                             '        public static class BigTextStyle {public BigTextStyle bigText(String '
                             'text){return this;}}\n'
                             '        public static class Builder {\n'
                             '            final Notification n=new Notification();\n'
                             '            public Builder(android.content.Context c,String channel){}\n'
                             '            public Builder setSmallIcon(int value){n.icon=value;return this;}\n'
                             '            public Builder setOngoing(boolean value){n.ongoing=value;return '
                             'this;}\n'
                             '            public Builder setTimeoutAfter(long ms){n.timeout=ms;return '
                             'this;}\n'
                             '            public Builder setVisibility(int value){n.visibility=value;return '
                             'this;}\n'
                             '            public Builder setContentTitle(String text){return this;}\n'
                             '            public Builder setContentText(String text){return this;}\n'
                             '            public Builder setStyle(BigTextStyle style){return this;}\n'
                             '            public Builder setDeleteIntent(PendingIntent '
                             'intent){n.deleteIntent=intent;return this;}\n'
                             '            public Builder setContentIntent(PendingIntent '
                             'intent){n.contentIntent=intent;return this;}\n'
                             '            public Builder addExtras(Bundle extras){n.extras=extras;return '
                             'this;}\n'
                             '            public Builder addAction(Action '
                             'action){n.actions.add(action);return this;}\n'
                             '            public Notification build(){return n;}\n'
                             '        }\n'
                             '    }',
 'android.app.NotificationChannel': 'public record NotificationChannel(String id,String name,int '
                                    'importance){\n'
                                    '        public int getImportance(){return importance;}\n'
                                    '    }',
 'android.app.NotificationManager': 'public class NotificationManager {\n'
                                    '        public static final int IMPORTANCE_NONE=0, '
                                    'IMPORTANCE_DEFAULT=3;\n'
                                    '        public boolean enabled=true, fail;\n'
                                    '        public int posts;\n'
                                    '        public NotificationChannel channel;\n'
                                    '        public final java.util.Map<String,NotificationChannel> channels=new java.util.HashMap<>();\n'
                                    '        public Notification current;\n'
                                    '        private String key;\n'
                                    '        public boolean areNotificationsEnabled(){return enabled;}\n'
                                    '        public NotificationChannel getNotificationChannel(String '
                                    'id){if(channel!=null && channel.id().equals(id))return channel;return channels.get(id);}\n'
                                    '        public void createNotificationChannel(NotificationChannel '
                                    'c){if(channel==null)channel=c;channels.putIfAbsent(c.id(),c);}\n'
                                    '        public void notify(String tag,int id,Notification n){\n'
                                    '            if(fail)throw new IllegalStateException("simulated '
                                    'notification failure");\n'
                                    '            posts++;key=tag+"/"+id;current=n;\n'
                                    '        }\n'
                                    '        public void cancel(String tag,int '
                                    'id){if((tag+"/"+id).equals(key))current=null;}\n'
                                    '    }',
 'android.app.PendingIntent': 'import android.content.*;\n'
                              '    public record PendingIntent(Intent intent,int flags){\n'
                              '        public static final int FLAG_ONE_SHOT=1,FLAG_IMMUTABLE=2;\n'
                              '        public static PendingIntent getBroadcast(Context c,int code,Intent '
                              'i,int flags){return new PendingIntent(i,flags);}\n'
                              '    }',
 'android.content.BroadcastReceiver': 'public abstract class BroadcastReceiver {public abstract void '
                                      'onReceive(Context c,Intent i);}',
 'android.content.Context': 'import java.util.*;import android.app.*;\n'
                            'public class Context {\n'
                            ' public static final int RECEIVER_NOT_EXPORTED=4;\n'
                            ' public final Map<String,BroadcastReceiver> receivers=new HashMap<>();\n'
                            ' public final NotificationManager manager=new NotificationManager();\n'
                            ' public <T>T getSystemService(Class<T> type){return type.cast(manager);}\n'
                            ' public void registerReceiver(BroadcastReceiver r,IntentFilter f,int '
                            'flags){if(flags!=RECEIVER_NOT_EXPORTED)throw new '
                            'AssertionError();receivers.put(f.action(),r);}\n'
                            ' public void unregisterReceiver(BroadcastReceiver '
                            'r){receivers.values().remove(r);}\n'
                            ' public String getPackageName(){return "org.agentos.shopping";}\n'
                            '}',
 'android.content.Intent': 'public class Intent {\n'
                           '        public static final String ACTION_SCREEN_OFF="screen_off", ACTION_VIEW="android.intent.action.VIEW";\n'
                           '        private final String action;\n'
                           '        private final android.net.Uri data;\n'
                           '        private final android.os.Bundle extras=new android.os.Bundle();\n'
                           '        public String pkg,identifier;\n'
                           '        public Intent(String action){this(action,null);}\n'
                           '        public Intent(String action,android.net.Uri data){this.action=action;this.data=data;}\n'
                           '        public Intent(Intent '
                           'other){this(other.action,other.data);pkg=other.pkg;identifier=other.identifier;extras.putAll(other.extras);}\n'
                           '        public String getAction(){return action;}\n'
                           '        public android.net.Uri getData(){return data;}\n'
                           '        public Intent setPackage(String value){pkg=value;return this;}\n'
                           '        public Intent setIdentifier(String value){identifier=value;return '
                           'this;}\n'
                           '        public Intent putExtra(String k,Object v){extras.put(k,v);return this;}\n'
                           '        public String getStringExtra(String k){return (String)extras.get(k);}\n'
                           '        public long getLongExtra(String k,long fallback){return '
                           '(Long)extras.getOrDefault(k,fallback);}\n'
                           '    }',
 'android.content.IntentFilter': 'public record IntentFilter(String action) {}',
 'android.net.Uri': 'public record Uri(String value) {public static Uri parse(String value){return new Uri(value);} public String toString(){return value;}}',
 'android.provider.Settings': 'public final class Settings {\n'
                              '        public static final String ACTION_APP_NOTIFICATION_SETTINGS="android.settings.APP_NOTIFICATION_SETTINGS";\n'
                              '        public static final String ACTION_CHANNEL_NOTIFICATION_SETTINGS="android.settings.CHANNEL_NOTIFICATION_SETTINGS";\n'
                              '        public static final String EXTRA_APP_PACKAGE="android.provider.extra.APP_PACKAGE";\n'
                              '        public static final String EXTRA_CHANNEL_ID="android.provider.extra.CHANNEL_ID";\n'
                              '    }',
 'android.graphics.drawable.Icon': 'public class Icon {}',
 'android.os.Bundle': 'public class Bundle extends java.util.HashMap<String,Object> {\n'
                      '        public String getString(String key,String fallback){return '
                      '(String)getOrDefault(key,fallback);}\n'
                      '        public void putString(String k,String v){put(k,v);}\n'
                      '        public void putBundle(String k,Bundle v){put(k,v);}\n'
                      '        public void putParcelable(String k,Object v){put(k,v);}\n'
                      '    }',
 'org.agentos.shopping.R': 'public class R {public static class drawable {public static int '
                           'tryon_island_mark=19;}}',
 'org.agentos.shopping.ReminderConnection': 'class ReminderConnection {static final String SOURCE="live_tryon"; static final String '
                                            'CONSENT_SUMMARY="LIVE image + camera video · Cloud AI / Up to '
                                            '60s · Billed by usage";}'}
main_activity = (ROOT / 'system/shopping-observer/src/org/agentos/shopping/MainActivity.java').read_text()
start = main_activity.index('    static Intent reminderSettingsIntent(')
end = main_activity.index('\n    }', start) + 6
STUBS['org.agentos.shopping.MainActivityRouting'] = (
    'import android.content.Intent; import android.net.Uri; import android.provider.Settings;\n'
    'final class MainActivityRouting {\n' + main_activity[start:end] + '\n}\n'
)
with tempfile.TemporaryDirectory(prefix='observer-choice-') as temporary:
    out = Path(temporary)
    files = []
    for qualified, body in STUBS.items():
        package, name = qualified.rsplit('.', 1)
        source = out / package.replace('.', '/') / (name + '.java')
        source.parent.mkdir(parents=True, exist_ok=True)
        source.write_text('package ' + package + ';\n' + body)
        files.append(source)
    files += [ROOT / 'system/shopping-observer/src/org/agentos/shopping/LiveChoiceIsland.java',
              ROOT / 'system/tryon/common/org/taku/tryon/common/IslandPayloadV2.java',
              ROOT / 'system/shopping-observer/tests/reminder-host/org/agentos/shopping/ChoiceIslandTest.java']
    subprocess.run([JDK / 'javac', '--release', '17', '-cp', JSON, '-d', out, *files], check=True)
    subprocess.run([JDK / 'java', '-cp', os.pathsep.join((temporary, str(JSON))),
                    'org.agentos.shopping.ChoiceIslandTest'], check=True, timeout=15)

#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Run the real LIVE host and registry against deterministic Android boundaries, offline."""
import os
from pathlib import Path
import subprocess
import sys
import tempfile

MODULE = Path(__file__).resolve().parents[1]
JSON = Path(sys.argv[1]).resolve(strict=True)
JDK = Path(os.environ['JAVA_HOME']) / 'bin' if os.getenv('JAVA_HOME') else Path()

# Keep these stubs in the temporary classpath only. They capture platform calls and let
# the test advance elapsed time separately from the host's scheduled callbacks.
STUBS = {
    'org.agentos.proactivity.R': '''public class R {public static class drawable {public static int tryon_island_mark=19;}}''',
    'android.util.Log': '''public class Log {public static void w(String tag,String msg,Throwable t){throw new AssertionError(t);}}''',
    'android.graphics.drawable.Icon': 'public class Icon {}',
    'android.provider.Settings': '''public class Settings {
        public static class Global {public static final String BOOT_COUNT="boot_count";
            public static int getInt(Object resolver,String key,int fallback){return 1;}}
    }''',
    'android.os.PowerManager': 'public class PowerManager {public boolean isInteractive(){return true;}}',
    'android.app.KeyguardManager': 'public class KeyguardManager {public boolean locked; public boolean isDeviceLocked(){return locked;}}',
    'android.os.Looper': 'public class Looper {public static Looper getMainLooper(){return new Looper();}}',
    'android.os.SystemClock': '''public class SystemClock {
        public static long now=1000;
        public static long elapsedRealtime(){return now;}
    }''',
    'android.os.Handler': '''import java.util.*;
    public class Handler {
        private static final Map<Runnable,Long> queue=new LinkedHashMap<>();
        public Handler(Looper looper){}
        public void post(Runnable r){postDelayed(r,0);}
        public void postDelayed(Runnable r,long delay){queue.put(r,SystemClock.now+delay);}
        public void removeCallbacks(Runnable r){queue.remove(r);}
        public void removeCallbacksAndMessages(Object token){queue.clear();}
        public static void advance(long ms){
            SystemClock.now+=ms;
            while(true){
                var next=queue.entrySet().stream().min(Map.Entry.comparingByValue()).orElse(null);
                if(next==null || next.getValue()>SystemClock.now)return;
                queue.remove(next.getKey());
                next.getKey().run();
            }
        }
    }''',
    'android.os.Bundle': '''public class Bundle extends java.util.HashMap<String,Object> {
        public String getString(String key,String fallback){return (String)getOrDefault(key,fallback);}
        public void putString(String k,String v){put(k,v);}
        public void putBundle(String k,Bundle v){put(k,v);}
        public void putParcelable(String k,Object v){put(k,v);}
    }''',
    'android.os.RemoteException': 'public class RemoteException extends Exception {}',
    'android.os.IBinder': '''public class IBinder {
        public interface DeathRecipient {void binderDied();}
        public DeathRecipient death;
        public void linkToDeath(DeathRecipient recipient,int flags){death=recipient;}
        public void unlinkToDeath(DeathRecipient recipient,int flags){death=null;}
    }''',
    'android.os.Message': '''public class Message {
        public int what,sendingUid; public Messenger replyTo;
        private Bundle data=new Bundle();
        public static Message obtain(Handler h,int operation){Message m=new Message();m.what=operation;return m;}
        public Bundle getData(){return data;}
        public void setData(Bundle b){data=b;}
    }''',
    'android.os.Messenger': '''public class Messenger {
        private final IBinder binder=new IBinder();
        public final java.util.List<org.json.JSONObject> replies=new java.util.ArrayList<>();
        public IBinder getBinder(){return binder;}
        public void send(Message message)throws RemoteException{
            replies.add(new org.json.JSONObject(message.getData().getString("payload","")));
        }
    }''',
    'android.content.pm.ApplicationInfo': 'public class ApplicationInfo {public int uid=10100;}',
    'android.content.pm.Signature': '''public class Signature {
        public byte value;
        public byte[] toByteArray(){return new byte[]{value};}
    }''',
    'android.content.pm.PackageInfo': '''public class PackageInfo {
        public long version=40;
        public long getLongVersionCode(){return version;}
        public SigningInfo signingInfo=new SigningInfo();
        public static class SigningInfo {
            public final Signature signer=new Signature();
            public Signature[] getApkContentsSigners(){return new Signature[]{signer};}
        }
    }''',
    'android.content.pm.PackageManager': '''public class PackageManager {
        public static final int GET_SIGNING_CERTIFICATES=1;
        public final PackageInfo info=new PackageInfo();
        public String[] getPackagesForUid(int uid){return uid==10100?new String[]{"org.agentos.shopping"}:null;}
        public PackageInfo getPackageInfo(String pkg,int flags){return info;}
        public ApplicationInfo getApplicationInfo(String pkg,int flags){return new ApplicationInfo();}
    }''',
    'android.content.IntentFilter': 'public record IntentFilter(String action) {}',
    'android.content.BroadcastReceiver': 'public abstract class BroadcastReceiver {public abstract void onReceive(Context c,Intent i);}',
    'android.content.Intent': '''public class Intent {
        public static final String ACTION_SCREEN_OFF="screen_off";
        private final String action;
        private final android.os.Bundle extras=new android.os.Bundle();
        public String pkg,identifier;
        public Intent(String action){this.action=action;}
        public Intent(Intent other){this(other.action);pkg=other.pkg;identifier=other.identifier;extras.putAll(other.extras);}
        public String getAction(){return action;}
        public Intent setPackage(String value){pkg=value;return this;}
        public Intent setIdentifier(String value){identifier=value;return this;}
        public Intent putExtra(String k,Object v){extras.put(k,v);return this;}
        public String getStringExtra(String k){return (String)extras.get(k);}
        public long getLongExtra(String k,long fallback){return (Long)extras.getOrDefault(k,fallback);}
    }''',
    'android.content.Context': '''import java.util.*;
    import android.app.*;
    import android.content.pm.PackageManager;
    public class Context {
        public static final int RECEIVER_NOT_EXPORTED=4;
        public final Map<String,BroadcastReceiver> receivers=new HashMap<>();
        public final NotificationManager manager=new NotificationManager();
        private final PackageManager packages=new PackageManager();
        private final KeyguardManager keyguard=new KeyguardManager();
        private final java.io.File files;
        public Context(java.io.File files){this.files=files;}
        public Context getApplicationContext(){return this;}
        public java.io.File getFilesDir(){return files;}
        public String getPackageName(){return "org.agentos.proactivity";}
        public PackageManager getPackageManager(){return packages;}
        public Object getContentResolver(){return null;}
        public <T> T getSystemService(Class<T> type){
            if(type==NotificationManager.class)return type.cast(manager);
            if(type==KeyguardManager.class)return type.cast(keyguard);
            return type.cast(new android.os.PowerManager());
        }
        public void registerReceiver(BroadcastReceiver r,IntentFilter f,int flags){
            if(flags!=RECEIVER_NOT_EXPORTED)throw new AssertionError("exported callback");
            receivers.put(f.action(),r);
        }
        public void unregisterReceiver(BroadcastReceiver r){receivers.values().remove(r);}
        public void deliver(Intent i){
            var receiver=receivers.get(i.getAction());
            if(receiver!=null)receiver.onReceive(this,i);
        }
    }''',
    'android.app.NotificationChannel': '''public record NotificationChannel(String id,String name,int importance){
        public int getImportance(){return importance;}
    }''',
    'android.app.NotificationManager': '''public class NotificationManager {
        public static final int IMPORTANCE_NONE=0, IMPORTANCE_DEFAULT=3;
        public boolean enabled=true, fail;
        public int posts;
        public NotificationChannel channel;
        public Notification current;
        private String key;
        public boolean areNotificationsEnabled(){return enabled;}
        public NotificationChannel getNotificationChannel(String id){return channel!=null && channel.id().equals(id)?channel:null;}
        public void createNotificationChannel(NotificationChannel c){if(channel==null)channel=c;}
        public void notify(String tag,int id,Notification n){
            if(fail)throw new IllegalStateException("simulated notification failure");
            posts++;key=tag+"/"+id;current=n;
        }
        public void cancel(String tag,int id){if((tag+"/"+id).equals(key))current=null;}
    }''',
    'android.app.PendingIntent': '''import android.content.*;
    public record PendingIntent(Intent intent,int flags){
        public static final int FLAG_ONE_SHOT=1,FLAG_IMMUTABLE=2;
        public static PendingIntent getBroadcast(Context c,int code,Intent i,int flags){return new PendingIntent(i,flags);}
    }''',
    'android.app.Notification': '''import android.os.Bundle;
    public class Notification {
        public static final int VISIBILITY_SECRET=-1;
        public Bundle extras;
        public boolean ongoing;
        public long timeout; public int visibility,icon;
        public PendingIntent deleteIntent,contentIntent;
        public final java.util.List<Action> actions=new java.util.ArrayList<>();
        public record Action(String title,PendingIntent callback){
            public record Builder(android.graphics.drawable.Icon icon,String title,PendingIntent callback){
                public Action build(){return new Action(title,callback);}
            }
        }
        public static class BigTextStyle {public BigTextStyle bigText(String text){return this;}}
        public static class Builder {
            final Notification n=new Notification();
            public Builder(android.content.Context c,String channel){}
            public Builder setSmallIcon(int value){n.icon=value;return this;}
            public Builder setOngoing(boolean value){n.ongoing=value;return this;}
            public Builder setTimeoutAfter(long ms){n.timeout=ms;return this;}
            public Builder setVisibility(int value){n.visibility=value;return this;}
            public Builder setContentTitle(String text){return this;}
            public Builder setContentText(String text){return this;}
            public Builder setStyle(BigTextStyle style){return this;}
            public Builder setDeleteIntent(PendingIntent intent){n.deleteIntent=intent;return this;}
            public Builder setContentIntent(PendingIntent intent){n.contentIntent=intent;return this;}
            public Builder addExtras(Bundle extras){n.extras=extras;return this;}
            public Builder addAction(Action action){n.actions.add(action);return this;}
            public Notification build(){return n;}
        }
    }''',
    'org.agentos.surfaces.client.SurfaceClient': '''import org.agentos.surfaces.SurfaceSpec;
    public class SurfaceClient {
        public record ActionEvent(String id,long revision,String actionId,Object data){}
        public interface Listener {
            void onConnected();
            void onEvent(String type,String id,long revision,String value);
            void onAction(ActionEvent event);
        }
        public static SurfaceClient latest;
        public SurfaceSpec published;
        public int connects,posts;
        public SurfaceClient(android.content.Context c,Listener listener){latest=this;}
        public void connect(){connects++;}
        public void publish(SurfaceSpec spec){published=spec;posts++;}
        public void dismiss(String id){if(published!=null && published.id().equals(id))published=null;}
        public void close(){}
    }''',
    'org.agentos.proactivity.EventSourceClient': '''public class EventSourceClient {
        public static int events, presented, accepted;
        public static String shownId, acceptedId;
        public static void personalReceipt(android.content.Context c,org.json.JSONObject body,boolean choice) {
            if (choice) { accepted++; acceptedId=body.getString("candidateId"); }
            else { presented++; shownId=body.getString("candidateId"); }
        }
        public static void publish(android.content.Context c,String type,org.json.JSONObject body){events++;}
    }''',
}

with tempfile.TemporaryDirectory(prefix='live-choice-') as tmp:
    out = Path(tmp)
    files = []
    for qualified, body in STUBS.items():
        package, name = qualified.rsplit('.', 1)
        source = out / package.replace('.', '/') / (name + '.java')
        source.parent.mkdir(parents=True, exist_ok=True)
        source.write_text('package ' + package + ';\n' + body)
        files.append(source)

    files.extend((MODULE / 'contract/org/agentos/proactivity/api').glob('*.java'))
    files.extend(MODULE / 'src/org/agentos/proactivity' / (name + '.java') for name in (
        'HostRuntime', 'LiveChoiceIsland', 'SettledObserver', 'PromptPresentation', 'RegistryStore'))
    files += [
        MODULE.parent / 'surfaces/contract/org/agentos/surfaces/SurfaceSpec.java',
        MODULE.parent / 'tryon/common/org/taku/tryon/common/IslandPayloadV2.java',
        MODULE / 'tests/host/android/util/AtomicFile.java',
        MODULE / 'tests/live-choice/LiveChoiceHostTest.java',
    ]
    subprocess.run([JDK / 'javac', '--release', '17', '-encoding', 'UTF-8', '-cp', JSON,
                    '-d', out, *files], check=True)
    subprocess.run([JDK / 'java', '-cp', os.pathsep.join((tmp, str(JSON))),
                    'org.agentos.proactivity.LiveChoiceHostTest', tmp], check=True, timeout=30)

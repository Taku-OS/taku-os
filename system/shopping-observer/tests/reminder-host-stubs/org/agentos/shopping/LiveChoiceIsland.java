package org.agentos.shopping;
import android.content.Context; import android.app.NotificationManager;
final class LiveChoiceIsland {
 static final long TTL_MS=60000; static String block; static LiveChoiceIsland latest;
 interface Listener {void choice(String id,long revision,String action);}
 final Listener listener; boolean visible; String id;long revision;
 LiveChoiceIsland(Context context,Listener listener){this.listener=listener;latest=this;}
 static String blocked(NotificationManager m){return block;}
 String show(String id,long revision){this.id=id;this.revision=revision;visible=block==null;return block;}
 void dismissCurrent(){visible=false;} void close(){visible=false;}
 void choose(String action){visible=false;listener.choice(id,revision,action);}
}

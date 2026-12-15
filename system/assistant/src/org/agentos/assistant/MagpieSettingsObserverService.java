package org.agentos.assistant;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.Settings;
import org.json.JSONObject;

/** Hosts the Broker's Settings observer in an ActivityManager-managed system process. */
public final class MagpieSettingsObserverService extends Service {
 final Handler main=new Handler(Looper.getMainLooper());
 final ContentObserver observer=new ContentObserver(main){
  @Override public void onChange(boolean self,Uri uri){String key=uri==null?null:uri.getLastPathSegment();
   if(uri==null||uri.equals(Settings.Global.CONTENT_URI)||key==null||key.equals("taku_system_ai_config")){notifyBroker();notifySystemAi();}
   else if(key.startsWith("taku_ai_"))notifySystemAi();}
  @Override public void onChange(boolean self){onChange(self,null);}
 };
 final Runnable notify=new Runnable(){public void run(){try{NativeClient.async(new JSONObject().put("op","magpieSettingsChanged"),new NativeClient.Callback(){public void ready(JSONObject ignored){}public void failed(String ignored){main.postDelayed(notify,5000);}});}catch(Exception e){main.postDelayed(this,5000);}}};
 void notifyBroker(){main.removeCallbacks(notify);main.post(notify);}
 // System AI switches (taku_ai_*) changed outside the broker, e.g. `settings put global`: the broker
 // drops its cached configuration and pushes the new state to Taku Audio.
 final Runnable notifySystemAi=new Runnable(){public void run(){try{NativeClient.async(new JSONObject().put("op","systemAiSettingsChanged"),new NativeClient.Callback(){public void ready(JSONObject ignored){}public void failed(String ignored){main.postDelayed(notifySystemAi,5000);}});}catch(Exception e){main.postDelayed(this,5000);}}};
 void notifySystemAi(){main.removeCallbacks(notifySystemAi);main.post(notifySystemAi);}
 @Override public void onCreate(){super.onCreate();TakuAccountTokenServer.ensureStarted(this);getContentResolver().registerContentObserver(Settings.Global.CONTENT_URI,true,observer);notifyBroker();
  // Changes made while no observer was registered were never reported: resync once now. The broker
  // restarts this service within a minute when its process is gone.
  notifySystemAi();}
 // The broker starts this service every minute: that is also when a Taku Credits registration
 // change the broker missed (down, restarting, Magpie not ready) is pushed again. It does not
 // resync System AI settings; the registered observer reports their changes.
 @Override public int onStartCommand(Intent intent,int flags,int startId){notifyBroker();syncTakuAccount();return START_STICKY;}
 void syncTakuAccount(){Context app=getApplicationContext();NativeClient.io.execute(()->{try{TakuAuthManager.get(app).onUserUnlocked();}catch(Exception ignored){}});}
 @Override public void onDestroy(){main.removeCallbacks(notify);main.removeCallbacks(notifySystemAi);getContentResolver().unregisterContentObserver(observer);super.onDestroy();}
 @Override public IBinder onBind(Intent intent){return null;}
}

package org.agentos.memory;

import android.app.Instrumentation;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.os.Bundle;
import java.io.File;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Actual release queue. The model verdict and Home's write/ack boundary are controlled. */
public final class DeliveryChecks extends Instrumentation {
    private static final String SOURCE="com.example.chat";
    private final String day=LocalDate.now().plusDays(1)+"T";
    private MemoryStore store;
    private final ArrayDeque<String> jobs=new ArrayDeque<>();
    private InvitationConflicts flow;
    private Context context;
    private int cases;

    private JSONObject slot(String start,String end)throws Exception{
        return new JSONObject().put("start",day+start).put("end",day+end).put("zone",ZoneId.systemDefault().getId());
    }
    private void save(String text,JSONObject slot)throws Exception{
        store.explicitAction("remember",new JSONObject().put("thread","delivery").put("turn",text)
                .put("speaker","user").put("text","Remember "+text).put("quote",text)
                .put("allowUse",true).put("schedule",slot),false);
    }
    private static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
    private JSONObject call(String op)throws Exception{return FeedCards.call(context,"feed/"+op,new JSONObject());}
    private JSONArray stored()throws Exception{return call("list").getJSONObject("stub").getJSONArray("stored");}

    private void exercise(String change,boolean generated,boolean afterWrite)throws Exception{
        String key="case"+(++cases),text="Synthetic lunch request "+key+" at noon",title="Colleague "+key;
        call("reset");
        store.prefs.edit().putBoolean("nudges",false).putBoolean("feedDescribe",generated).apply();
        var ticket=flow.posted(key,SOURCE,store.now());
        var record=store.ingest(SOURCE,"notification",title,title+"\n"+text,0,ticket);
        flow.accepted(ticket,new JSONObject().put("ok",true).put("result",new JSONObject().put("notificationVersion",key)),text);
        String token=jobs.remove();
        flow.input(token,flow.prepare(token).getString("model"));
        flow.complete(token,new JSONObject().put("selection",slot("12:00","13:00").put("intent","invite_self")));
        store.prefs.edit().putBoolean("nudges",true).apply();
        var capture=new Proactive.Capture(store,SOURCE,record.getString("id"),ticket);
        check(capture.current(store),"capture was not eligible");
        var started=new CountDownLatch(1);
        var release=new CountDownLatch(1);
        if(afterWrite)call("pause-reply");
        else {
            ProactiveNotice.FEED.execute(()->{
                started.countDown();
                try{release.await(15,TimeUnit.SECONDS);}catch(InterruptedException e){Thread.currentThread().interrupt();}
            });
            check(started.await(2,TimeUnit.SECONDS),"queue not paused");
        }
        long id=-1;
        try{
            id=ProactiveNotice.deliver(context,store,"message",title,"Test reminder "+key,key,text,store.now(),
                    new JSONObject().put("message",text).put("package",SOURCE).put("request",true),capture);
            if(afterWrite){
                check(call("await-write").getBoolean("written"),"Home did not write the card");
                String card=stored().getString(0);
                check(card.startsWith(generated?"agent-generated:":"memory.nudge."),"wrong publication path "+card);
            }
            switch(change){
                case "keep" -> { }
                case "remove" -> flow.remove(key,store.now());
                case "forget" -> store.forget(record.getString("id"));
                case "replace" -> {
                    var next=flow.posted(key,SOURCE,store.now()+1);
                    flow.accepted(next,new JSONObject().put("ok",true).put("result",
                            new JSONObject().put("notificationVersion",key+"-updated")),"Updated meeting time");
                    check(jobs.size()==1,"expected replacement comparison");
                }
                case "revoke" -> flow.select("");
                default -> throw new AssertionError(change);
            }
        }finally{
            release.countDown();
            if(afterWrite)call("release-reply");
        }
        ProactiveNotice.FEED.submit(()->{}).get(15,TimeUnit.SECONDS);
        boolean keep=change.equals("keep");
        check(capture.current(store)==keep,"unexpected eligibility "+change);
        check(stored().length()==(keep?1:0),"stale card survived "+change+" "+generated+" "+afterWrite);
        if(!keep){
            check(store.nudges(0,100).toString().indexOf(key)<0,"stale local reminder "+key);
            if(!afterWrite)check(call("list").getJSONArray("recentActions").length()==1,"unexpected publish before cancellation");
        }
        ProactiveNotice.settle(context,id);
    }
    // Exercise the real main-handler post and SurfaceClient Messenger. Only the
    // receiving service is replaced, so the test can observe every publish.
    private void displayChecks()throws Exception{
        store.configure(new JSONObject().put("feedCards",false).put("nudges",true));
        var sends=new java.util.concurrent.atomic.AtomicInteger();
        var dismissals=new java.util.concurrent.atomic.AtomicInteger();
        var main=new android.os.Handler(android.os.Looper.getMainLooper(),message->{
            if(message.what==1)sends.incrementAndGet();
            if(message.what==2)dismissals.incrementAndGet();
            return true;
        });
        var sink=new android.os.Messenger(main);
        var binding=new ContextWrapper(context){
            @Override public Context getApplicationContext(){return this;}
            @Override public boolean bindService(android.content.Intent intent,android.content.ServiceConnection connection,int flags){
                connection.onServiceConnected(intent.getComponent(),sink.getBinder());
                return true;
            }
            @Override public void unbindService(android.content.ServiceConnection connection){}
        };
        var service=new ObservationService();
        var previous=ObservationService.current;
        runOnMainSync(()->{
            service.store=store;
            service.surfaces=new org.agentos.surfaces.client.SurfaceClient(binding,
                    new org.agentos.surfaces.client.SurfaceClient.Listener(){
                        public void onConnected(){service.connected=true;}
                        public void onEvent(String type,String id,long revision,String value){}
                    });
            service.surfaces.connect();
            ObservationService.current=service;
        });
        try{
            for(String change:new String[]{"keep","regrant","remove","forget","during-send","before-notify"}){
                String key="display-"+change;
                store.prefs.edit().putBoolean("nudges",false).apply();
                var ticket=flow.posted(key,SOURCE,store.now(),false);
                var record=store.ingest(SOURCE,"notification","Colleague","Colleague\n"+key,
                        store.config().getLong("generation"),ticket);
                ticket.endCapture();
                store.prefs.edit().putBoolean("nudges",true).apply();
                var capture=new Proactive.Capture(store,SOURCE,record.getString("id"),ticket);
                check(capture.current(store),"display fixture must start authorized");
                long now=store.now();
                int before=sends.get(),withdrawals=dismissals.get();
                if(change.equals("during-send") || change.equals("before-notify")){
                    long id=store.saveNudge("message","Test",key,key,"",now);
                    var display=new ProactiveNotice.Display(context,store,id,capture);
                    boolean beforeNotify=change.equals("before-notify");
                    ProactiveNotice.build(context,id,"Test",key,true);
                    if(beforeNotify)flow.remove(key,now);
                    display.publish(Runnable::run,()->{
                        sends.incrementAndGet();
                        flow.remove(key,now);
                    });
                    waitForIdleSync();
                    check(sends.get()==before+(beforeNotify?0:1) && dismissals.get()>withdrawals,
                            "notification boundary did not settle "+change);
                }else{
                    // The main queue is paused until this action returns.
                    var error=new java.util.concurrent.atomic.AtomicReference<Exception>();
                    runOnMainSync(()->{
                        try{
                            ProactiveNotice.deliver(context,store,"message","Test",key,key,"",now,null,capture);
                            switch(change){
                                case "regrant" -> {
                                    store.configure(new JSONObject().put("sources",new JSONArray()));
                                    store.configure(new JSONObject().put("sources",new JSONArray().put(SOURCE)));
                                }
                                case "remove" -> flow.remove(key,now);
                                case "forget" -> store.forget(record.getString("id"));
                            }
                        }catch(Exception failure){error.set(failure);}
                    });
                    if(error.get()!=null)throw error.get();
                    waitForIdleSync();
                    check(sends.get()==before+(change.equals("keep")?1:0),"unexpected system hint "+change);
                }
                check(store.nudges(0,100).toString().contains(key)==change.equals("keep"),
                        "incorrect local reminder after "+change);
                cases++;
            }
        }finally{
            runOnMainSync(()->{ObservationService.current=previous;service.surfaces.close();});
        }
    }

    @Override public void onCreate(Bundle args){super.onCreate(args);start();}
    @Override public void onStart(){
        var result=new Bundle();
        try {
            var app=getTargetContext();
            check("ranchu".equals(android.os.Build.HARDWARE),"isolated emulator only");
            check("org.agentos.memorytests.homefeed".equals(app.getPackageManager()
                    .resolveContentProvider(FeedCards.AUTHORITY,0).packageName),"requires test Home");
            context=new ContextWrapper(app){
                @Override public File getDatabasePath(String name){return super.getDatabasePath("delivery-test-"+name);}
                @Override public SharedPreferences getSharedPreferences(String name,int mode){
                    return super.getSharedPreferences("delivery-test-"+name,mode);
                }
            };
            app.deleteDatabase("delivery-test-memories.db");
            store=new MemoryStore(context,()->{});
            store.prefs.edit().clear().putBoolean("enabled",true).putStringSet("sources",Set.of(SOURCE))
                    .putString("invitationSource",SOURCE)
                    .putBoolean("feedCards",true).commit();
            flow=new InvitationConflicts(store,()->true,jobs::add);
            save("Synthetic evening planning",slot("19:00","20:00"));
            exercise("keep",false,false);
            exercise("keep",true,false);
            exercise("forget",false,false);
            exercise("remove",true,false);
            exercise("remove",false,true);
            exercise("forget",true,true);
            exercise("revoke",true,true);
            store.prefs.edit().putString("invitationSource",SOURCE).apply();
            exercise("replace",false,false);
            call("reset");
            displayChecks();
            result.putInt("passed",cases);
            finish(-1,result);
        }catch(Throwable e){result.putString("failure",android.util.Log.getStackTraceString(e));finish(0,result);}
    }
}

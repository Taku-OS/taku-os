package org.agentos.memory;

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;
import static org.agentos.memory.InvitationConflicts.Route;

/** Versioned notifications and queued prompts against a real Memory store. */
final class NotificationCaptureTests {
    private static final String SOURCE="com.example.chat", KEY="ordinary-invitation";
    private final StoreTests test;
    private final MemoryStore store;
    private final AtomicBoolean permission=new AtomicBoolean(true);
    private final ArrayDeque<String> jobs=new ArrayDeque<>();
    private final InvitationConflicts input;
    private final String day=java.time.LocalDate.now().plusDays(1).toString();
    private long at;

    NotificationCaptureTests(StoreTests test,MemoryStore store){
        this.test=test;
        this.store=store;
        at=store.now()-30_000;
        input=new InvitationConflicts(store,permission::get,jobs::add);
    }

    private JSONObject slot(String start,String end)throws Exception{
        return new JSONObject().put("start",day+"T"+start).put("end",day+"T"+end)
                .put("zone",java.time.ZoneId.systemDefault().getId());
    }

    private String remember(String name,String start,String end)throws Exception{
        return store.explicitAction("remember",new JSONObject().put("thread","notifications").put("turn",name)
                .put("speaker","user").put("text","记住"+name).put("quote",name).put("allowUse",true)
                .put("schedule",slot(start,end)),false).getString("id");
    }

    private InvitationConflicts.Ticket post(String key,String version,String text,JSONObject time)throws Exception{
        var ticket=input.posted(key,SOURCE,++at);
        input.accepted(ticket,test.busReceipt(version,false),text);
        String token=jobs.remove();
        input.input(token,input.prepare(token).getString("model"));
        test.check(ticket.mayRemind(),"ordinary reminders need the receipt but do not wait for the comparison model");
        input.complete(token,time==null?new JSONObject():new JSONObject().put("selection",time.put("intent","invite_self")));
        return ticket;
    }

    private void configure(String name,Object value)throws Exception{store.configure(new JSONObject().put(name,value));}

    private void routes()throws Exception{
        var clash=post(KEY,"clash","Evening invitation",slot("19:30","20:30"));
        test.check(clash.mayRemind() && input.read(store.now()).getJSONArray("conflicts").length()==1,
                "a read-only overlap does not suppress an ordinary reminder");
        var bad=post(KEY,"unavailable","No result",null);
        test.check(bad.mayRemind() && !clash.mayRemind(),"unavailable classification yields to ordinary reminders");
        permission.set(false);
        test.check(!bad.mayRemind(),"revoking notification access blocks the bound capture immediately");
        permission.set(true);
        var rejected=input.posted(KEY,SOURCE,++at);
        input.rejected(rejected);
        test.check(rejected.mayRemind() && !bad.mayRemind(),"failed receipt releases this capture only");
        input.remove(KEY,at);
        test.check(!rejected.mayRemind(),"removal after a failed bus receipt cancels a delayed ordinary reminder");
        var stale=input.posted(KEY,SOURCE,++at);
        input.remove(KEY,at);
        test.check(stale.outcome.get()==Route.STALE && !stale.mayRemind(),"notification withdrawal cancels delayed work");
    }

    private void captureRaces()throws Exception{
        var previous=store.prefs.getStringSet("sources",java.util.Set.of());
        long generation=store.configure(new JSONObject().put("nudges",true)
                .put("sources",new JSONArray().put(SOURCE))).getLong("generation");
        var gate=new java.util.concurrent.CountDownLatch(1);
        Proactive.io.execute(()->{
            try{gate.await(30,java.util.concurrent.TimeUnit.SECONDS);}
            catch(InterruptedException interrupted){Thread.currentThread().interrupt();}
        });
        try{
            String text="明天中午12:00到13:00一起去吃饭吗？", body="小雨\n"+text;
            var ticket=input.posted("forget",SOURCE,++at);
            var row=store.ingest(SOURCE,"notification","小雨",body,generation,ticket);
            test.check(row!=null && ticket.outcome.getNumberOfDependents()==1,"ordinary reminder awaits the receipt");
            var capture=new Proactive.Capture(SOURCE,row.getString("id"),ticket);
            store.forget(capture.id());
            input.accepted(ticket,test.busReceipt("late",false),text);
            test.check(jobs.isEmpty() && ticket.outcome.get()==Route.STALE && !capture.current(store),
                    "a user forget before the bus receipt terminates both paths");
            test.fails(()->store.queueGeneration("nudge",body,capture),"forgotten input cannot enter a model job");

            for(boolean clash:List.of(false,true)){
                String key="duplicate-"+clash;
                String msg=clash?"明晚19:30到20:30一起去打网球吗？":"明天中午12:00到13:00一起吃面吗？";
                var first=input.posted(key,SOURCE,++at);
                var saved=store.ingest(SOURCE,"notification","小雨","小雨\n"+msg,generation,first);
                var newer=input.posted(key,SOURCE,++at);
                var duplicate=store.ingest(SOURCE,"notification","小雨","小雨\n"+msg,generation,newer);
                test.check(saved!=null && duplicate==null && first.outcome.get()==Route.STALE
                        && newer.outcome.getNumberOfDependents()==1,"only the replacement receipt owns the duplicate capture");
                input.accepted(first,test.busReceipt(key,false),msg);
                input.accepted(newer,test.busReceipt(key,true),msg);
                test.check(jobs.size()==1,"identical pre-receipt repost produces one comparison");
                var token=jobs.remove();
                input.input(token,input.prepare(token).getString("model"));
                var interval=clash?slot("19:30","20:30"):slot("12:00","13:00");
                input.complete(token,new JSONObject().put("selection",interval.put("intent","invite_self")));
                var claim=new Proactive.Capture(SOURCE,saved.getString("id"),newer);
                test.check(newer.outcome.get()==Route.MESSAGE && claim.current(store)
                        && input.read(store.now()).getJSONArray("conflicts").length()==(clash?1:0),
                        "one ordinary reminder owner regardless of the read-only comparison");
                if(!clash){
                    var job=store.queueGeneration("nudge",msg,claim);
                    var check=store.queueGeneration("check",msg,claim);
                    test.check(store.jobInput(job).getString("input").equals(msg),"current prompt reaches the broker");
                    store.forget(claim.id());
                    test.fails(()->store.jobInput(job),"a repeated job read rechecks the capture");
                    test.fails(()->store.jobInput(check),"a queued review cannot read a forgotten source");
                    store.finishGeneration(job);
                    store.finishGeneration(check);
                }
                input.remove(key,at);
            }
        }finally{
            configure("nudges",false);
            configure("sources",new JSONArray(previous));
            gate.countDown();
            Proactive.io.submit(()->{}).get(3,java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    void run()throws Exception{
        String plan=remember("明晚七点到八点参加评审","19:00","20:00");
        store.prefs.edit().putString("invitationSource",SOURCE).apply();
        try{
            routes();
            captureRaces();
        }finally{
            input.select("");
            input.read(store.now());
            store.explicitAction("explicitManage",store.explicit.get(plan,true,false).put("action","forget"),true);
        }
    }
}

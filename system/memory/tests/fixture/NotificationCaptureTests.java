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

    private Proactive.Capture capture(InvitationConflicts.Ticket ticket,String source,String text)throws Exception{
        long generation=store.config().getLong("generation");
        var saved=store.ingest(source,"notification","Test","Test\n"+text,generation,ticket);
        ticket.endCapture();
        return new Proactive.Capture(store,source,saved.getString("id"),ticket);
    }

    // A real broker read must relinquish Memory's monitor while the bus settles a repost.
    private void pendingRead(boolean same)throws Exception{
        String key="pending-"+same,text="Dinner request "+key;
        var original=input.posted(key,SOURCE,++at);
        var owner=capture(original,SOURCE,text);
        input.accepted(original,test.busReceipt(key,false),text);
        jobs.remove();
        String job=store.queueGeneration("nudge",text,owner);
        var next=input.posted(key,SOURCE,++at);
        var executor=java.util.concurrent.Executors.newSingleThreadExecutor();
        try{
            var read=executor.submit(()->{
                try{return store.jobInput(job).getString("input");}
                catch(java.util.concurrent.CancellationException cancelled){return "cancelled";}
            });
            long deadline=android.os.SystemClock.elapsedRealtime()+3000;
            while(!read.isDone() && next.outcome.getNumberOfDependents()==0
                    && android.os.SystemClock.elapsedRealtime()<deadline)Thread.sleep(5);
            test.check(!read.isDone() && next.outcome.getNumberOfDependents()>0,"input is suspended before the next receipt");
            String updated=same?text:"Replacement invitation";
            var duplicate=store.ingest(SOURCE,"notification","Test","Test\n"+updated,store.config().getLong("generation"),next);
            input.accepted(next,test.busReceipt(same?key:key+"-B",same),updated);
            String result=read.get(3,java.util.concurrent.TimeUnit.SECONDS);
            test.check(result.equals(same?text:"cancelled") && owner.current(store)==same,
                    "a parked read resumes only for its original version");
            test.check((duplicate==null)==same && jobs.size()==(same?0:1),
                    "same receipt reuses a single capture and comparison");
            if(!same)jobs.remove();
        }finally{
            input.remove(key,at);
            store.finishGeneration(job);
            executor.shutdownNow();
        }
    }

    private void ordinaryPosts()throws Exception{
        String source="com.example.ordinary",key="ordinary-only";
        configure("sources",new JSONArray().put(SOURCE).put(source));
        var a=input.posted(key,source,++at,false);
        long early=at;
        var first=capture(a,source,"First ordinary delivery");
        String job=store.queueGeneration("nudge","First",first);
        var b=input.posted(key,source,++at,false);
        var second=capture(b,source,"Updated ordinary delivery");
        test.check(input.posted(key,source,early,false)==null,"old post rejected instead of entering without a ticket");
        input.remove(key,early);
        test.check(!first.current(store) && second.current(store) && jobs.isEmpty(),"only the current ordinary version survives");
        test.fails(()->store.jobInput(job),"replacement cancels the old ordinary job");
        store.finishGeneration(job);
        String next=store.queueGeneration("check","Second",second);
        input.remove(key,at);
        test.fails(()->store.jobInput(next),"removal cancels ordinary work even when no comparison was selected");
        store.finishGeneration(next);
        test.check(input.posted(key,source,at,false)==null,"removed ordinary post cannot be replayed");

        var selected=input.posted("regrant",SOURCE,++at);
        var guarded=capture(selected,SOURCE,"Reminder from a revoked source");
        input.accepted(selected,test.busReceipt("regrant",false),"Reminder from a revoked source");
        jobs.remove();
        String delayed=store.queueGeneration("nudge","private",guarded);
        var other=capture(input.posted("unchanged",source,++at,false),source,"Unrelated source remains enabled");
        configure("sources",new JSONArray().put(source));
        configure("sources",new JSONArray().put(source).put(SOURCE));
        test.fails(()->store.jobInput(delayed),"regrant does not revive a prompt queued under the old permission");
        store.finishGeneration(delayed);
        test.check(other.current(store),"source changes preserve unrelated grants");
        var fresh=capture(input.posted("fresh",SOURCE,++at,false),SOURCE,"New notification after grant");
        String allowed=store.queueGeneration("nudge","current",fresh);
        test.check(store.jobInput(allowed).getString("input").equals("current"),"new grant admits fresh notifications");
        configure("nudges",false);
        configure("nudges",true);
        test.fails(()->store.jobInput(allowed),"toggling reminders cannot revive earlier work");
        store.finishGeneration(allowed);
    }

    private void comparisonExit(String plan)throws Exception{
        var switched=input.posted("model-change",SOURCE,++at);
        input.accepted(switched,test.busReceipt("model-change",false),"Comparison with an old model");
        String staleModel=jobs.remove();
        String expected=input.prepare(staleModel).getString("model");
        test.check(!input.input(staleModel,expected+"-changed").has("input") && switched.mayRemind(),
                "comparison model mismatch leaves ordinary work intact");

        var first=input.posted("plan-change",SOURCE,++at);
        var c=capture(first,SOURCE,"Ordinary reminder during plan change");
        input.accepted(first,test.busReceipt("plan-change",false),"Ordinary reminder during plan change");
        String token=jobs.remove();
        String job=store.queueGeneration("nudge","still current",c);
        var second=input.posted("plan-change-in-flight",SOURCE,++at);
        input.accepted(second,test.busReceipt("pending-plan",false),"In flight");
        String running=jobs.remove();
        input.input(running,input.prepare(running).getString("model"));
        store.explicitAction("explicitManage",store.explicit.get(plan,true,false).put("action","forget"),true);
        test.check(!input.prepare(token).has("model"),"last unrelated plan disappeared before comparison");
        input.complete(running,new JSONObject());
        test.check(second.mayRemind() && store.jobInput(job).getString("input").equals("still current"),
                "comparison-only exits leave ordinary work intact at claim and resolve");
        store.finishGeneration(job);

        var elapsed=new java.util.concurrent.atomic.AtomicLong();
        var flow=new InvitationConflicts(store,permission::get,jobs::add,elapsed::get);
        for(boolean failed:List.of(false,true)){
            String key="lifetime-"+failed;
            var ticket=flow.posted(key,SOURCE,++at);
            var owner=capture(ticket,SOURCE,"Long model queue "+key);
            if(failed)flow.rejected(ticket);
            else flow.accepted(ticket,test.busReceipt(key,false),"Long model queue "+key);
            String queued=store.queueGeneration("nudge",key,owner);
            elapsed.addAndGet(121_000);
            flow.read(store.now());
            test.check(jobs.isEmpty() && store.jobInput(queued).getString("input").equals(key),
                    "ordinary work outlives the comparison replay marker");
            flow.remove(key,at);
            test.fails(()->store.jobInput(queued),"actual removal still cancels a long-running reminder");
            store.finishGeneration(queued);
        }
    }

    private void captureRaces(String plan)throws Exception{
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
            var capture=new Proactive.Capture(store,SOURCE,row.getString("id"),ticket);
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
                var claim=new Proactive.Capture(store,SOURCE,saved.getString("id"),newer);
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
            pendingRead(true);
            pendingRead(false);
            ordinaryPosts();
            comparisonExit(plan);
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
            captureRaces(plan);
        }finally{
            input.select("");
            input.read(store.now());
        }
    }
}

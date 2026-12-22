package org.agentos.memory;

import android.os.Bundle;
import java.util.ArrayDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONObject;

/** Deliberately interleave listener posts, bus receipts, model handoffs and observer reads. */
final class NotificationDecisionTests {
    private static final String SOURCE="com.example.chat";
    private final StoreTests test;
    private final MemoryStore store;
    private final ArrayDeque<String> jobs=new ArrayDeque<>();
    private final InvitationConflicts input;
    private final AtomicLong clock=new AtomicLong();
    private final JSONObject invite;
    private final long at;

    NotificationDecisionTests(StoreTests test,MemoryStore store,JSONObject slot)throws Exception{
        this.test=test;
        this.store=store;
        input=new InvitationConflicts(store,()->true,jobs::add,clock::get);
        at=store.now()-60000;
        invite=new JSONObject(slot.toString()).put("intent","invite_self");
    }

    private void post(String key,long when,String version,boolean duplicate,JSONObject result)throws Exception{
        var ticket=input.posted(key,SOURCE,when);
        input.accepted(ticket,test.busReceipt(version,duplicate),version);
        String token=jobs.remove();
        String model=input.prepare(token).getString("model");
        input.input(token,model).getString("input");
        input.complete(token,new JSONObject().put("selection",result));
    }

    private JSONObject read()throws Exception{return input.read(store.now());}

    private void forgottenReceipts() throws Exception {
        String invitation = "周五晚上一起在北门打网球吧";
        post("forget-post",at,invitation,false,invite);
        JSONObject original = read().getJSONArray("conflicts").getJSONObject(0);
        var pending = input.posted("forget-pending",SOURCE,at);
        input.accepted(pending,test.busReceipt("pending",false),invitation);
        String token=jobs.remove();
        input.accepted(input.posted("multi-pending",SOURCE,at),test.busReceipt("multi",false),"提醒\n"+invitation);
        String multi=jobs.remove();
        input.forget(ForgetPolicy.key(invitation));
        test.check(input.prepare(multi).length()==0,"forget withdraws an already-queued multiline notification");
        test.check(input.prepare(token).length()==0,"forget cancels queued notification inference");
        input.complete(token,new JSONObject().put("selection",invite));
        test.check(!InvitationConflicts.resolve(read(),original).has("conflict")
                && read().getJSONArray("conflicts").length()==0,"forget withdraws decisions and rejects late classification");
        JSONObject memory=store.explicitAction("explicitSave",new JSONObject().put("operationId","forget-repost")
                .put("text",invitation).put("allowUse",true),true);
        store.explicitAction("explicitManage",memory.put("action","forget"),true);
        input.accepted(input.posted("replay",SOURCE,at+1),test.busReceipt("replay",false),invitation+"。");
        test.check(jobs.isEmpty(),"new notification key cannot reintroduce a forgotten invitation");
        input.accepted(input.posted("other-key",SOURCE,at+2),test.busReceipt("again",false),
                "日程提示\n"+invitation+"\n有变动再告诉我");
        test.check(jobs.isEmpty(),"forgotten invitation inside a multiline notice never reaches the model");
        input.disconnect();
        read();
    }

    private void receiptDeadline()throws Exception{
        post("timeout",at,"A",false,invite);
        JSONObject first=read().getJSONArray("conflicts").getJSONObject(0);
        var missing=input.posted("timeout",SOURCE,at+1);
        test.check(read().getJSONArray("conflicts").length()==0,"missing receipt hides old match");
        long cursor=store.decisions.changes(0).getLong("cursor");
        clock.set(missing.deadline);
        missing.run(); // execute the actual timer callback without a 12 s sleep
        test.check(read().getJSONArray("decisions").length()==0,"timeout retires the reservation and previous evidence");
        JSONObject lost=store.decisions.changes(cursor).getJSONArray("items").getJSONObject(0);
        test.check("withdrawn".equals(lost.getString("state")) && first.getString("decisionId").equals(lost.getString("decisionId")),
                "a subscriber can withdraw the old card after timeout");
        input.accepted(missing,test.busReceipt("B",false),"late receipt");
        test.check(jobs.isEmpty() && read().getJSONArray("conflicts").length()==0,"late callback cannot dispatch or restore");

        var overdue=input.posted("timeout",SOURCE,at+2);
        clock.set(overdue.deadline+1);
        input.accepted(overdue,test.busReceipt("C",false),"late before timer ran");
        test.check(jobs.isEmpty(),"elapsed deadline also applies before timer delivery");

        var old=input.posted("timeout",SOURCE,at+3);
        clock.incrementAndGet();
        var current=input.posted("timeout",SOURCE,at+4);
        clock.set(old.deadline);
        old.run();
        input.accepted(old,test.busReceipt("D",false),"stale receipt");
        input.accepted(current,test.busReceipt("E",false),"current invitation");
        test.check(jobs.size()==1 && input.input(jobs.remove(),store.organizeModel()).getString("input").contains("current invitation"),
                "a superseded timer and late receipt leave the new ticket alone");
        input.remove("timeout",at+4);
    }

    private void blockedProvider()throws Exception{
        CountDownLatch running=new CountDownLatch(1), release=new CountDownLatch(1);
        try{
            try{
                EventSourceClient.await(()->{running.countDown();release.await();return Bundle.EMPTY;},500);
                throw new AssertionError("blocked provider should time out");
            }catch(TimeoutException expected){
                test.check(running.await(1,TimeUnit.SECONDS),"provider call started");
            }
            test.check(EventSourceClient.await(()->Bundle.EMPTY,1000)==Bundle.EMPTY,
                    "next publication can finish while the first Binder call is blocked");
        }finally{release.countDown();}
    }

    void run()throws Exception{
        store.prefs.edit().putString("invitationSource",SOURCE).apply();
        try{
            forgottenReceipts();
            receiptDeadline();
            blockedProvider();
            post("key",at,"A",false,invite);
            JSONObject first=read().getJSONArray("conflicts").getJSONObject(0);
            long before=store.decisions.changes(0).getLong("cursor");

            var repost=input.posted("key",SOURCE,at+1);
            test.check(read().getJSONArray("conflicts").length()==0,"snapshot hides the unverified version");
            JSONObject gap=store.decisions.changes(before);
            test.check(gap.getJSONArray("items").getJSONObject(0).getString("state").equals("pending"),
                    "a snapshot taken during a repost and its cursor agree");
            input.accepted(repost,test.busReceipt("A",true),"A");
            test.check(InvitationConflicts.resolve(read(),first).has("conflict") && jobs.isEmpty(),
                    "unchanged receipt restores the same handle without inference");
            JSONObject resumed=store.decisions.changes(gap.getLong("cursor"));
            JSONObject item=resumed.getJSONArray("items").getJSONObject(0);
            test.check(item.getString("state").equals("active") && item.getString("decisionId").equals(first.getString("decisionId"))
                    && item.getLong("decisionRevision")==first.getLong("decisionRevision"),
                    "a new subscriber sees restoration without a second card");
            read();
            test.check(store.decisions.changes(resumed.getLong("cursor")).getJSONArray("items").length()==0,
                    "reading a visible version does not notify again");

            post("key",at+2,"B",false,new JSONObject().put("intent","cancelled"));
            input.remove("key",at+2);
            test.check(input.posted("key",SOURCE,at)==null && input.posted("key",SOURCE,at+2)==null
                    && read().getJSONArray("conflicts").length()==0 && jobs.isEmpty(),
                    "after removal both the old invitation and same-time replay are rejected before dispatch");
            post("key",at+3,"A",true,invite);
            test.check(!InvitationConflicts.resolve(read(),first).has("conflict"),
                    "a genuine later notification can reuse a key without reviving the old reference");

            JSONObject active=read().getJSONArray("conflicts").getJSONObject(0);
            JSONObject unrelated=new JSONObject().put("intent","unrelated");
            for(int i=0;i<31;i++)post("other-"+i,at+4+i,"other",false,unrelated);
            input.accepted(input.posted("key",SOURCE,at+40),test.busReceipt("A",true),"A");
            var rejected=input.posted("failed",SOURCE,at+41);
            test.check(InvitationConflicts.resolve(read(),active).has("conflict"),"reservations do not evict active matches");
            input.rejected(rejected);
            test.check(InvitationConflicts.resolve(read(),active).has("conflict"),"rejected receipt preserves unrelated match");
            post("new",at+42,"new",false,invite);
            JSONObject after=read();
            test.check(after.getJSONArray("decisions").length()==32 && after.getJSONArray("conflicts").length()==2
                    && InvitationConflicts.resolve(after,active).has("conflict"),
                    "successful admission reclaims an unrelated decision, keeping both valid invitations");
        }finally{
            input.select("");
            read();
        }
    }
}

package org.agentos.memory;

import java.util.ArrayDeque;
import org.json.JSONObject;

/** Deliberately interleave listener posts, bus receipts, model handoffs and observer reads. */
final class NotificationDecisionTests {
    private static final String SOURCE="com.example.chat";
    private final StoreTests test;
    private final MemoryStore store;
    private final ArrayDeque<String> jobs=new ArrayDeque<>();
    private final InvitationConflicts input;
    private final JSONObject invite;
    private final long at;

    NotificationDecisionTests(StoreTests test,MemoryStore store,JSONObject slot)throws Exception{
        this.test=test;
        this.store=store;
        input=new InvitationConflicts(store,()->true,jobs::add);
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

    void run()throws Exception{
        store.prefs.edit().putString("invitationSource",SOURCE).apply();
        try{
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

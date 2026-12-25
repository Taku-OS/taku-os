package org.agentos.memory;

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONArray;
import org.json.JSONObject;
import static org.agentos.memory.InvitationConflicts.Route;

/** Real store, versioned admissions, ordinary message classifier and card projection. */
final class ConflictCardTests {
    private static final String SOURCE="com.example.chat", KEY="card-invitation";
    private final StoreTests test;
    private final MemoryStore store;
    private final AtomicBoolean permission=new AtomicBoolean(true);
    private final ArrayDeque<String> jobs=new ArrayDeque<>();
    private final InvitationConflicts input;
    private final ConflictCards cards;
    private final String day=java.time.LocalDate.now().plusDays(1).toString();
    private long at;

    ConflictCardTests(StoreTests test,MemoryStore store){
        this.test=test;
        this.store=store;
        at=store.now()-30_000;
        input=new InvitationConflicts(store,permission::get,jobs::add);
        cards=new ConflictCards(store,input);
    }

    private JSONObject slot(String start,String end)throws Exception{
        return new JSONObject().put("start",day+"T"+start).put("end",day+"T"+end)
                .put("zone",java.time.ZoneId.systemDefault().getId());
    }

    private String remember(String name,String start,String end)throws Exception{
        return store.explicitAction("remember",new JSONObject().put("thread","cards").put("turn",name)
                .put("speaker","user").put("text","记住"+name).put("quote",name).put("allowUse",true)
                .put("schedule",slot(start,end)),false).getString("id");
    }

    private InvitationConflicts.Ticket post(String key,String version,String text,JSONObject time)throws Exception{
        var ticket=input.posted(key,SOURCE,++at);
        input.accepted(ticket,test.busReceipt(version,false),text);
        String token=jobs.remove();
        input.input(token,input.prepare(token).getString("model"));
        test.check(ticket.outcome.getNow(null)==Route.MESSAGE,"the comparison does not stall the model queue");
        input.complete(token,time==null?new JSONObject():new JSONObject().put("selection",time.put("intent","invite_self")));
        return ticket;
    }

    private JSONArray visible()throws Exception{return cards.snapshot().getJSONArray("cards");}
    private JSONObject current()throws Exception{return input.read(store.now()).getJSONArray("conflicts").getJSONObject(0);}
    private JSONObject request(JSONObject ref,String name)throws Exception{
        return new JSONObject().put("action",name).put("decisionId",ref.getString("decisionId"))
                .put("decisionRevision",ref.getLong("decisionRevision"));
    }
    private void configure(String name,Object value)throws Exception{store.configure(new JSONObject().put(name,value));}

    private void routes()throws Exception{
        String source="org.agentos.memorytests";
        JSONObject r=store.ingest(source,"chat","同事","明天中午 12:30 已经确定参加公司周年午宴，在小楼见。",store.config().getLong("generation"));
        JSONObject node=test.node("new:lunch","event","公司周年午宴","明天中午 12:30 确定参加公司午宴",
                day.substring(5)+" 12:30",r).put("attend",true);
        store.applyGraph(new JSONArray().put(node),List.of(r),store.now(),store.derivedGen());
        store.saveProfile(store.now()-50,new JSONObject().put("me",new JSONArray()).put("people",new JSONArray()));
        String lunch="明天中午12:00到13:00一起去吃烤鱼吗？";
        var message=post(KEY,"lunch",lunch,slot("12:00","13:00"));
        JSONObject legacy=Proactive.message(store,"小雨",lunch,store.now(),false);
        test.check(legacy.optBoolean("conflict") && visible().length()==0 && message.mayRemind(),
                "an unrelated approved plan cannot swallow the ordinary reminder");
        String changed=remember("明天午间新增的会面","12:15","12:45");
        test.check(!message.mayRemind(),"a new concrete overlap stops an ordinary reminder still in flight");
        store.explicitAction("explicitManage",store.explicit.get(changed,true,false).put("action","forget"),true);
        String evening="明晚19:30到20:30一起去看电影吗？";
        var clash=post(KEY,"evening",evening,slot("19:30","20:30"));
        legacy=Proactive.message(store,"小雨",evening,store.now(),false);
        test.check(legacy.optBoolean("wake") && !legacy.optBoolean("conflict") && !message.mayRemind()
                && !clash.mayRemind() && visible().length()==1,
                "structured match owns only this version even when the legacy heuristic misses it");
        var bad=post(KEY,"unavailable","No result",null);
        test.check(bad.mayRemind() && visible().length()==0,"unavailable classification yields to ordinary reminders");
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
            String text="明天中午12:00到13:00一起去吃烤鱼吗？", body="小雨\n"+text;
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
                String msg=clash?"明晚19:30到20:30一起去打羽毛球吗？":"明天中午12:00到13:00一起吃饺子吗？";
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
                test.check(claim.current(store)!=clash
                        && visible().length()==(clash?1:0),"single owner for either result");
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

    private void ignoredAcrossPlanGap()throws Exception{
        String key="ignore-gap",version="same-gap",text="An invitation that stays posted";
        String plan=remember("周末聚会","19:00","20:00");
        post(key,version,text,slot("19:15","19:45"));
        String card=visible().getJSONObject(0).getString("id");
        var handle=current();
        cards.action(request(handle,"ignore"));
        store.explicitAction("explicitManage",new JSONObject().put("id",plan).put("revision",1)
                .put("action","use").put("allowUse",false),true);
        test.check(!ScheduleMemory.hasActive(store),"the last usable plan was removed");
        input.accepted(input.posted(key,SOURCE,++at),test.busReceipt(version,true),text);
        test.check(visible().length()==0 && jobs.isEmpty(),"same-version repost while no plan is available");
        test.check(card.equals(cards.snapshot().getJSONArray("retained").getString(0)),
                "Home must retain placement and dismissal while the version is still posted");
        String replacement=remember("家庭聚餐","19:00","20:00");
        input.accepted(input.posted(key,SOURCE,++at),test.busReceipt(version,true),text);
        String token=jobs.remove();
        input.input(token,input.prepare(token).getString("model"));
        input.complete(token,new JSONObject().put("selection",slot("19:15","19:45").put("intent","invite_self")));
        test.check(visible().length()==0 && cards.action(request(current(),"detail")).getString("state").equals("unavailable"),
                "a plan gap cannot revive an ignored version");
        post(key,"updated-gap","Updated invitation",slot("19:20","19:50"));
        test.check(visible().length()==1 && !card.equals(visible().getJSONObject(0).getString("id")),
                "ignore applies to the original version only");
        input.remove(key,at);
        for(String id:List.of(plan,replacement))
            store.explicitAction("explicitManage",store.explicit.get(id,true,false).put("action","forget"),true);
    }

    private void dst()throws Exception{
        var zone=java.time.ZoneId.of("America/Los_Angeles");
        var utc=ScheduleMemory.Slot.parse(new JSONObject().put("start","2027-11-07T08:45")
                .put("end","2027-11-07T09:15").put("zone","UTC"));
        String label=ConflictPresentation.range(store.context,utc,zone);
        test.check(label.contains("01:45 UTC-07:00") && label.contains("01:15 UTC-08:00"),"DST fold labels both offsets");
        var spring=ScheduleMemory.Slot.parse(new JSONObject().put("start","2027-03-14T01:30")
                .put("end","2027-03-14T03:30").put("zone",zone.getId()));
        test.check(ConflictPresentation.range(store.context,spring,zone).contains("UTC-08:00")
                && ConflictPresentation.range(store.context,spring,zone).contains("UTC-07:00"),"spring shift also shows both offsets");
        var london=java.time.ZoneId.of("Europe/London");
        var autumn=ScheduleMemory.Slot.parse(new JSONObject().put("start","2027-10-31T00:45")
                .put("end","2027-10-31T01:15").put("zone","UTC"));
        String fold=ConflictPresentation.range(store.context,autumn,london);
        test.check(fold.contains("01:45 UTC+01:00") && fold.contains("01:15 UTC+00:00"),
                "the clock change back to zero offset has an unambiguous UTC label");
        var boundary=ScheduleMemory.Slot.parse(new JSONObject().put("start","2027-12-31T23:45")
                .put("end","2028-01-01T00:15").put("zone","UTC"));
        String range=ConflictPresentation.range(store.context,boundary,boundary.zone());
        test.check(range.contains("2027") && range.contains("2028"),"both years appear across New Year");
    }

    private void requestRaces()throws Exception{
        var callbacks=new java.util.concurrent.LinkedBlockingQueue<Runnable>();
        var ready=new java.util.concurrent.CountDownLatch(1);
        var release=new java.util.concurrent.CountDownLatch(1);
        var shown=new java.util.ArrayList<String>();
        java.util.function.Consumer<Exception> fail=error->{throw new AssertionError(error);};
        try(var requests=new ConflictRequests(callbacks::add)){
            requests.submit(true,()->{ready.countDown();release.await();return "slow";},shown::add,fail);
            test.check(ready.await(2,java.util.concurrent.TimeUnit.SECONDS),"slow refresh entered worker");
            requests.submit(false,()->"correction",shown::add,fail);
            release.countDown();
            for(int i=0;i<2;i++)callbacks.poll(2,java.util.concurrent.TimeUnit.SECONDS).run();
            test.check(shown.equals(List.of("correction")),"old refresh cannot replace the correction");
            requests.submit(true,()->"closed",shown::add,fail);
            var delayed=callbacks.poll(2,java.util.concurrent.TimeUnit.SECONDS);
            requests.pause();
            delayed.run();
            test.check(shown.size()==1,"no UI callback after closing");
        }finally{release.countDown();}
    }

    private void largeGroups()throws Exception{
        var match=store.decisions.notifications().get(0).match();
        var members=new java.util.ArrayList<ConflictCards.Item>();
        for(int i=0;i<4000;i++)members.add(new ConflictCards.Item("decision-"+i,1,match));
        var payload=new JSONArray();
        for(int i=0;i<32;i++){
            var group=new ConflictCards.Group("memory.invite.group-"+i,members);
            var card=ConflictPresentation.card(store.context,group,java.util.UUID.randomUUID().toString());
            var state=card.getJSONObject("ui").getJSONObject("state");
            test.check(state.getInt("decisionCount")==4000 && state.getJSONArray("decisions").length()==1
                    && card.toString().length()<=8192,"bounded group with 4000 overlapping schedules");
            payload.put(card);
        }
        test.check(payload.length()==32 && payload.toString().length()<262144,"all 32 invitations fit together");
    }

    void run()throws Exception{
        requestRaces();
        String body="明天晚上七点至八点参加内部评审";
        String plan=remember(body,"19:00","20:00");
        store.prefs.edit().putString("invitationSource",SOURCE).apply();
        try{
            dst();
            var off=post(KEY,"off","Private invitation",slot("19:30","20:30"));
            test.check(!cards.enabled() && visible().length()==0 && off.mayRemind()
                    && cards.action(request(current(),"detail")).getString("state").equals("unavailable"),
                    "source consent alone does not expose a card");
            configure("invitationCards",true);
            test.check(visible().length()==0,"enabling applies only to new notifications");
            var legacy=input.posted(KEY,SOURCE,++at,true,false);
            input.accepted(legacy,test.busReceipt("legacy-home",false),"Older Home");
            var token=jobs.remove();
            input.input(token,input.prepare(token).getString("model"));
            input.complete(token,new JSONObject().put("selection",slot("19:30","20:30").put("intent","invite_self")));
            test.check(legacy.mayRemind() && visible().length()==0 && current().has("decisionId"),
                    "a Home without live support keeps comparison and ordinary reminder eligibility");
            routes();
            captureRaces();
            post(KEY,"A","Private invitation A",slot("19:30","20:30"));
            JSONObject first=current(),card=visible().getJSONObject(0);
            largeGroups();
            String id=card.getString("id");
            test.check(card.getString("summary").contains(java.time.ZoneId.systemDefault().getId()),
                    "the summary used by Ask Taku names the invitation time zone");
            test.check(!card.toString().contains(body) && !card.toString().contains("Private invitation")
                    && !card.toString().contains(plan) && card.getLong("expiresAt")==first.getLong("expiresAt"),
                    "Home sees only times and opaque references");
            for(String page:List.of("detail","draft")){
                JSONObject intent=card.getJSONObject("actions").getJSONObject(page).getJSONObject("intent");
                test.check(intent.getString("type").equals("open-app") && intent.getString("uri").equals(
                        "taku-memory://conflict/"+first.getString("decisionId")+"/"+first.getLong("decisionRevision")+"/"+page),
                        "Home actions can open only a versioned read-only destination");
            }
            var pending=input.posted(KEY,SOURCE,++at);
            test.check(visible().length()==0 && cards.snapshot().getJSONArray("retained").getString(0).equals(id)
                    && cards.action(request(first,"detail")).getString("state").equals("unavailable"),
                    "pending hides the card without destroying its pin identity");
            input.accepted(pending,test.busReceipt("A",true),"Private invitation A");
            test.check(visible().getJSONObject(0).toString().equals(card.toString()) && jobs.isEmpty(),
                    "identical repost restores a stable card without model work");
            JSONObject detail=cards.action(request(first,"detail"));
            test.check(detail.getJSONObject("memory").getString("body").equals(body)
                    && detail.getInt("overlapMinutes")==30,"authorized citation and overlap");
            String draft=cards.action(request(first,"draft")).getString("draft");
            test.check(draft.contains("19:30") && !draft.contains("评审"),"draft does not disclose private plan");
            cards.action(request(first,"ignore"));
            configure("retentionDays",7);
            configure("invitationCards",false);
            configure("invitationCards",true);
            input.accepted(input.posted(KEY,SOURCE,++at),test.busReceipt("A",true),"Private invitation A");
            test.check(visible().length()==0 && current().getLong("decisionRevision")==first.getLong("decisionRevision")
                    && cards.action(request(first,"draft")).getString("state").equals("unavailable"),
                    "ignore survives retention, settings and a duplicate receipt");
            post(KEY,"B","Private invitation B",slot("18:30","20:30"));
            var second=current();
            test.check(visible().length()==1 && !id.equals(visible().getJSONObject(0).getString("id"))
                    && cards.action(request(first,"correct")).getString("state").equals("unavailable"),
                    "new version is eligible, previous edits unavailable");
            String other=remember("明天晚间设计讨论","19:45","20:15");
            var multi=cards.action(request(second,"detail"));
            var items=multi.getJSONArray("matches");
            test.check(visible().length()==1 && items.length()==2 && multi.getLong("overlapMinutes")==75,
                    "one card and union of overlapping intervals");
            var target=items.getJSONObject(1);
            var version=visible().getJSONObject(0).getJSONObject("ui").getJSONObject("state").getString("groupRevision");
            var expected=new JSONArray();
            for(int i=0;i<items.length();i++){
                var ref=items.getJSONObject(i);
                expected.put(ref.getString("decisionId")+"/"+ref.getLong("decisionRevision"));
            }
            test.check(version.equals(visible().getJSONObject(0).getJSONObject("ui").getJSONObject("state").getString("groupRevision")),
                    "identical snapshot keeps its citation version");
            var move=request(target,"correct").put("text","讨论提前").put("schedule",slot("18:55","19:35"));
            cards.action(move);
            test.check(!version.equals(visible().getJSONObject(0).getJSONObject("ui").getJSONObject("state").getString("groupRevision"))
                    && cards.action(request(second,"draft").put("expectedMatches",expected)).getString("state").equals("unavailable"),
                    "secondary change invalidates the full displayed set");
            var reordered=cards.action(request(second,"detail"));
            test.check(reordered.getInt("overlapMinutes")==65
                    && reordered.getJSONArray("matches").getJSONObject(0).getJSONObject("memory").getString("id").equals(other),
                    "rescheduling an existing decision changes its order without losing the first minutes");
            target=reordered.getJSONArray("matches").getJSONObject(0);
            var edit=request(target,"correct").put("text","讨论改为九点").put("schedule",slot("21:00","21:30"));
            cards.action(edit);
            test.check(cards.action(request(second,"detail")).getJSONArray("matches").length()==1
                    && store.explicit.get(other,false,false).getInt("revision")==3 && store.explicit.get(plan,false,false).getInt("revision")==1,
                    "a secondary correction updates only its own plan");
            store.explicitAction("explicitManage",store.explicit.get(other,true,false).put("action","forget"),true);
            post(KEY,"C","Private invitation C",slot("19:30","20:30"));
            second=current();
            var same=request(second,"correct").put("text",body).put("schedule",slot("19:00","20:00"));
            test.check(cards.action(same).getString("state").equals("unchanged"),"unchanged saves keep the revision");
            var correction=request(second,"correct").put("text","改为七点至七点半评审").put("schedule",slot("19:30","19:00"));
            test.fails(()->cards.action(correction),"inverted interval rejected before writing text");
            test.check(store.explicit.get(plan,false,true).getString("body").equals(body),"invalid correction preserved both fields");
            JSONObject saved=cards.action(correction.put("schedule",slot("19:00","19:30"))).getJSONObject("memory");
            test.check(visible().length()==0 && saved.getInt("revision")==2 && saved.getBoolean("allowUse")
                    && cards.action(request(second,"detail")).getString("state").equals("unavailable"),
                    "adjacent intervals retire card and citation together");
            post(KEY,"D","Invite D",slot("19:15","19:45"));
            post("other-key","E","Invite E",slot("19:10","20:00"));
            test.check(visible().length()==2,"different invitations remain independent");
            var old=current();
            permission.set(false);
            test.check(visible().length()==0 && cards.action(request(old,"draft")).getString("state").equals("unavailable"),
                    "loss of access invalidates all cards without waiting for individual retractions");
            permission.set(true);
            test.check(visible().length()==0,"restoring access alone cannot revive previous evidence");
            post(KEY,"F","Invite F",slot("19:15","19:45"));
            var last=current();
            configure("invitationCards",false);
            test.check(visible().length()==0 && input.read(store.now()).getJSONArray("conflicts").length()==1,
                    "disabling cards leaves comparison consent intact");
            configure("invitationCards",true);
            test.check(visible().length()==0,"re-enable never renews delivery rights of previous versions");
            post(KEY,"G","Invite G",slot("19:15","19:45"));
            last=current();
            test.check(visible().length()==1,"new versions use the new presentation grant");
            store.explicitAction("explicitManage",new JSONObject().put("id",plan).put("revision",2)
                    .put("action","use").put("allowUse",false),true);
            test.check(visible().length()==0 && cards.action(request(last,"correct")).getString("state").equals("unavailable"),
                    "revoking one plan withdraws the card, quote and edit together");
            input.remove(KEY,at);
            ignoredAcrossPlanGap();
        }finally{
            configure("invitationCards",false);
            configure("retentionDays",0);
            input.select("");
            input.read(store.now());
            store.explicitAction("explicitManage",store.explicit.get(plan,true,false).put("action","forget"),true);
        }
    }
}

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
            var card=ConflictPresentation.card(store.context,new FeedCards.Design(true,1),group,java.util.UUID.randomUUID().toString());
            var state=card.getJSONObject("ui").getJSONObject("params").getJSONObject("state");
            test.check(state.getInt("decisionCount")==4000 && state.getJSONArray("decisions").length()==1
                    && card.toString().length()<=8192,"bounded group with 4000 overlapping schedules");
            payload.put(card);
        }
        test.check(payload.length()==32 && payload.toString().length()<262144,"all 32 invitations fit together");
    }

    private void personalDecisions()throws Exception{
        String pkg="android"; // Installed and visible to the fixture on every AVD.
        var policy=store.personal;
        var prefs=store.prefs;
        prefs.edit().putString("invitationSource",pkg).putBoolean("invitationCards",true)
                .putString("personalPreset","home").putString("personalRoute","current").putInt("personalLimit",80).commit();
        try{
            for(String ordinary:List.of("收到，谢谢","快递已于12:30送达","Your order shipped at 7pm",
                    "Are you available tomorrow?","No changes today","优惠券将在明天八点过期",
                    "外卖预计18:35送达，方便签收吗？","Forwarded: Meet at 8 pm tonight?",
                    "明晚19:30到20:30一起排练的计划取消了","Our 7pm dinner is cancelled.",
                    "今晚七点一起吃饭的计划，临时取消了。","今晚七点一起吃饭吧，算了取消吧。",
                    "Please attend the 7pm workshop, now cancelled.",
                    "The 6pm to 7pm dinner has been cancelled.",
                    "Dinner at 7pm, cancelled because of rain.",
                    "今晚七点聚餐不办了，别来了。",
                    "取消通知：明天09:00到10:00培训取消，无需参加。",
                    "Free shipping today from 9am to 10am","Can you email the report by 8pm?")){
                test.check(!PersonalDecisions.candidate(ordinary),"skip routine or untimed: "+ordinary);
            }
            for(String invite:List.of("明晚七点半一起打球吗？","明天七点来吗","周五19:30请到会议室","下周三上午１０：３０有空吗","Join at noon tomorrow",
                    "Tomorrow from 7pm to 8pm","Dinner at seven tomorrow?","周五19:00–20:00",
                    "今晚七点零五门口等你，一块走吧。","明天十二点十分楼下碰个头吧","明天中午12:25，一块儿去试菜吧。",
                    "Saturday at half past three in the afternoon, want to go skating with me?",
                    "Meet at quarter to nine tonight","周五上午十點半碰個面吧","今晚七点咱俩搭个伴去看球",
                    "原定的会取消了，改到明天10点碰头吧","Dinner cancelled. Meet at 7pm for coffee?",
                    "明晚七点见面聊发票吧","Can we meet at noon to discuss the deadline?",
                    "下午的会议取消了，晚上七点方便吗？","明天七点一起吃饭，别取消了",
                    "今晚七点一起吃饭吧，之前那场会议取消了。",
                    "今晚七点一起吃饭吧，我的乐队排练取消了。",
                    "Can we meet at 7pm now that my 6pm call was cancelled?",
                    "Please attend the workshop at 7pm","Please attend at half past three",
                    "今晚七点一起吃饭吧，因为之前的安排取消了。","今晚七点方便吗，原来的会议取消了。",
                    "Please attend at 8pm, the 6pm session was cancelled.",
                    "My 6pm call was cancelled, can we meet at 7pm?",
                    "Tonight's 8pm dinner is not cancelled. Are you coming?",
                    "Forwarded: they cancelled. Want to meet tomorrow at 8pm?")){
                test.check(PersonalDecisions.candidate(invite),"keep possible invitation: "+invite);
            }
            var routine=input.posted(KEY,pkg,++at,true,true,true);
            input.accepted(routine,test.busReceipt("ordinary",false),"Thanks for the update");
            test.check(jobs.isEmpty() && routine.claimMessage(()->{}) && !prefs.contains("personalCalls."+policy.today()),
                    "local skip preserves ordinary delivery and consumes no quota");
            input.remove(KEY,at);
            String invite="Dinner tomorrow at 19:30?";
            var late=input.posted(KEY,pkg,++at,true,true,false);
            prefs.edit().putString("personalPreset","off").apply();
            input.invalidateComparison();
            input.accepted(late,test.busReceipt("before-off",false),invite);
            prefs.edit().putString("personalPreset","home").apply();
            var unchanged=input.posted(KEY,pkg,++at,true,true,false);
            input.accepted(unchanged,test.busReceipt("before-off",true),invite);
            test.check(jobs.isEmpty() && unchanged.outcome.getNow(null)==Route.STALE
                    && !prefs.contains("personalCalls."+policy.today()),
                    "a late receipt without ordinary capture retires the old post before any claim");
            var changed=input.posted(KEY,pkg,++at,true,true,false);
            input.accepted(changed,test.busReceipt("after-off",false),"Dinner tomorrow at 20:30?");
            test.check(jobs.size()==1 && input.prepare(jobs.remove()).has("model"),
                    "a new version of the same post is eligible");
            input.remove(KEY,at);
            late=input.posted(KEY,pkg,++at,true,true,false);
            input.invalidateComparison();
            input.remove(KEY,at);
            input.accepted(late,test.busReceipt("removed",false),invite);
            var reused=input.posted(KEY,pkg,++at,true,true,false);
            input.accepted(reused,test.busReceipt("removed",true),invite);
            test.check(jobs.size()==1 && input.prepare(jobs.remove()).has("model"),
                    "a removed post cannot retire a new lifetime on the same key");
            input.remove(KEY,at);
            for(int i=0;i<33;i++){
                var ticket=input.posted("cache-"+i,pkg,++at);
                input.accepted(ticket,test.busReceipt("same-"+i,false),"Synthetic invitation tomorrow at 19:30? "+i);
                String token=jobs.remove();
                var route=input.prepare(token);
                test.check(input.input(token,route.getString("model"),route.getString("routeVersion")).has("input"),
                        "each distinct post is charged once");
                input.complete(token,new JSONObject().put("selection",new JSONObject().put("intent","unrelated")));
            }
            var repeat=input.posted("cache-0",pkg,++at);
            input.accepted(repeat,test.busReceipt("same-0",true),"Synthetic invitation tomorrow at 19:30? 0");
            test.check(jobs.isEmpty() && repeat.outcome.getNow(null)==Route.STALE,
                    "evicting comparison evidence does not permit a second model call");
            input.invalidateComparison();
            input.filtered("cache-0",++at);
            repeat=input.posted("cache-0",pkg,++at);
            input.accepted(repeat,test.busReceipt("same-0",true),"Synthetic invitation tomorrow at 19:30? 0");
            test.check(jobs.isEmpty(),"an off-period repost does not release the retired version");
            input.remove("cache-0",at);
            for(int i=1;i<33;i++)input.remove("cache-"+i,at);

            for(boolean home:new boolean[]{false,true}){
                var ticket=input.posted(KEY,pkg,++at,true,home,true);
                input.accepted(ticket,test.busReceipt("personal-"+home,false),"Synthetic invitation tomorrow at 19:30?");
                String token=jobs.remove();
                String model=input.prepare(token).getString("model");
                input.input(token,model,"current");
                input.complete(token,new JSONObject().put("selection",slot("19:30","20:30").put("intent","invite_self")));
                if(home){
                    cards.action(request(current(),"ignore"));
                    test.check(!ticket.mayRemind() && !ticket.claimMessage(()->{}) && visible().length()==0,
                            "ignore before first Home read suppresses both deliveries");
                }else{
                    test.check(ticket.mayRemind() && ticket.claimMessage(()->{}),
                            "Home without live cards keeps ordinary delivery under a personal preset");
                }
                input.remove(KEY,at);
            }
            var pending=input.posted(KEY,pkg,++at,true,true,true);
            input.invalidateComparison();
            test.check(pending.outcome.getNow(null)==Route.MESSAGE && pending.mayRemind(),
                    "a pending independently authorized capture survives comparison withdrawal");
            input.remove(KEY,at);
            var live=input.posted(KEY,pkg,++at,true,true,false);
            input.accepted(live,test.busReceipt("casual",false),"明天晚上七点半一块看球吧");
            String job=jobs.remove();
            input.input(job,input.prepare(job).getString("model"),"current");
            input.complete(job,new JSONObject().put("selection",slot("19:30","").put("end","").put("intent","invite_start")));
            var original=current();
            int calls=prefs.getInt("personalCalls."+policy.today(),0);
            var cancelled=input.posted(KEY,pkg,++at,true,true,false);
            input.accepted(cancelled,test.busReceipt("cancelled",false),"明天晚上七点半一起看球的安排取消了");
            test.check(jobs.isEmpty() && visible().length()==0
                    && prefs.getInt("personalCalls."+policy.today(),0)==calls
                    && cards.action(request(original,"detail")).getString("state").equals("unavailable"),
                    "a skipped cancellation clears old evidence without a second claim");
            input.remove(KEY,at);
            for(String hhmm:List.of("19:00","19:30","20:00","18:59")){
                var selection=slot(hhmm,"").put("end","").put("intent","invite_start");
                var point=InvitationConflicts.Invitation.fromStart("i",1,at,selection);
                boolean hit=hhmm.startsWith("19:");
                var plans=ScheduleMemory.active(store,store.now());
                test.check(!InvitationConflicts.evaluate(point,plans,store.now()).isEmpty()==hit &&
                        !ScheduleMemory.forEvent(store,point,store.now()).isEmpty()==hit,"point boundary "+hhmm);
                test.check(ScheduleMemory.forEvent(store,point,point.expiresAt()).isEmpty(),"point expiry "+hhmm);
                test.fails(()->InvitationConflicts.Invitation.parse(InvitationConflicts.Origin.LIVE_MODE,
                        "i",1,at,Long.MAX_VALUE,selection),"session adapters still need an interval");
            }
            var unmatched=input.posted(KEY,pkg,++at,true,true,false);
            input.accepted(unmatched,test.busReceipt("unmatched-start",false),"Dinner tomorrow at 21:30?");
            String token=jobs.remove();
            var point=slot("21:30","").put("end","").put("intent","invite_start");
            long expiry=InvitationConflicts.Invitation.fromStart("i",1,at,point).expiresAt();
            input.input(token,input.prepare(token).getString("model"),"current");
            input.complete(token,new JSONObject().put("selection",point));
            var snapshot=input.read(store.now()+121_000);
            test.check(snapshot.getJSONArray("conflicts").length()==0 && store.decisions.nextExpiry()==expiry
                    && snapshot.getJSONArray("decisions").getJSONObject(0).getString("state").equals("ambiguous"),
                    "an unmatched start schedules its own wake after the input timeout");
            snapshot=input.read(store.decisions.nextExpiry());
            test.check(snapshot.getJSONArray("decisions").getJSONObject(0).getString("state").equals("expired")
                    && store.decisions.nextExpiry()==Long.MAX_VALUE,
                    "without another post the wake expires the point and does not reschedule it");
            input.remove(KEY,at);
            test.fails(()->InvitationConflicts.Invitation.fromStart("i",1,at,new JSONObject()
                    .put("start","2027-11-07T01:30").put("end","").put("zone","America/Los_Angeles")),"ambiguous point");
            String today=policy.today(),next=java.time.LocalDate.parse(today).plusDays(1).toString();
            prefs.edit().putInt("personalLimit",prefs.getInt("personalCalls."+today,0)+1).commit();
            test.check(policy.reserve(today).isEmpty() && policy.reserve(next).isEmpty()
                    && policy.reserve(today).equals("quota"),"day A, B, A cannot replenish A");
            policy.usage(today,new JSONObject().put("tokens",17));
            test.check(prefs.getLong("personalTokens."+today,0)==17 && prefs.getLong("personalTokens."+next,0)==0,
                    "a late usage report belongs to its original charge date");
        }finally{
            input.disconnect();
            var change=prefs.edit().putString("invitationSource",SOURCE).putBoolean("invitationCards",false);
            for(String key:prefs.getAll().keySet())if(key.startsWith("personal"))change.remove(key);
            change.commit();
            input.read(store.now());
        }
    }

    void run()throws Exception{
        requestRaces();
        String body="明天晚上七点至八点参加内部评审";
        String plan=remember(body,"19:00","20:00");
        store.prefs.edit().putString("invitationSource",SOURCE).apply();
        try{
            personalDecisions();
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
            var version=visible().getJSONObject(0).getJSONObject("ui").getJSONObject("params").getJSONObject("state").getString("groupRevision");
            var expected=new JSONArray();
            for(int i=0;i<items.length();i++){
                var ref=items.getJSONObject(i);
                expected.put(ref.getString("decisionId")+"/"+ref.getLong("decisionRevision"));
            }
            test.check(version.equals(visible().getJSONObject(0).getJSONObject("ui").getJSONObject("params").getJSONObject("state").getString("groupRevision")),
                    "identical snapshot keeps its citation version");
            var move=request(target,"correct").put("text","讨论提前").put("schedule",slot("18:55","19:35"));
            cards.action(move);
            test.check(!version.equals(visible().getJSONObject(0).getJSONObject("ui").getJSONObject("params").getJSONObject("state").getString("groupRevision"))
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

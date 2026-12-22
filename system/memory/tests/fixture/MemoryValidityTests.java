package org.agentos.memory;

import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/** Real SQLite, graph revisions, chat capture and the device encoder, with synthetic evidence. */
final class MemoryValidityTests {
    private final StoreTests test;
    private final MemoryStore store;
    private final String source;
    private long generation;

    MemoryValidityTests(StoreTests tests, MemoryStore store, String source) {
        this.test = tests;
        this.store = store;
        this.source = source;
    }

    private JSONObject message(String turn, String body) throws Exception {
        return new JSONObject().put("thread","validity").put("turn",turn).put("speaker","user").put("text",body);
    }

    private JSONObject chat(String turn, String body) throws Exception {
        return store.read(store.chat(message(turn,body)).getString("id"),false);
    }

    private JSONObject node(String id, String name, String status, JSONObject record) throws Exception {
        return new JSONObject().put("id",id).put("type","event").put("title",name)
                .put("summary",record.getString("body")).put("status",status)
                .put("evidence",new JSONArray().put(record.getString("ref")));
    }

    private JSONArray search(String query, String view) throws Exception {
        return store.agentQuery("search",new JSONObject().put("query",query).put("view",view)
                .put("limit",50)).getJSONArray("items");
    }

    private JSONArray cite(String id) throws Exception {
        return store.citation(new JSONObject().put("action","read").put("refs",new JSONArray()
                .put(new JSONObject().put("id",id).put("revision",1)))).getJSONArray("items");
    }

    void run() throws Exception {
        generation=store.configure(new JSONObject().put("takuChats",true)).getLong("generation");
        revisions();
        copies();
        derived();
        ended();
        recentQuotations();
        mixedPageAndHistory();
        copiesAndNewInvitations();
        boardOccurrence();
        multipleSources();
        combinedUpdate();
        supplements();
        sameNameDifferentDays();
        sameDayAndUndated();
    }

    private void revisions() throws Exception {
        String quiet="我选餐厅时一贯喜欢安静的环境，不喜欢现场演出。";
        String dining="今晚外出吃饭，甲店适合轻声聊天，乙店有乐队驻唱，两家同价同距离。帮我选一家。";
        JSONObject old=chat("v1",quiet);
        String oldId=old.getString("id");
        store.applyGraph(new JSONArray().put(node("new:meal","选餐厅","active",old).put("type","preference")),List.of(old),store.now());
        test.check(test.context(store,dining).toString().contains(oldId),"positive automatic recall before retirement");
        test.check(cite(oldId).length()==1,"current citation reads");
        JSONObject newer=chat("v2","我改了主意，我选餐厅时喜欢有现场演出的环境。");
        JSONObject update=node("n0","选餐厅","active",newer).put("type","preference");
        store.applyGraph(new JSONArray().put(update),List.of(newer),store.now());
        store.embedWorker.submit(()->{}).get();
        String current=search("选餐厅","current").toString();
        test.check(!current.contains(oldId)&&current.contains(newer.getString("id")),"prior source excluded even from node links");
        test.check(!test.context(store,dining).toString().contains(oldId),"retired chat not injected");
        test.check(cite(oldId).length()==0,"retired quote no longer actionable");
        test.check(store.ingest(source,"notification","旧消息","旧消息\n"+quiet,generation)==null,
                "reposted old evidence under a different sender cannot override the correction");
        store.saveBoard(store.now(),new JSONObject().put("active",new JSONArray()
                .put(new JSONObject().put("name","旧偏好").put("state",quiet))
                .put(new JSONObject().put("name","周六活动"))).put("done",new JSONArray()));
        String board=store.agentBoardView().toString();
        test.check(!board.contains("旧偏好") && board.contains("周六活动"),"agent board filters exact stale entries");
        store.saveProfile(store.now(),new JSONObject().put("me",new JSONArray().put(new JSONObject()
                .put("item",quiet).put("applies","选餐厅"))).put("people",new JSONArray()));
        test.check(!test.context(store,dining).toString().contains(quiet),"profile cannot re-inject the superseded evidence");
        String history=search("选餐厅","history").toString();
        test.check(history.contains(oldId)&&history.contains("historical"),"historical evidence remains labeled");
        JSONObject other=chat("v3","餐厅本周将在八点闭店，请提前到场。");
        JSONObject linked=node("new:other","餐厅营业时间","active",other).put("related",new JSONArray().put("n0"));
        store.applyGraph(new JSONArray().put(linked),List.of(other),store.now());
        for(String status:List.of("superseded","cancelled","done")) {
            store.applyGraph(new JSONArray().put(update.put("status",status)),List.of(newer),store.now());
            String result=store.agentQuery("search",new JSONObject().put("query","餐厅")).toString();
            test.check(result.contains("营业时间")&&!result.contains("选餐厅"),status+" excluded from graph links and evidence");
            test.check(search("选餐厅","history").toString().contains(status),status+" available to history");
        }
        JSONObject dates=new JSONObject().put("from","2020-01-01").put("query","选餐厅");
        test.check(!store.agentQuery("search",dates).toString().contains(oldId),"date filters do not authorize stale evidence");
        test.check(store.agentQuery("search",dates.put("view","history")).toString().contains(oldId),"bounded historical lookup");
        test.fails(()->search("选餐厅","all"),"reject unknown view");
        store.forget(newer.getString("id"));
        test.check(!search("选餐厅","current").toString().contains(oldId),"deleting a correction cannot reactivate v1");
        store.applyGraph(new JSONArray().put(node("new:shared","独立事项","active",old)),List.of(old),store.now());
        test.check(search("选餐厅","current").toString().contains(oldId),"independent active support preserves shared evidence");
    }

    private void copies() throws Exception {
        String text="海棠研发小组周五晚上19:30在美术馆讨论春季画册";
        JSONObject page=store.ingest(source,"screen","海棠",text,generation);
        JSONObject same=chat("copy",text+"。");
        String id=same.getString("id");
        String reply=store.chat(message("copy","好的我会记得这场画册讨论会").put("speaker","assistant")).getString("id");
        store.applyGraph(new JSONArray().put(node("new:work","春季画册","active",same)),List.of(same),store.now());
        long gen=store.derivedGen();
        test.check(cite(id).length()==1,"chat copy visible before forget");
        store.forget(page.getString("id"));
        test.check(!search("画册","history").toString().contains("画册"),"other source and its graph hidden even from history");
        test.check(!store.agentQuery("search",new JSONObject().put("query","画册").put("takuReplies",true)).toString().contains(reply),"paired reply withheld");
        test.check(cite(id).length()==0 && store.read(id,false).has("id"),"duplicate retained only in local management");
        test.fails(()->store.agentQuery("get",new JSONObject().put("id",id)),"get cannot bypass forgetting");
        test.check(!Organizer.pending(store,"graphCursor",store.now()).toString().contains(id),"duplicate not re-organized");
        test.fails(()->store.applyGraph(new JSONArray().put(node("new:late","春季画册","active",same)),List.of(same),store.now(),gen),"stale result discarded");
        test.check(!store.chat(message("repeat",text+"！")).getBoolean("stored"),"repeat in new chat blocked");
        test.check(store.ingest(source,"notification","新来源","新来源\n"+text+"。",generation)==null,"notification blocked");
        JSONObject paraphrase=chat("paraphrase","美术馆那边周五晚七点半会开海棠小组的春季画册讨论会");
        JSONObject rebuilt=node("new:rebuilt","春季画册","active",paraphrase).put("summary",text);
        store.applyGraph(new JSONArray().put(rebuilt),List.of(paraphrase),store.now());
        test.check(!store.query("graph",new JSONObject(),true,true).toString().contains("春季画册"),
                "a paraphrased capture cannot rebuild the same canonical graph fact");
        test.check(!search("美术馆","history").toString().contains(paraphrase.getString("id"))
                && cite(paraphrase.getString("id")).length()==0,"forgotten graph fact cannot return as raw evidence");
        JSONObject changed=chat("changed","海棠小组周五的画册会改到20:45举行");
        rebuilt.put("when","12-25 20:45").put("evidence",new JSONArray().put(changed.getString("ref")));
        store.applyGraph(new JSONArray().put(rebuilt),List.of(changed),store.now());
        test.check(store.query("graph",new JSONObject(),true,true).toString().contains("20:45"),
                "a changed event is independent of the old canonical fact");
        String meeting="玉兰季刊周六上午十点一起校对第三章";
        JSONObject notif=store.ingest(source,"notification","主编","主编\n"+meeting,generation);
        store.forget(notif.getString("id"));
        test.check(!store.chat(message("copy-notif",meeting)).getBoolean("stored"),"sender prefix does not bind a forgotten value");
        test.check(store.ingest(source,"notification","主编","主编\n"+meeting.replace("十点","八点"),generation)!=null,
                "forgetting one notification does not suppress sender");
        JSONObject rest=store.ingest(source,"screen","报名",text+"\n另一场读书会在周四的十一点召开，地点不变",generation);
        test.check(rest!=null&&!rest.toString().contains("画册")&&rest.toString().contains("读书会"),"preserve unrelated lines");
        test.check(store.ingest(source,"notification","改期",text.replace("19:30","19:45"),generation)!=null,"new time survives");
        JSONObject save=new JSONObject().put("operationId","resave").put("text",text).put("allowUse",true);
        String saved=store.explicitAction("explicitSave",save,true).getString("id");
        test.check(search("画册","current").toString().contains(saved),"intentional resave grants independent access");
        String body="我喜欢每周三早上去西湖边骑自行车";
        String duplicate=chat("bike",body).getString("id");
        JSONObject manual=store.explicitAction("explicitSave",save.put("operationId","bike").put("text",body),true);
        store.explicitAction("explicitManage",manual.put("action","forget"),true);
        test.check(cite(duplicate).length()==0&&!search("骑自行车","history").toString().contains(duplicate),"saved forget suppresses automatic copies");
    }

    private void derived() throws Exception {
        JSONObject source=chat("bill","信用卡账单要在下个月十号前支付完");
        JSONObject proposal=node("new:bill","信用卡账单","active",source);
        store.applyGraph(new JSONArray().put(proposal),List.of(source),store.now());
        store.saveBoard(store.now(),new JSONObject().put("active",new JSONArray()
                .put(new JSONObject().put("name","信用卡账单"))).put("done",new JSONArray()));
        store.deleteBoardItem("active","信用卡账单");
        store.applyGraph(new JSONArray().put(proposal.put("title","本月信用卡账单")),List.of(source),store.now());
        test.check(!store.query("graph",new JSONObject(),true,true).toString().contains("信用卡账单"),"board removal covers graph and a reworded rebuild");
        store.saveProfile(store.now(),new JSONObject().put("people",new JSONArray().put(new JSONObject()
                .put("name","小周").put("notes",new JSONArray().put("喜欢看海上日出")))));
        store.deleteProfileItem("note","小周","喜欢看海上日出");
        JSONArray proposals=new JSONArray();
        for(String who:List.of("小周","小林")) proposals.put(node("new:"+who,who,"active",source)
                .put("people",new JSONArray().put(who)).put("summary","喜欢看海上日出"));
        store.applyGraph(proposals,List.of(source),store.now());
        String graph=store.query("graph",new JSONObject(),true,true).toString();
        test.check(graph.contains("小林")&&!graph.contains("小周"),"suppression preserves a different person");
    }

    private void ended() throws Exception {
        JSONObject slot=new JSONObject().put("start","2020-04-01T14:00").put("end","2020-04-01T15:00").put("zone","UTC");
        String text="周三下午两点参加绿洲小组评审";
        String id=store.explicitAction("remember",message("expired",text).put("quote",text)
                .put("allowUse",true).put("schedule",slot),false).getString("id");
        test.check(!search("绿洲","current").toString().contains(id),"ended plan absent from current literal and vector results");
        JSONObject ref=new JSONObject().put("id",id).put("revision",1);
        JSONArray refs=new JSONArray().put(ref);
        JSONObject request=new JSONObject().put("refs",refs).put("index",0);
        JSONObject past=detail(ref);
        test.check(past.getJSONObject("schedule").getString("state").equals("ended")
                && !past.getBoolean("citationEligible"),"ended plan remains readable only as history");
        JSONArray hits=search("绿洲","history");
        boolean found=false;
        for(int i=0;i<hits.length();i++){
            JSONObject hit=hits.getJSONObject(i);
            if(id.equals(hit.optString("id")))found=!hit.getBoolean("citationEligible");
        }
        test.check(found,"history search cannot offer an ended schedule as a citation");

        // Move only the time boundary in the fixture. The saved ID, grant and revision stay fixed.
        var db=store.getWritableDatabase();
        db.execSQL("UPDATE memory_schedule SET end_at=? WHERE memory_id=?",new Object[]{store.now()+60000,id});
        test.check(store.agentQuery("get",ref).getBoolean("citationEligible") && cite(id).length()==1,
                "a live schedule is actionable");
        db.execSQL("UPDATE memory_schedule SET end_at=? WHERE memory_id=?",new Object[]{store.now(),id});
        test.fails(()->store.agentQuery("get",ref),"ended schedule leaves current get");
        test.check(cite(id).length()==0 && store.citation(request.put("action","check")).getJSONArray("items").length()==0,
                "a previously issued citation expires without a revision bump");
        JSONObject batch=new JSONObject().put("action","checkMany").put("groups",new JSONArray().put(refs));
        test.check(store.citation(batch).getJSONArray("counts").getInt(0)==0,"batched checks respect schedule end");
        for(String action:List.of("edit","stop","forget"))
            test.check("unavailable".equals(store.citation(request.put("action",action)).getString("state")),
                    "expired citation cannot "+action);
        test.check(detail(ref).getInt("revision")==1 && !detail(ref).getBoolean("citationEligible"),
                "rejected actions leave ended plan intact");
    }

    private JSONObject notifyFrom(String sender, String text) throws Exception {
        return store.ingest(source,"notification",sender,sender+"\n"+text,generation);
    }

    private JSONObject detail(JSONObject record) throws Exception {
        return store.agentQuery("get",new JSONObject().put("id",record.getString("id")).put("history",true));
    }

    private void recentQuotations() throws Exception {
        store.saveProfile(store.now()-2000,new JSONObject().put("me",new JSONArray()).put("people",new JSONArray()));
        String fact="松树林摄影活动改在海棠酒店九楼举行";
        JSONObject original=chat("photo-quote",fact);
        notifyFrom("小程",fact);
        String prompt="松树林摄影活动在哪里举行";
        JSONObject args=new JSONObject().put("text",prompt);
        test.check(store.agentQuery("context",args).toString().contains("海棠酒店"),"fresh quote available before forget");
        store.forget(original.getString("id"));
        test.check(!store.agentQuery("context",args).toString().contains("海棠酒店")
                && !store.agentProfileFor(prompt).toString().contains("海棠酒店"),
                "fresh profile and proactive quotes cannot restore an excluded notification");
    }

    private void mixedPageAndHistory() throws Exception {
        String fact="琥珀读书会的集合地点是蓝鲸路九百一十六号";
        String keep="下周植树活动仍由小方带队";
        JSONObject original=chat("forget-one-line",fact);
        JSONObject mixed=store.ingest(source,"screen","公示板","社区消息\n"+fact+"\n"+keep,generation);
        JSONObject copy=notifyFrom("同事",fact);
        JSONObject independent=node("new:plant","植树活动","active",mixed).put("summary",keep);
        store.applyGraph(new JSONArray().put(independent),List.of(mixed),store.now());
        store.forget(original.getString("id"));
        test.check(!search("蓝鲸路","current").toString().contains("蓝鲸路")
                && !search("蓝鲸路","history").toString().contains("蓝鲸路"),"forgotten line absent in both views");
        test.check(!detail(mixed).toString().contains("蓝鲸路") && detail(mixed).getString("fullText").contains(keep),
                "fullText and edit history only expose remaining lines");
        test.check(search("植树活动","current").toString().contains(keep),"remaining line still searchable");
        String pending=Organizer.pending(store,"graphCursor",store.now()).toString();
        test.check(!pending.contains("蓝鲸路") && pending.contains(keep),"organizer gets only unrelated text");
        JSONObject sanitized=store.read(mixed.getString("id"),false);
        store.applyGraph(new JSONArray().put(independent),List.of(sanitized),store.now());
        test.check(store.query("graph",new JSONObject(),true,true).toString().contains(keep)
                && detail(mixed).toString().contains(keep),"mixed-page survivor can rebuild its graph node immediately");
        test.fails(()->detail(copy),"unmodified copy stays hidden");
        JSONObject edited=store.updateFromOpenAccess(new JSONObject().put("id",copy.getString("id")).put("revision",1)
                .put("title","同事").put("body","新会议安排将另外发送"));
        test.check(!edited.toString().contains("蓝鲸路") && !detail(copy).toString().contains("蓝鲸路"),
                "editing a private copy cannot unhide its previous text in the receipt or get");
        test.check(detail(copy).getString("fullText").contains("新会议安排")
                && store.read(copy.getString("id"),true).getJSONArray("history").toString().contains("蓝鲸路"),
                "new revision usable and previous version available in local management only");
        store.update(copy.getString("id"),2,"同事","新会议改在西广场进行");
        test.check(detail(copy).getJSONArray("history").toString().contains("新会议安排")
                && !detail(copy).toString().contains("蓝鲸路"),"later public history retains its own scope");
    }

    private void copiesAndNewInvitations() throws Exception {
        String plan="松鼠工作坊本周五地点是晨晖阁三百二十号";
        JSONObject user=chat("old-workshop",plan), copy=notifyFrom("工作坊",plan);
        JSONObject cancelled=node("new:workshop","松鼠工作坊","cancelled",user).put("summary","工作坊取消");
        store.applyGraph(new JSONArray().put(cancelled),List.of(user),store.now());
        String current=search("松鼠工作坊","current").toString();
        test.check(!current.contains("晨晖阁") && !current.contains(copy.getString("id")),
                "copy already present at cancellation cannot re-enter current search");
        test.check(search("松鼠工作坊","history").toString().contains(copy.getString("id"))
                && detail(copy).getString("validity").equals("historical"),"existing duplicate retained as history");
        String relative="明天下午三点我们在东门碰面可以吗？";
        JSONObject first=notifyFrom("小王",relative);
        JSONObject second=notifyFrom("小林",relative);
        JSONObject done=node("new:outing","小王约见","done",first);
        store.applyGraph(new JSONArray().put(done),List.of(first),store.now());
        JSONObject later=notifyFrom("小程",relative);
        test.check(later!=null && store.validity(store.now()).allows(later.getString("id"),false),
                "another sender may schedule a new meeting with the same relative text");
        test.check(store.validity(store.now()).allows(second.getString("id"),false),
                "different senders are independent even before a transition");
    }

    private void boardOccurrence() throws Exception {
        String monday="周一羽毛球训练", wednesday="周三羽毛球训练";
        JSONObject a=chat("mon","周一羽毛球训练在西馆举行已经取消");
        JSONObject b=chat("wed","周三羽毛球训练在东馆举行仍需携带球拍");
        store.applyGraph(new JSONArray().put(node("new:mon",monday,"cancelled",a).put("when","12-21 13:00"))
                .put(node("new:wed",wednesday,"active",b).put("when","12-23 14:00")),List.of(a,b),store.now());
        store.saveBoard(store.now(),new JSONObject().put("active",new JSONArray()
                .put(new JSONObject().put("name",monday)).put(new JSONObject().put("name",wednesday)))
                .put("done",new JSONArray()));
        store.deleteBoardItem("active",monday);
        String graph=store.query("graph",new JSONObject(),true,true).toString();
        test.check(!graph.contains(monday) && graph.contains(wednesday)
                && store.agentBoardView().toString().contains(wednesday),"dismissing Monday leaves Wednesday visible");
        test.check(!search("羽毛球训练","current").toString().contains(a.getString("id"))
                && search("羽毛球训练","history").toString().contains(a.getString("id")),
                "presentation changes do not reactivate cancelled evidence");
    }

    private void multipleSources() throws Exception {
        String fact="白杉小组下周在朝阳园西门出发前往博物馆";
        JSONObject original=chat("visit",fact);
        JSONObject item=node("new:visit","白杉出行","active",original);
        store.applyGraph(new JSONArray().put(item),List.of(original),store.now());
        store.forget(original.getString("id"));
        JSONObject one=chat("visit-a","下周去博物馆白杉小组在朝阳园西门上车");
        JSONObject two=notifyFrom("同事","白杉小组去博物馆先到朝阳园西门坐车，下周出发");
        item.put("evidence",new JSONArray().put(one.getString("ref")).put(two.getString("ref")));
        store.applyGraph(new JSONArray().put(item),List.of(one,two),store.now());
        test.check(!search("白杉","history").toString().contains("朝阳园")
                && !Organizer.pending(store,"boardCursor",store.now()).toString().contains("朝阳园"),
                "all sources exclusive to a forgotten fact leave recall and organization");
        test.fails(()->detail(one),"chat source hidden");
        test.fails(()->detail(two),"notification source hidden");
        JSONObject shared=chat("shared-doc","白杉小组去博物馆，另有独立的研讨会计划");
        JSONObject alone=chat("unshared-doc","下周的白杉小组出行目的地是博物馆");
        item.put("evidence",new JSONArray().put(shared.getString("ref")).put(alone.getString("ref")));
        store.applyGraph(new JSONArray().put(item).put(node("new:seminar","研讨会","active",shared)),
                List.of(shared,alone),store.now());
        test.check(detail(shared).toString().contains("研讨会"),"preserve a source shared with a surviving fact");
        test.fails(()->detail(alone),"shared sibling does not unhide a private source");
    }

    private void combinedUpdate() throws Exception {
        JSONObject old=chat("meeting-1","长风会的开会时间原定是晚上七点，请准时");
        JSONObject change=chat("meeting-2","长风会最终确认改成晚上九点，请注意时间");
        JSONArray refs=new JSONArray().put(change.getString("ref")).put(old.getString("ref"));
        JSONObject merged=node("new:time","长风会","active",change).put("evidence",refs)
                .put("currentEvidence",new JSONArray().put(change.getString("ref")));
        store.applyGraph(new JSONArray().put(merged),List.of(old,change),store.now());
        String current=search("长风会","current").toString();
        test.check(!current.contains("晚上七点") && !current.contains(old.getString("id"))
                && current.contains(change.getString("id")),"support is independent of order and complete lineage");
        test.check(search("长风会","history").toString().contains("晚上七点") && cite(old.getString("id")).length()==0,
                "same-batch previous value remains historical");
        merged.put("currentEvidence",new JSONArray().put("e999999"));
        test.fails(()->store.applyGraph(new JSONArray().put(merged),List.of(old,change),store.now()),
                "reject support from outside the fact's evidence");
        store.forget(change.getString("id"));
        test.check(!search("长风会","current").toString().contains("晚上七点")
                && !Organizer.redoItems(store,store.now()).toString().contains(old.getString("id")),
                "forgetting the current source cannot reactivate same-batch history");
        test.fails(()->store.agentQuery("get",new JSONObject().put("id",old.getString("id"))),
                "direct current get cannot bypass the history filter");
        test.check(detail(old).getString("validity").equals("historical"),"history lookup preserves the old statement");
        for(String status:List.of("cancelled","done","active")){
            JSONObject plan=chat("plan-"+status,"橙湾答辩会在东厅进行，编号 "+status);
            JSONObject ending=chat("end-"+status,"橙湾答辩会安排已经失效，编号 "+status);
            JSONObject decision=node("new:plan-"+status,"橙湾答辩会",status,ending)
                    .put("evidence",new JSONArray().put(plan.getString("ref")).put(ending.getString("ref")))
                    .put("currentEvidence",new JSONArray());
            store.applyGraph(new JSONArray().put(decision),List.of(plan,ending),store.now());
            String id=plan.getString("id");
            test.check(cite(id).length()==0,"unsupported before forgetting "+status);
            store.forget(ending.getString("id"));
            test.check(!search("橙湾答辩会","current").toString().contains(id)
                    && search("橙湾答辩会","history").toString().contains(id),status+" stays historical after deleting the change");
            test.check(!detail(plan).getBoolean("citationEligible") && cite(id).length()==0,
                    status+" cannot regain citation eligibility");
            test.check(!Organizer.redoItems(store,store.now()).toString().contains(id),status+" stays out of redo");
        }
    }

    private void supplements() throws Exception {
        JSONObject time=chat("t1","月光画展定于周四下午三点举行");
        JSONObject room=chat("t2","月光画展地点确定为桃溪厅");
        store.applyGraph(new JSONArray().put(node("new:moon","月光画展","active",time)),List.of(time),store.now());
        JSONObject input=new JSONObject(room.toString()).put("show",room.getString("body"));
        JSONObject existing=Organizer.candidates(store,List.of(input)).stream()
                .filter(v->"月光画展".equals(v.optString("title"))).findFirst().orElseThrow();
        test.check(existing.getJSONArray("currentEvidence").toString().contains(time.getString("ref")),
                "previous source eligible for a supplement");
        JSONObject addition=node(existing.getString("id"),"月光画展","active",room)
                .put("summary","月光画展定于周四下午三点在桃溪厅举行")
                .put("currentEvidence",new JSONArray().put(time.getString("ref")).put(room.getString("ref")));
        store.applyGraph(new JSONArray().put(addition),List.of(room),store.now());
        JSONObject lookup=new JSONObject().put("id",existing.getString("id"));
        JSONObject result=store.agentQuery("get",lookup);
        test.check(result.getJSONArray("evidence").length()==2 && !result.has("versions"),
                "time and place support the current node without leaking old revisions");
        test.check(cite(time.getString("id")).length()==1 && cite(room.getString("id")).length()==1,
                "old support and new information both remain current");
        store.forget(room.getString("id"));
        String current=search("月光画展","current").toString();
        test.check(current.contains(time.getString("id")) && !current.contains("桃溪厅")
                && !search("月光画展","history").toString().contains("桃溪厅"),"forget just the room");
        test.check(cite(time.getString("id")).length()==1 && cite(room.getString("id")).length()==0,
                "the independent time remains citable");
        test.check(store.agentQuery("get",lookup).getString("body").contains("周四下午三点")
                && !store.graphRedo().toString().contains(time.getString("id")),"restore the supported version in place");

        // Partial support: the new room replaced the old one, but the time never changed.
        JSONObject a=chat("old-room","白帆讲座周五晚上七点举行");
        JSONObject b=chat("room-b","白帆讲座使用海燕厅");
        JSONObject c=chat("room-c","白帆讲座改在飞鱼厅");
        JSONArray both=new JSONArray().put(a.getString("ref")).put(b.getString("ref"));
        JSONObject original=node("new:sail","白帆讲座","active",a).put("evidence",both)
                .put("currentEvidence",both).put("summary","周五晚上七点在海燕厅");
        store.applyGraph(new JSONArray().put(original),List.of(a,b),store.now());
        String nid=Organizer.candidates(store,List.of(new JSONObject(c.toString()).put("show",c.getString("body"))))
                .stream().filter(v->"白帆讲座".equals(v.optString("title"))).findFirst().orElseThrow().getString("id");
        JSONObject moved=node(nid,"白帆讲座","active",c)
                .put("currentEvidence",new JSONArray().put(a.getString("ref")).put(c.getString("ref")));
        store.applyGraph(new JSONArray().put(moved),List.of(c),store.now());
        store.forget(c.getString("id"));
        String redo=Organizer.redoItems(store,store.now()).toString();
        test.check(redo.contains(a.getString("id")) && !redo.contains(b.getString("id")),
                "only surviving current support goes to rebuild");
        test.check(cite(a.getString("id")).length()==1 && cite(b.getString("id")).length()==0
                && !search("白帆讲座","current").toString().contains("海燕厅"),"old room cannot ride along with the time");
    }

    private void sameNameDifferentDays() throws Exception {
        String name="羽毛球集训";
        JSONObject first=chat("a-time","羽毛球集训定在12月21日中午");
        JSONObject other=chat("b-time","羽毛球集训另有12月23日午场");
        store.applyGraph(new JSONArray()
                .put(node("new:one",name,"active",first).put("when","12-21 12:00"))
                .put(node("new:two",name,"active",other).put("when","12-23 12:00")),
                List.of(first,other),store.now());
        store.saveBoard(store.now(),new JSONObject().put("active",new JSONArray()
                .put(new JSONObject().put("name",name).put("state","12月21日中午"))
                .put(new JSONObject().put("name",name).put("state","12月23日中午"))).put("done",new JSONArray()));
        test.fails(()->store.deleteBoardItem("active",name),"ambiguous board name cannot choose a row");
        store.deleteBoardItem("active",name,"12月21日中午");
        String graph=store.query("graph",new JSONObject(),true,true).toString();
        test.check(!graph.contains("12-21 12:00") && graph.contains("12-23 12:00")
                && store.agentBoardView().toString().contains("12月23日中午"),"same title on a different date is independent");
    }

    private void sameDayAndUndated() throws Exception {
        String name="Training";
        JSONArray rows=new JSONArray(), nodes=new JSONArray();
        List<JSONObject> records=new java.util.ArrayList<>();
        for(String stamp:List.of("12-23 09:00","12-23 14:00","12-24 09:00")){
            JSONObject record=chat("session-"+stamp,"Training on "+stamp+" in the studio");
            records.add(record);
            rows.put(new JSONObject().put("name",name).put("state",stamp+" in the studio"));
            nodes.put(node("new:"+stamp,name,"active",record).put("when",stamp));
        }
        store.applyGraph(nodes,records,store.now());
        store.saveBoard(store.now(),new JSONObject().put("active",rows).put("done",new JSONArray()));
        store.deleteBoardItem("active",name,"12-23 09:00 in the studio");
        String board=store.agentBoardView().toString();
        String graph=store.query("graph",new JSONObject(),true,true).toString();
        for(String view:List.of(board,graph))
            test.check(!view.contains("12-23 09:00") && view.contains("12-23 14:00") && view.contains("12-24 09:00"),
                    "only the selected session is suppressed");
        test.check(!store.suppressed("board").toString().contains("studio"),"no free-form state in the rule");
        rows.getJSONObject(0).put("state","12月23日 9:00");
        // A future snapshot could overtake the next board between its write and delete.
        store.saveBoard(store.now(),new JSONObject().put("active",rows).put("done",new JSONArray()));
        test.check(Privacy.suppressBoard(new JSONObject().put("active",rows),store.suppressed("board"))
                .getJSONArray("active").length()==2,"normalized clock survives a board rewrite");

        String label="Garden supplies";
        JSONArray undated=new JSONArray().put(new JSONObject().put("name",label).put("state","Get potting soil"))
                .put(new JSONObject().put("name",label).put("state","Collect seeds"));
        store.saveBoard(store.now(),new JSONObject().put("active",undated).put("done",new JSONArray()));
        store.deleteBoardItem("active",label,"Get potting soil");
        String remaining=store.boardAt(Long.MAX_VALUE).toString();
        test.check(remaining.contains("Collect seeds") && !remaining.contains("potting soil"),
                "undated siblings cannot be suppressed by name alone");
    }
}

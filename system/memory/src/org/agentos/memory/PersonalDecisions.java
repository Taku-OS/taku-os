package org.agentos.memory;

import android.content.SharedPreferences;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Set;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A purpose-specific grant for incoming invitations. Uses the existing source
 * and Home controls, never creates a subscription or grants general recall.
 * Lock order for changes, claims and projections: store, then invitations.
 */
final class PersonalDecisions {
    private final MemoryStore store;
    private final SharedPreferences prefs;
    static final int DEFAULT_CALLS=12;
    static final android.net.Uri URI=android.net.Uri.parse("content://org.agentos.memory.open-access/decisions");

    PersonalDecisions(MemoryStore store){
        this.store=store;
        prefs=store.prefs;
    }

    long revision(){return prefs.getLong("personalRevision",0);}
    String preset(){return prefs.getString("personalPreset","legacy");}
    boolean managed(){return Set.of("review","home").contains(preset());}
    String runtime(){return prefs.getString("personalRuntime","codex");}
    int limit(){return prefs.getInt("personalLimit",DEFAULT_CALLS);}

    String today(){
        return Instant.ofEpochMilli(store.now()).atZone(ZoneId.systemDefault()).toLocalDate().toString();
    }

    boolean exhausted(){return used(today())>=limit();}
    String approvedRoute(){return prefs.getString("personalRoute","");}

    // A day is the local calendar date at claim. Keep the most recent 31 charged dates,
    // including on timezone rollback. Read the previous single-day ledger until migrated.
    private boolean legacy(String day){return day.equals(prefs.getString("personalDay",""));}
    private int used(String day){
        return prefs.getInt("personalCalls."+day,legacy(day)?prefs.getInt("personalCalls",0):0);
    }
    private int metered(String day){
        return prefs.getInt("personalMetered."+day,legacy(day)?prefs.getInt("personalMetered",0):0);
    }
    private long tokens(String day){
        return prefs.getLong("personalTokens."+day,legacy(day)?prefs.getLong("personalTokens",0):0);
    }

    String reserve(String day){
        int count=used(day);
        if(count>=limit())return "quota";
        var change=prefs.edit();
        var days=new java.util.LinkedHashSet<String>();
        String previous=prefs.getString("personalDay","");
        if(!previous.isEmpty()){
            days.add(previous);
            change.putInt("personalCalls."+previous,used(previous))
                  .putInt("personalMetered."+previous,metered(previous))
                  .putLong("personalTokens."+previous,tokens(previous))
                  .remove("personalDay").remove("personalCalls").remove("personalMetered").remove("personalTokens");
        }
        String saved=prefs.getString("personalDates","");
        if(!saved.isEmpty())java.util.Collections.addAll(days,saved.split(","));
        days.remove(day);
        days.add(day);
        while(days.size()>31){
            String stale=days.iterator().next();
            days.remove(stale);
            change.remove("personalCalls."+stale).remove("personalMetered."+stale).remove("personalTokens."+stale);
        }
        return change.putString("personalDates",String.join(",",days))
                .putInt("personalCalls."+day,count+1).commit()?"":"unavailable";
    }

    void usage(String day,JSONObject result){
        long amount=result.optLong("tokens",-1);
        if(amount<0 || used(day)==0)return;
        prefs.edit().putLong("personalTokens."+day,tokens(day)+amount)
                .putInt("personalMetered."+day,metered(day)+1).apply();
    }

    // Admission only. Dates, participants and exact intervals are resolved by the model.
    private static final String HOUR="(?:one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|noon|midnight)";
    private static final Pattern SPOKEN_TIME=Pattern.compile(
            "[零〇一二三四五六七八九十两兩]{1,3}\\s*[点點时時]|[0-9]{1,2}\\s*[點时時]|正午|午夜|"
            + "(?i)\\b(?:at|from|until|around|half[ -]past|quarter[ -](?:to|past|after))\\s+"+HOUR+"\\b");
    private static final Pattern DIRECT=Pattern.compile(
            "一起|一[块塊][儿兒]?|搭[个個]?伴|咱[们們俩倆]|碰(?:[个個]?[面头頭]|一下)|[见見][个個]?面|"
            + "要不要|想不想|来不来|[来來]我|[过過][来來]一趟|[约約][个個你]|有空|吃[饭飯]|聚餐|聊聊|来参加|你来|你过来|出来坐|"
            + "(?i)\\b(?:let['’]?s|come over|want to|wanna|can we|could we|are you (?:free|available)|"
            + "meet|join|please\\s+attend|lunch|coffee|dinner|catch[ -]up|grab a|hang out|see you)\\b");
    private static final Pattern POSSIBLE=Pattern.compile(
            "[?吗嗎]|方便|邀[约約请請]|参加|參加|開會|开会|请到|請到|打球|"
            + "(?i)\\b(?:invit(?:e[ds]?|ation)|meeting|available|free|how about|can you)\\b");

    // Retiring an old version happens before this check. A cancellation or receipt
    // can therefore remove a card without opening a fresh model session.
    private static final Pattern RELAYED=Pattern.compile(
            "^(?:[转轉][发發][^:：\\n]{0,16}|群通知|示例|例句)\\s*[:：]|(?i)^forwarded(?: message)?\\s*:");
    private static final Pattern CANCEL=Pattern.compile(
            "(?<![别不未])(?<!不要)取消|撤回|不办了|不用(?:来|來|等|去|开会|参加)|无需参加|改天再说|"
            + "与你无关|和你无关|别来了|"
            + "(?i)\\b(?<!not )(?:cancell?ed|called off|not invited|don['’]t come)\\b");
    private static final Pattern REPLACEMENT=Pattern.compile(
            "改[到成在为為]|换[到成]|重新[约約]|(?i)\\b(?:instead|reschedul\\w*|moved to)\\b");
    private static final Pattern NEXT_CLAUSE=Pattern.compile("[。！？!?；;\\n]|\\.\\s");
    private static final Pattern CANCEL_CLAUSE=Pattern.compile(
            NEXT_CLAUSE.pattern()+"|,|因为|既然|由于|(?i)\\b(?:now that|because|since)\\b");
    private static final Pattern SAME_PLAN=Pattern.compile(
            "你|大家|算了|临时|因故|还是|现在|已经|已|刚刚|决定|"
            + "(?i)(?:it(?:'s| is| was| has been)?\\s*)?(?:now|already|just|unfortunately)?");
    private static final Pattern NEW_QUESTION=Pattern.compile("[?吗嗎]|方便|(?i)\\b(?:how about|can you)\\b");
    private static final Pattern NOTICE=Pattern.compile(
            "送达|配送|签收|取件|取快递|出票|已发货|开售|抢购|营业时间|系统维护|例行维护|"
            + "停[水电服]|到账|余额|发票|禁止停车|注册成功|截止|提交.{0,8}(?:文件|报告|报表)|"
            + "(?:文件|报表|材料).{0,5}发[给給]?我|(?:外卖|快递).{0,20}(?:到达|接听)|"
            + "(?i)\\b(?:deliver(?:ed|y)|shipp(?:ed|ing)|package|trial ends?|invoice|"
            + "submit|deadline|(?:send|email)\\b.{0,48}\\bby)\\b");

    private static boolean hasTime(String text, int offset){
        return Proactive.CLOCK.matcher(text).find(offset) || Proactive.CLOCK_EN.matcher(text).find(offset)
                || SPOKEN_TIME.matcher(text).find(offset);
    }

    private static boolean followUp(String text, int offset){
        if(DIRECT.matcher(text).find(offset))return true;
        return NEW_QUESTION.matcher(text).find(offset) && hasTime(text,offset);
    }

    // A timed proposal may precede the reason it became possible. A comma alone
    // doesn't separate two events ("Dinner at 7pm, cancelled"), nor do two
    // clocks in a single cancelled interval.
    private static boolean proposalBeforeCancellation(String before){
        var boundary=CANCEL_CLAUSE.matcher(before);
        int split=-1;
        while(boundary.find())split=boundary.start();
        if(split<0)return false;
        if(before.charAt(split)==',' && SAME_PLAN.matcher(before.substring(split+1).strip()).matches())return false;
        String proposal=before.substring(0,split);
        return hasTime(proposal,0) && (DIRECT.matcher(proposal).find() || NEW_QUESTION.matcher(proposal).find());
    }

    static boolean candidate(String message){
        String text=java.text.Normalizer.normalize(message,java.text.Normalizer.Form.NFKC).strip();
        var numeric=Proactive.CLOCK.matcher(text);
        var english=Proactive.CLOCK_EN.matcher(text);
        var spoken=SPOKEN_TIME.matcher(text);
        boolean n=numeric.find(), en=english.find(), word=spoken.find();
        if(!n && !en && !word)return false;
        boolean multiple=(n && numeric.find()) || (en && english.find()) || (word && spoken.find());
        if(REPLACEMENT.matcher(text).find())return true;
        // A forwarded block may be followed by the sender's own invitation.
        if(RELAYED.matcher(text).find()){
            var boundary=NEXT_CLAUSE.matcher(text);
            return boundary.find() && followUp(text,boundary.end());
        }
        var cancelled=CANCEL.matcher(text);
        if(cancelled.find()){
            return followUp(text,cancelled.end())
                    || proposalBeforeCancellation(text.substring(0,cancelled.start()));
        }
        if(DIRECT.matcher(text).find())return true;
        return (multiple || POSSIBLE.matcher(text).find()) && !NOTICE.matcher(text).find();
    }

    boolean enabled(String source){
        try{return store.context.getPackageManager().getApplicationInfo(source,0).enabled;}
        catch(android.content.pm.PackageManager.NameNotFoundException missing){return false;}
    }

    // Binder may call back into Memory. Obtain the broker snapshot before taking either monitor.
    JSONObject route(boolean probe)throws Exception{
        try{return BrokerClient.call("decisionRuntime",new JSONObject().put("probe",probe));}
        catch(Exception unavailable){return new JSONObject().put("state","model_unavailable");}
    }

    private String routeState(JSONObject live,String id){
        if(live.has("runtime") && !id.equals(live.optString("runtime")))return "runtime_changed";
        if(!"ready".equals(live.optString("state")))return live.optString("state","model_unavailable");
        if(live.optString("routeVersion").isEmpty())return "model_unavailable";
        if(!store.organizeModel().isEmpty() && !id.equals("codex"))return "model_route";
        if("system".equals(store.organizeModel()) && !"magpie".equals(live.optString("provider")))return "model_route";
        return "ready";
    }

    JSONObject status()throws Exception{return status(managed()?route(false):new JSONObject());}
    private JSONObject status(JSONObject live)throws Exception{
        synchronized(store){
            var input=store.invitations;
            synchronized(input){
                String source=input.source(),day=today();
                int calls=used(day);
                boolean access=input.access(),home=store.conflictCards.supportedHome();
                String ready;
                String route=routeState(live,runtime());
                if(!managed())ready=preset();
                else if(!enabled(source))ready="source_unavailable";
                else if(!"ready".equals(route))ready=route;
                else if(!approvedRoute().equals(live.optString("routeVersion")))ready="runtime_changed";
                else if(!access)ready="notification_access";
                else if(!ScheduleMemory.hasActive(store))ready="no_plan";
                else if(calls>=limit())ready="quota";
                else if("home".equals(preset()) && !home)ready="home_unavailable";
                else ready="ready";
                return new JSONObject().put("revision",revision()).put("preset",preset())
                        .put("source",source).put("notificationAccess",access).put("homeSupported",home)
                        .put("runtime",runtime()).put("dailyLimit",limit()).put("day",day)
                        .put("provider",prefs.getString("personalProvider","")).put("organizeModel",store.organizeModel())
                        .put("used",calls).put("remaining",Math.max(0,limit()-calls))
                        .put("meteredCalls",metered(day))
                        .put("reportedTokens",tokens(day))
                        .put("accountBalance",JSONObject.NULL).put("state",ready);
            }
        }
    }

    JSONObject update(JSONObject p)throws Exception{
        String next=p.getString("preset");
        if(!Set.of("off","review","home").contains(next))throw new IllegalArgumentException("INVALID_PRESET");
        boolean on=!next.equals("off"),cards=next.equals("home");
        if(on && !p.getBoolean("allowModel"))throw new SecurityException("MODEL_CONSENT_REQUIRED");
        JSONObject live=on?route(false):new JSONObject();
        String version=live.optString("routeVersion");
        synchronized(store){
            var input=store.invitations;
            synchronized(input){
                if(p.getLong("revision")!=revision())throw new IllegalStateException("POLICY_CHANGED");
                String source=on?p.getString("source"):"";
                int calls=on?p.getInt("dailyLimit"):limit();
                String route=on?p.getString("runtime"):runtime();
                if(on){
                    if(!InvitationConflicts.supported(source) || !input.access())
                        throw new SecurityException("NOTIFICATION_ACCESS_REQUIRED");
                    if(!enabled(source))throw new IllegalArgumentException("SOURCE_UNAVAILABLE");
                    String state=routeState(live,route);
                    if(!"ready".equals(state))throw new IllegalStateException(state);
                    if(!version.equals(p.optString("routeVersion")))throw new IllegalStateException("RUNTIME_CHANGED");
                    if(calls<1 || calls>100)throw new IllegalArgumentException("INVALID_DAILY_LIMIT");
                }
                boolean same=next.equals(preset()) && source.equals(input.source()) && route.equals(runtime())
                        && version.equals(approvedRoute());
                if(same && calls==limit())return status(live);
                var change=prefs.edit().putLong("personalRevision",revision()+1).putInt("personalLimit",calls);
                if(!same)change.putString("invitationSource",source).putBoolean("invitationCards",cards)
                        .putLong("invitationCardGeneration",prefs.getLong("invitationCardGeneration",0)+1)
                        .putString("personalPreset",next).putString("personalRoute",version)
                        .putString("personalProvider",live.optString("provider")).putString("personalRuntime",route);
                if(!change.commit())throw new IllegalStateException("POLICY_WRITE_FAILED");
                if(!same){
                    input.invalidateComparison();
                    store.conflictCards.changed();
                }
                store.decisions.signal();
                store.changed();
                return status(live);
            }
        }
    }

    // Project only live versions. No copied messages, schedule bodies or chat excerpts.
    JSONObject list(JSONObject requested)throws Exception{
        JSONObject live=requested==null && managed()?route(false):new JSONObject();
        synchronized(store){
            synchronized(store.invitations){
                var snapshot=store.invitationStatus();
                JSONArray entries=snapshot.getJSONArray("decisions"),hits=snapshot.getJSONArray("conflicts");
                JSONArray rows=new JSONArray();
                for(int i=entries.length()-1;i>=0;i--){
                    var row=entries.getJSONObject(i);
                    if(!"NOTIFICATION".equals(row.getString("origin")) || !row.has("policyRevision"))continue;
                    JSONArray evidence=new JSONArray();
                    for(int j=0;j<hits.length();j++){
                        var hit=hits.getJSONObject(j);
                        if(!row.getString("invitationId").equals(hit.getString("invitationId")))continue;
                        var ref=new JSONObject().put("decisionId",hit.getString("decisionId"))
                                .put("decisionRevision",hit.getLong("decisionRevision"));
                        if(hit.optBoolean("startOnly"))ref.put("startOnly",true);
                        else ref.put("overlapMinutes",hit.getLong("overlapMinutes"));
                        evidence.put(ref);
                    }
                    row.put("matchCount",evidence.length());
                    if(requested!=null){
                        if(row.getString("invitationId").equals(requested.getString("invitationId"))
                                && row.getLong("revision")==requested.getLong("revision")){
                            int offset=Math.max(0,requested.optInt("offset"));
                            JSONArray page=new JSONArray();
                            for(int k=offset;k<Math.min((long)offset+20,evidence.length());k++)page.put(evidence.get(k));
                            return row.put("evidence",page);
                        }
                    }else rows.put(row);
                }
                if(requested!=null)throw new IllegalStateException("DECISION_UNAVAILABLE");
                return new JSONObject().put("items",rows).put("policy",status(live));
            }
        }
    }

    // A fixed local walkthrough uses the production interval rule without changing
    // the schedule, acquiring a grant, claiming a model call or publishing a card.
    static JSONObject preview()throws Exception{
        var utc=java.time.ZoneOffset.UTC;
        long minute=60_000L;
        var invite=new InvitationConflicts.Invitation(InvitationConflicts.Origin.NOTIFICATION,"demo",1,0,
                Long.MAX_VALUE,"invite_self",new ScheduleMemory.Slot(1170*minute,1230*minute,utc));
        var plan=new ScheduleMemory.Plan("demo",1,new ScheduleMemory.Slot(1140*minute,1200*minute,utc),Long.MAX_VALUE);
        var hit=InvitationConflicts.overlap(invite,plan,0);
        return new JSONObject().put("example",true).put("overlapMinutes",(hit.to()-hit.from())/minute);
    }

    JSONObject call(String method,JSONObject p)throws Exception{
        return switch(method){
            case "decisions/sources" -> store.sources.snapshot();
            case "decisions/calendar" -> store.sources.calendar(p);
            case "decisions/references" -> store.sources.references(p);
            case "decisions/sourcePolicy" -> store.sources.update(p);
            case "decisions/route" -> route(p.optBoolean("probe",true));
            case "decisions/status" -> status();
            case "decisions/preview" -> preview();
            case "decisions/subscriptions" -> BrokerClient.call("decisionSubscriptions",
                    new JSONObject().put("source",p.getString("source")));
            case "decisions/policy" -> update(p);
            case "decisions/list" -> list(null);
            case "decisions/explain" -> list(p);
            case "decisions/action" -> {
                synchronized(store){
                    synchronized(store.invitations){
                        if(!managed())throw new IllegalStateException("DECISION_UNAVAILABLE");
                        yield store.conflictCards.action(p);
                    }
                }
            }
            default -> throw new IllegalArgumentException("INVALID_DECISION_METHOD");
        };
    }
}

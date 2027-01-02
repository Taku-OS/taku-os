package org.agentos.memory;

import android.content.Context;
import android.net.Uri;
import android.os.Bundle;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import android.os.ParcelFileDescriptor;
import java.time.*;
import java.util.*;

/**
 * Proactive reminders as Taku Home feed cards: `taku.feed-card/1`, published through `content://org.agentos.agent.home-feed`
 * (system/agent-app/modules/taku-home/CONTRACT.md). Cards are built from what the reminder already says; nothing is rewritten
 * by another model. Home shows the summary and actions at once and draws the buttons itself. Only while the user lets AI design
 * Memory's cards ({@link Design}) does it also have Taku Assistant design a body, from a description of what it is for, which
 * holds none of the reminder's words. Ids are unique per reminder because a card the user removed stays removed under its id.
 */
final class FeedCards {
 static final String AUTHORITY="org.agentos.agent.home-feed",SCHEMA="taku.feed-card/1",CATALOG="taku-nsh-1";
 static final String ICON="asset:feed/icons/sparkle-8.svg";
 static final int SUMMARY_LENGTH=200;
 /**
  * Whether AI may design the bodies of Memory's cards (`feedDescribe`), and since which turn of that switch. Home compares it
  * with the card's before it asks for a design and again before it shows one, so a design from before the switch was last
  * turned is neither made nor shown.
  */
 record Design(boolean on,long generation){
  static Design of(MemoryStore s){synchronized(s){return new Design(s.prefs.getBoolean("feedDescribe",false),s.prefs.getLong("feedDescribeGeneration",0));}}
  JSONObject json()throws JSONException{return new JSONObject().put("on",on).put("generation",generation);}
  /** What Home is to show below the summary: a body designed for {@code purpose} from {@code content}, or nothing. */
  JSONObject ui(String purpose,JSONObject content)throws JSONException{
   if(on)return new JSONObject().put("catalog",CATALOG).put("brief",purpose).put("params",content).put("designGeneration",generation);
   JSONObject ui=new JSONObject().put("catalog",CATALOG).put("body","summary");
   JSONObject state=content==null?null:content.optJSONObject("state");
   return state==null?ui:ui.put("params",new JSONObject().put("state",state));
  }
 }
 /**
  * Ranks above every design sample on the home feed (samples use 0.70–0.99 and repeat lower down), so a reminder is not
  * interleaved with them; a clash first, then a message, then the bedtime brief. Cards the home feed's AI makes are placed
  * above the highest loaded card by the home feed itself.
  */
 static final double RANK_BRIEF=1.1,RANK_MESSAGE=1.2,RANK_CLASH=1.3;
 /**
  * The home feed puts equal ranks in publishing order, oldest first, so a fixed rank would leave today's reminder under
  * yesterday's. A small share of the time keeps the newest of a kind on top: about 0.018 now, growing 0.0003 a year, far
  * inside the 0.1 between kinds.
  */
 static double rank(double kind,long now){return kind+now*1e-14;}
 /** What each kind of body is for (`ui.brief`). It goes to a model, so it is fixed text that quotes no reminder. */
 static final String EVENING_BODY="A bedtime brief of what tomorrow needs. heading is its title and title its theme. items lists the things to remember, "
  +"the most pressing first: show three at a time and let the user page through the rest.";
 static final String MESSAGE_BODY="A reminder about a message that just arrived. say is what the user should know about it and matters most; sender and message "
  +"quote what came in, and look like a quote. kind is NOTICE, REQUEST or CONFLICT: set a CONFLICT apart with the destructive tone.";

 static boolean available(Context c){try{return c.getPackageManager().resolveContentProvider(AUTHORITY,0)!=null;}catch(RuntimeException e){return false;}}

 /** Bedtime brief: what tomorrow needs, three items a page. */
 static JSONObject evening(Context c,Design design,String id,String title,List<String> items,long now)throws Exception{
  List<String> shown=briefItems(items);
  String heading=c.getString(R.string.nudge_evening_title);
  JSONObject actions=eveningActions(c,shown);
  String summary=briefSummary(title,shown);
  JSONObject content=new JSONObject().put("heading",heading).put("title",title==null?"":title.trim()).put("items",new JSONArray(shown));
  return card(c,design,EVENING_BODY,id,rank(RANK_BRIEF,now),now,expiresTomorrow(now),summary,new JSONObject().put("label",cut(heading,24)).put("detail",cut(shown.get(0),32)).put("icon",new JSONObject().put("kind","pixel").put("glyph","moon")),actions,content);
 }

 /** A new message touched something remembered: the message, what Taku remembers about it, and a reply or hand-off. */
 enum MessageKind {
    NOTICE, REQUEST, CONFLICT;

    static MessageKind of(boolean conflict, boolean request) {
        if (conflict) return CONFLICT;
        return request ? REQUEST : NOTICE;
    }
 }
 static JSONObject message(Context c,Design design,String id,String sender,String message,String say,MessageKind kind,String pkg,long now)throws Exception{
  String who=who(c,sender);
  JSONObject actions=messageActions(c,who,message,say,kind,pkg);
  JSONObject content=new JSONObject().put("sender",who).put("message",message==null?"":message.trim()).put("say",say.trim()).put("kind",kind.name());
  return card(c,design,MESSAGE_BODY,id,rank(kind==MessageKind.CONFLICT?RANK_CLASH:RANK_MESSAGE,now),now,now+24L*3600000L,say.trim(),new JSONObject().put("label",cut(who,24)).put("detail",cut(say.trim(),32)).put("icon",new JSONObject().put("kind","pixel").put("glyph","chat")),actions,content);
 }

 static List<String> briefItems(List<String> items){
  List<String> shown=new ArrayList<>();for(String x:items)if(x!=null&&!x.isBlank()&&shown.size()<9)shown.add(x.trim());
  if(shown.isEmpty())throw new IllegalArgumentException("empty brief");
  return shown;
 }
 static String who(Context c,String sender){return sender==null||sender.isBlank()?c.getString(R.string.nudge_kind_message):sender.trim();}
 /** Buttons of a bedtime brief, in display order: hide, then hand the items to Taku to plan. */
 static JSONObject eveningActions(Context c,List<String> shown)throws Exception{
  StringBuilder all=new StringBuilder();for(String x:shown)all.append("\n· ").append(x);
  return new JSONObject()
   .put("hide",action(c.getString(R.string.feed_hide),new JSONObject().put("type","dismiss")))
   .put("plan",action(c.getString(R.string.feed_plan),new JSONObject().put("type","ask-taku").put("prompt",c.getString(R.string.feed_plan_prompt)+all)));
 }
 /** Buttons of a message reminder, in display order: open the source app (or hide), then draft a reply or ask Taku. */
 static JSONObject messageActions(Context c,String who,String message,String say,MessageKind kind,String pkg)throws Exception{
  boolean reply=kind!=MessageKind.NOTICE;
  String primary=c.getString(reply?R.string.feed_reply:R.string.feed_ask);
  boolean open=pkg!=null&&!pkg.isBlank()&&!pkg.equals(c.getPackageName())&&pkg.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+");
  String m=cut(message==null?"":message.trim(),300);
  String prompt=c.getString(reply?R.string.feed_reply_prompt:R.string.feed_ask_prompt,who,m,say.trim());
  JSONObject actions=new JSONObject();
  if(open)actions.put("open",action(c.getString(R.string.feed_open),new JSONObject().put("type","open-app").put("package",pkg)));
  else actions.put("hide",action(c.getString(R.string.feed_hide),new JSONObject().put("type","dismiss")));
  return actions.put("go",action(primary,new JSONObject().put("type","ask-taku").put("prompt",prompt)));
 }

 /**
  * Title and every item within the 200 characters Home takes: the summary is all the card shows without a designed body.
  * Long items are shortened alike, and what the short ones do not need goes to them.
  */
 static String briefSummary(String title,List<String> shown){
  String head=cut(title,40),between=" · ";if(!head.isEmpty())head+="：";
  int room=SUMMARY_LENGTH-head.length()-between.length()*(shown.size()-1),share=room;
  while(length(shown,share)>room)share--;
  StringBuilder all=new StringBuilder(head);
  for(int i=0;i<shown.size();i++)all.append(i==0?"":between).append(cut(shown.get(i),share));
  return all.toString();
 }
 private static int length(List<String> items,int each){int n=0;for(String x:items)n+=cut(x,each).length();return n;}
 static long expiresTomorrow(long now){
  LocalDate tomorrow=Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate().plusDays(1);
  return tomorrow.atTime(23,59).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli();
 }

 /**
  * One card: {@code purpose} says what its body is for and {@code content} is the data it draws, besides the summary Home
  * gives every body. {@code content.state} is the publisher's own data, which Home reads back (FeedCard.state).
  */
 static JSONObject card(Context c,Design design,String purpose,String id,double rank,long now,long expires,String summary,JSONObject pin,JSONObject actions,JSONObject content)throws Exception{
  return new JSONObject().put("schema",SCHEMA).put("id",id)
   .put("source",new JSONObject().put("id","agent").put("app",c.getString(R.string.app_name)).put("package",c.getPackageName()).put("icon",ICON))
   .put("layout",new JSONObject().put("span","full").put("surface","card")).put("rank",rank).put("createdAt",now).put("expiresAt",expires).put("pinned",false)
   .put("summary",cut(summary,SUMMARY_LENGTH)).put("pin",pin)
   .put("ui",design.ui(purpose,content))
   .put("actions",actions);
 }
 static JSONObject action(String label,JSONObject intent)throws Exception{return new JSONObject().put("label",cut(label,32)).put("intent",intent);}
 /**
  * Collapses whitespace and keeps at most n UTF-16 units, ending in "…" when cut. The home feed counts its limits (pin label
  * 24, detail 32, button label 32, tag 24) in UTF-16 units, where an emoji takes two; a cut never splits one.
  */
 static String cut(String s,int n){
  s=s==null?"":s.replaceAll("\\s+"," ").trim();if(s.length()<=n)return s;
  int end=n-1;if(end>0&&Character.isHighSurrogate(s.charAt(end-1)))end--;
  return s.substring(0,end)+"…";
 }

 /** Publishes or replaces a card; returns the provider result. Throws when the home feed is not installed or rejects the card. */
 static JSONObject publish(Context c,JSONObject card)throws Exception{return call(c,"feed/publish",new JSONObject().put("card",card));}
 static JSONObject retract(Context c,String id)throws Exception{return call(c,"feed/retract",new JSONObject().put("id",id));}
 /**
  * The home feed's own view: visible cards and pins as summaries ({id, summary, actions:[{id,label}], …}), the ids the user
  * removed, and eventCursor. Feedback uses the durable /events stream, not a truncated snapshot log.
  */
 static JSONObject list(Context c)throws Exception{return call(c,"feed/list",new JSONObject());}
 /** Finite durable replay. A checkpoint is acknowledged only after every event is consumed successfully. */
 interface EventConsumer { void accept(JSONObject event)throws Exception; }
 static String events(Context c,String after,EventConsumer consume)throws Exception{
  Uri uri=Uri.parse("content://"+AUTHORITY+"/events").buildUpon()
   .appendQueryParameter("after",after).appendQueryParameter("follow","0").build();
  try(ParcelFileDescriptor fd=c.getContentResolver().openFileDescriptor(uri,"r")){
   if(fd==null)throw new IOException("home feed event stream did not open");
   try(BufferedReader input=new BufferedReader(new InputStreamReader(new ParcelFileDescriptor.AutoCloseInputStream(fd),StandardCharsets.UTF_8))){
    String line=input.readLine();if(line==null)throw new IOException("missing Feed ready frame");
    JSONObject ready=new JSONObject(line);
    if(!ready.optString("type").equals("ready")||!ready.optString("schema").equals("taku.feed-event-stream/1")||ready.optBoolean("follow"))throw new IOException("invalid Feed ready frame");
    String through=ready.getString("through"),checkpoint=null;
    while((line=input.readLine())!=null){
     JSONObject frame=new JSONObject(line);String type=frame.optString("type");
     if(type.equals("event")&&checkpoint==null)consume.accept(frame);
     else if(type.equals("checkpoint")&&checkpoint==null&&through.equals(frame.optString("through")))checkpoint=through;
     else throw new IOException("invalid Feed event frame");
    }
    fd.checkError();
    if(checkpoint==null)throw new IOException("Feed replay disconnected before checkpoint");
    return checkpoint;
   }
  }
 }
 /** One call to the home feed; throws {@link Refused} for its error codes and anything else when it did not answer. */
 interface Home{JSONObject call(String method,JSONObject arg)throws Exception;}
 /**
  * Publishes each of these cards that is on Home again without a designed body. One the user removed stays removed, and one
  * that is gone stays gone. Returns whether Home answered for every card that may still be shown.
  * @param gate asked for each card immediately before it is published
  */
 static boolean undesign(Iterable<String> ids,Design off,Home home,java.util.function.Function<String,OutgoingGate.Verdict> gate){
  boolean answered=true;
  for(String id:ids){
   try{
    JSONObject card=home.call("feed/get",new JSONObject().put("id",id)).getJSONObject("card"),ui=card.getJSONObject("ui");
    if(ui.optString("body").equals("summary"))continue;
    JSONObject plain=new JSONObject().put("card",card.put("ui",off.ui("",ui.optJSONObject("params")))).put("unlessRemovedSince",0);
    switch(gate.apply(id)){
     case LOCKED -> answered=false;
     case CANCELLED -> { }   // On its way off Home.
     // Refused with CARD_REMOVED for a card the user has removed, whenever that was.
     case SEND -> home.call("feed/publish",plain);
    }
   }catch(Refused no){android.util.Log.i("TakuMemory","Home card "+id+" was not published without its body: "+no.code);}
   catch(Exception later){answered=false;}
  }
  return answered;
 }
 static JSONObject call(Context c,String method,JSONObject arg)throws Exception{
  Bundle b;try{b=c.getContentResolver().call(Uri.parse("content://"+AUTHORITY),method,arg.toString(),null);}catch(IllegalArgumentException missing){throw new IOException("home feed not installed");}
  if(b==null)throw new IOException("home feed did not answer");
  JSONObject r=new JSONObject(b.getString("result","{}"));
  if(!r.optBoolean("ok"))throw new Refused(r.optString("code","ERROR"),r.optString("message"));
  return r.optJSONObject("result")==null?new JSONObject():r.getJSONObject("result");
 }
 /** Refusal codes meaning the card is not there (any more) or is not one an agent published. */
 static boolean gone(Refused r){return r.code.equals("NOT_FOUND")||r.code.equals("NOT_AGENT_CARD");}
 /** The home feed answered with an error code; it did not add or change a card. */
 static final class Refused extends IOException{final String code;Refused(String code,String message){super(code+": "+message);this.code=code;}}
}

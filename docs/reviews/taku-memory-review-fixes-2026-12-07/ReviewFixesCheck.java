package org.agentos.memory;

import org.json.*;
import java.time.LocalDate;
import java.util.*;

/**
 * JVM check of the memory review fixes that need no Android runtime: language detection, English dates and times, word
 * overlap, the card's language rules, short conversation turns and the terms used for Taku's replies. Each case is one of
 * the reviewer's examples or its counterpart. Run with the real org.json ahead of android.jar on the class path.
 */
public final class ReviewFixesCheck {
 static int n;
 static void check(boolean ok,String what){n++;if(!ok)throw new AssertionError(what);System.out.println("ok  "+what);}
 static Set<String> lang(String s){return Lang.of(s);}
 static int at(String msg){int[] s=Proactive.slot(msg);return s==null?-1:s[0]+90;}

 public static void main(String[] a)throws Exception{
  // Language: ordinary English is English, a name or a symbol in another script does not make text unsupported.
  for(String en:new String[]{"Standup 9 am","Call Mom 10 am","Buy Mi Band strap","La Piazza dinner Friday","Nguyễn Văn Anh birthday Dec 5","Café meeting at noon","Meeting with Иван tomorrow"})
   check(lang(en).equals(Set.of("en"))&&Lang.covered(en),"English: "+en);
  check(lang("明天 9 am 开会").equals(Set.of("zh","en")),"Chinese with an English time is Chinese and English");
  check(lang("β版测试").equals(Set.of("zh"))&&lang("10μg").equals(Set.of("en")),"one Greek letter beside Chinese or Latin is not Greek");
  check(lang("我的の小店").equals(Set.of("zh")),"one kana in Chinese is not Japanese");
  check(lang("東京駅で会いましょう").equals(Set.of("ja")),"Japanese is still Japanese");
  check(lang("¿Cuándo es la reunión de mañana?").equals(Set.of("es"))&&!Lang.covered("¿Cuándo es la reunión de mañana?"),"Spanish is still Spanish, and not covered");
  check(lang("Termin mit Anna und Paul morgen").equals(Set.of("de")),"German is still German");
  check(!Lang.covered("Встреча завтра в десять"),"Russian text is still unsupported");

  // Times: English evening hours with no am/pm, and an explicit time anywhere in the message.
  check(at("dinner at 8")==20*60,"\"dinner at 8\" is 20:00");
  check(at("drinks at 9 tonight")==21*60,"\"drinks at 9 tonight\" is 21:00");
  check(at("Leave at 6, dinner 7pm")==19*60,"the explicit 7pm wins over \"at 6\"");
  check(at("dinner 8:30")==20*60+30,"\"dinner 8:30\" is 20:30");
  check(at("breakfast at 9 before the afternoon meeting")==9*60,"a morning word keeps 9 in the morning");
  check(at("晚饭8:30")==20*60+30&&at("上午9点")==9*60,"Chinese times: 晚饭8:30 is 20:30, 上午9点 stays 9:00");

  // Dates: ordinary phrases are not dates.
  LocalDate today=LocalDate.of(2026,12,7);
  for(String no:new String[]{"Dinner for 4 may be too many","Lunch with Jan 5 of us","Meet on the 3rd floor","my 2nd attempt","C'mon, let's go"})
   check(Proactive.mentionedDays(no,today).isEmpty()&&Recall.dayOffsets(no,today).isEmpty(),"no date in: "+no);
  check(Proactive.mentionedDays("Let's meet on the 15th",today).contains(LocalDate.of(2026,12,15)),"\"on the 15th\" is the 15th");
  check(Proactive.mentionedDays("Dinner on May 4",today).contains(LocalDate.of(2027,5,4))&&Recall.dayOffsets("Dinner on May 4",today).size()==1,"\"May 4\" is a date");
  check(Proactive.mentionedDays("Monday works",today).contains(LocalDate.of(2026,12,7))||Proactive.mentionedDays("Monday works",today).contains(LocalDate.of(2026,12,14)),"\"Monday\" is a day");

  // Overlap: English words whole, Chinese pieces anywhere.
  check(Proactive.overlap(Set.of("art"),"start the parties")==0&&Proactive.overlap(Set.of("art"),"Art class on Friday")==1,"\"art\" is not in \"start\"");
  check(Proactive.overlap(Set.of("car"),"birthday card")==0&&Proactive.overlap(Set.of("牙医"),"周五看牙医")==1,"\"car\" is not in \"card\"; 牙医 still matches");

  // Card: applies, names and relations pass the same language rules as the item.
  JSONObject card=new JSONObject()
   .put("me",new JSONArray().put(new JSONObject().put("item","Prefers quiet restaurants").put("applies","cuando habla de su familia")))
   .put("people",new JSONArray()
    .put(new JSONObject().put("name","김민준").put("relation","friend"))
    .put(new JSONObject().put("name","Ana").put("relation","hermana de mi madre"))
    .put(new JSONObject().put("name","Lily").put("relation","colleague")));
  JSONObject clean=Privacy.cleanProfile(card,today,null);
  check(clean.getJSONArray("me").length()==1&&!clean.getJSONArray("me").getJSONObject(0).has("applies"),"a Spanish applies is left out of the card");
  JSONArray ps=clean.getJSONArray("people");
  check(ps.length()==2&&ps.getJSONObject(0).getString("name").equals("Ana")&&!ps.getJSONObject(0).has("relation")&&ps.getJSONObject(1).getString("relation").equals("colleague"),"a name in an unsupported script is left out, a Spanish relation is removed");

  // Short conversation turns: Chinese statements are kept.
  check(!Lang.tooShort("我对花生过敏")&&!Lang.tooShort("我住在杭州")&&!Lang.tooShort("I'm vegan"),"short statements are kept");
  check(Lang.tooShort("好的")&&Lang.tooShort("ok")&&Lang.tooShort("thx!"),"acknowledgements are still dropped");

  // Taku's replies: the words that asked about Taku are not required in the reply.
  List<String> terms=Recall.takuTerms("What was the name of the deli you recommended near the Vatican?");
  check(terms.equals(List.of("deli","vatican")),"reply terms are "+terms);
  check(Recall.takuTerms("what did you say").isEmpty(),"a question with nothing but the ask leaves the reply list to vectors");

  System.out.println("ReviewFixesCheck: "+n+" checks passed");
 }
}

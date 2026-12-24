package org.agentos.memory;

import android.content.Context;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import org.json.JSONObject;
import static org.agentos.memory.FeedCards.*;

/** Home gets times and an opaque route. The private quote is read only in the detail view. */
final class ConflictPresentation {
    // A notification can arrive with no localized Activity attached.
    private static Context localized(Context c){
        var locales=c.getSystemService(android.app.LocaleManager.class).getApplicationLocales();
        if(locales.isEmpty())return c;
        var config=new android.content.res.Configuration();
        config.setLocales(locales);
        return c.createConfigurationContext(config);
    }

    static String range(Context c,ScheduleMemory.Slot slot,ZoneId zone){
        Locale locale=c.getResources().getConfiguration().getLocales().get(0);
        var start=Instant.ofEpochMilli(slot.start()).atZone(zone);
        var end=Instant.ofEpochMilli(slot.end()).atZone(zone);
        boolean year=start.getYear()!=end.getYear() || start.getYear()!=java.time.Year.now(zone).getValue();
        String pattern="zh".equals(locale.getLanguage())
                ? (year?"uuuu年M月d日 HH:mm":"M月d日 HH:mm")
                : (year?"MMM d, uuuu HH:mm":"MMM d, HH:mm");
        var date=DateTimeFormatter.ofPattern(pattern,locale);
        var time=DateTimeFormatter.ofPattern("HH:mm",locale);
        boolean sameDay=start.toLocalDate().equals(end.toLocalDate());
        boolean offsets=!start.getOffset().equals(end.getOffset())
                || zone.getRules().getValidOffsets(start.toLocalDateTime()).size()>1
                || zone.getRules().getValidOffsets(end.toLocalDateTime()).size()>1;
        String a=date.format(start),b=(sameDay?time:date).format(end);
        if(offsets){
            var offset=DateTimeFormatter.ofPattern("'UTC'xxx",Locale.ROOT);
            return a+" "+offset.format(start)+" – "+b+" "+offset.format(end);
        }
        return a+" – "+b;
    }

    static String draft(Context c,InvitationConflicts.Conflict match){
        c=localized(c);
        var invite=match.invite().time();
        return c.getString(R.string.conflict_message,range(c,invite,invite.zone())+" ("+invite.zone().getId()+")");
    }

    static String overlap(Context c,long minutes){
        return c.getString(R.string.conflict_minutes,minutes);
    }

    private static JSONObject route(Context c,ConflictCards.Item item,String label,String page) throws Exception {
        String uri="taku-memory://conflict/"+item.id()+"/"+item.revision()+"/"+page;
        return action(label,new JSONObject().put("type","open-app").put("package",c.getPackageName()).put("uri",uri));
    }

    static JSONObject card(Context c,ConflictCards.Group group,String revision) throws Exception {
        c=localized(c);
        var item=group.first();
        var match=item.match();
        long now=match.invite().observedAt();
        var zone=match.invite().time().zone();
        String zoneLabel=zone.getId();
        String title=c.getString(R.string.conflict_title);
        String duration=overlap(c,group.minutes());
        String incoming=range(c,match.invite().time(),zone);
        String existing=group.items().size()==1
                ?c.getString(R.string.conflict_plan,range(c,match.plan().slot(),zone),zoneLabel)
                :c.getString(R.string.conflict_multiple,group.items().size(),zoneLabel);
        String view=c.getString(R.string.conflict_view),reply=c.getString(R.string.conflict_draft);
        JSONObject elements=new JSONObject()
                .put("header",node("AppHeader",new JSONObject().put("icon",ICON).put("title",title).put("trailing",cut(duration,16))))
                .put("invite",node("Text",new JSONObject().put("text",c.getString(R.string.conflict_invite,incoming))
                        .put("tone","primary").put("variant","body-lg-medium")))
                .put("plan",node("Text",new JSONObject().put("text",existing)
                        .put("tone","secondary").put("variant","body-md")))
                .put("detail",button(view,"secondary",false,"detail"))
                .put("draft",button(reply,"primary",true,"draft"))
                .put("buttons",node("Row",new JSONObject().put("gap",8),"detail","draft"))
                .put("card",node("Column",new JSONObject().put("gap",12),"header","invite","plan","buttons"));
        JSONObject actions=new JSONObject().put("detail",route(c,item,view,"detail")).put("draft",route(c,item,reply,"draft"));
        JSONObject pin=new JSONObject().put("label",cut(title,24)).put("detail",cut(incoming,32))
                .put("icon",new JSONObject().put("kind","image").put("src",ICON));
        var state=new JSONObject().put("groupRevision",revision).put("decisionCount",group.items().size())
                .put("decisions",new org.json.JSONArray().put(item.ref()));
        return FeedCards.card(c,group.cardId(),rank(RANK_CLASH,now),now,group.expiresAt(),
                title+" · "+incoming+" ("+zoneLabel+") · "+duration,pin,elements,state,actions);
    }
}

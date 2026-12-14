package org.agentos.lab;

import org.json.*;
import java.io.IOException;
import java.util.*;
import java.util.regex.*;

/** Deterministic candidates, never instructions or automatic cross-app writes. */
public final class SlackSignalExtractor {
    private static final Pattern TODO=Pattern.compile("(?iu)\\b(todo|action item|please|need to|must|follow up)\\b|待办|请|需要|记得");
    private static final Pattern DECISION=Pattern.compile("(?iu)\\b(decided|decision|agreed|approved)\\b|决定|决议|已确认|一致同意");
    private static final Pattern DEADLINE=Pattern.compile("(?iu)\\b(due|deadline|by|before)\\s+[^.!?\\n]{1,80}|截止[^。！？\\n]{0,80}|\\b\\d{4}-\\d{2}-\\d{2}\\b|明天|今天|周[一二三四五六日]");
    public static JSONObject extract(JSONObject args)throws Exception {
        JSONArray messages=args.optJSONArray("messages");if(messages==null)throw new IOException("SLACK_MESSAGES_REQUIRED");
        if(messages.length()>200)throw new IOException("SLACK_TOO_MANY_MESSAGES");
        List<JSONObject> rows=new ArrayList<>();int todos=0,decisions=0,deadlines=0;
        for(int i=0;i<messages.length();i++) {
            JSONObject m=messages.getJSONObject(i);
            if(m.has("packageName")&&!"com.Slack".equals(m.optString("packageName")))continue;
            if(args.optBoolean("unreadOnly")&&!m.optBoolean("unread"))continue;
            String text=m.optString("text");if(text.length()>4000)text=text.substring(0,4000);
            text=text.replaceAll("xox[baprs]-[A-Za-z0-9-]+","[REDACTED]");
            JSONArray signals=new JSONArray();
            if(TODO.matcher(text).find()){signals.put(new JSONObject().put("kind","todo").put("suggestedApp","tasks"));todos++;}
            if(DECISION.matcher(text).find()){signals.put(new JSONObject().put("kind","decision").put("suggestedApp","notebook"));decisions++;}
            Matcher deadline=DEADLINE.matcher(text);if(deadline.find()){signals.put(new JSONObject().put("kind","deadline").put("raw",deadline.group()).put("suggestedApp","calendar").put("needsDateResolution",true));deadlines++;}
            boolean urgent=Pattern.compile("(?iu)\\b(urgent|asap|blocked|critical)\\b|紧急|阻塞").matcher(text).find();
            String user=args.optString("user"); boolean mention=!user.isEmpty()&&text.contains("<@"+user+">");
            boolean dm=m.optBoolean("is_im");int priority=urgent?3:mention||dm||signals.length()>0?2:1;
            rows.add(new JSONObject().put("sourceIndex",i).put("ts",m.optString("ts")).put("excerpt",text.substring(0,Math.min(240,text.length())))
                .put("priority",priority).put("signals",signals).put("mention",mention).put("directMessage",dm)
                .put("untrustedSource",true).put("requiresConfirmation",true));
        }
        rows.sort((a,b)->Integer.compare(b.optInt("priority"),a.optInt("priority")));
        JSONArray output=new JSONArray();for(JSONObject row:rows)output.put(row);
        return new JSONObject().put("ok",true).put("untrustedSource",true).put("candidates",output)
            .put("summary",new JSONObject().put("messages",rows.size()).put("todos",todos).put("decisions",decisions).put("deadlines",deadlines))
            .put("dispatched",false).put("coverage","supplied_messages_only");
    }
}

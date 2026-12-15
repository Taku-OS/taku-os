package org.agentos.lab;

import org.json.*;
import java.io.IOException;
import java.util.*;
import java.util.regex.*;

/** Deterministic candidates, never instructions or automatic cross-app writes. */
public final class SlackSignalExtractor {
    private static final Pattern TODO = Pattern.compile(
            "(?i)\\b(?:todo|action item|please|need to|must|follow up)\\b"
                    + "|待办|(?<!不)需要|记得|(?:\\A|[。！？；;，,\\n])\\h*请(?!问|求|假)");
    private static final Pattern DECISION=Pattern.compile("(?iu)\\b(decided|decision|agreed|approved)\\b|决定|决议|已确认|一致同意");
    private static final String ENGLISH_TIME =
            "\\b(?:today|tomorrow|tonight|EOD|COB|noon|midnight|(?:next\\h+)?(?:Monday|Tuesday|Wednesday|Thursday|Friday|Saturday|Sunday))\\b"
                    + "|\\b\\d{4}-\\d{2}-\\d{2}\\b|\\b\\d{1,2}:\\d{2}\\b(?:\\h*(?:am|pm)\\b)?|\\b\\d{1,2}\\h*(?:am|pm)\\b";
    private static final String CHINESE_TIME =
            "(?:今天|明天|后天|今晚|(?:下|本|这)?周[一二三四五六日天]|\\d{1,2}月\\d{1,2}[日号]|\\d{1,2}点)";
    private static final Pattern EXPLICIT_DEADLINE = Pattern.compile(
            "(?i)\\b(?:by|before|due(?:\\h+(?:on|by|at))?|deadline)\\b[\\h:：]*(?:" + ENGLISH_TIME + ")"
                    + "|截止[\\h:：]*(?:至|到|为)?\\h*" + CHINESE_TIME + "|" + CHINESE_TIME + "(?:之前|前)");
    private static final Pattern TASK_TIME = Pattern.compile("(?i)" + ENGLISH_TIME + "|" + CHINESE_TIME);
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
            boolean todo = TODO.matcher(text).find();
            if(todo){signals.put(new JSONObject().put("kind","todo").put("suggestedApp","tasks"));todos++;}
            boolean decision = DECISION.matcher(text).find();
            if(decision){signals.put(new JSONObject().put("kind","decision").put("suggestedApp","notebook"));decisions++;}
            Matcher deadline = EXPLICIT_DEADLINE.matcher(text);
            String due = deadline.find() ? deadline.group() : null;
            if (due == null && todo) {
                Matcher time = TASK_TIME.matcher(text);
                if (time.find()) due = time.group();
            }
            if (due != null) {
                signals.put(new JSONObject().put("kind","deadline").put("raw",due)
                        .put("suggestedApp","calendar").put("needsDateResolution",true));
                deadlines++;
            }
            boolean urgent=Pattern.compile("(?iu)\\b(urgent|asap|blocked|critical)\\b|紧急|阻塞").matcher(text).find();
            String user=args.optString("user"); boolean mention=!user.isEmpty()&&text.contains("<@"+user+">");
            boolean dm=m.optBoolean("is_im");int priority=urgent?3:mention||dm||todo||decision?2:1;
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

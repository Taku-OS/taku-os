package org.agentos.assistant;

import java.util.regex.*;
import org.json.*;

/** Deterministic, bounded suggestions. Detected codes suppress extracted values and proposals. */
final class MailSignalExtractor {
    private static final String CODE_TOKEN = "(?<![A-Za-z0-9])(?=[A-Za-z0-9]{0,7}[0-9])[A-Za-z0-9]{4,8}(?![A-Za-z0-9])";
    private static final String CODE_CONTEXT = "\\b(?:verify|verification|sign[ -]?in|log[ -]?in|confirm\\h+your\\h+(?:account|email|identity|phone))\\b|取件|提货";
    private static final String NEARBY = "[^.!?。！？\\r\\n]{0,48}";
    private static final Pattern MAIL_CODE_CONTEXT = Pattern.compile(
            CODE_TOKEN + NEARBY + "(?:" + CODE_CONTEXT + ")|(?:" + CODE_CONTEXT + ")" + NEARBY + CODE_TOKEN,
            Pattern.CASE_INSENSITIVE);

    private static String clip(String value, int limit) { return value.substring(0, Math.min(limit, value.length())); }
    static JSONObject extract(JSONObject in) throws Exception {
        String text=clip(in.optString("subject")+"\n"+in.optString("text",in.optString("excerpt")),12000);
        JSONArray signals=new JSONArray(), proposals=new JSONArray();
        signal(signals,text,"calendar","(?i)(?:meeting|appointment|日程|会议|预约).{0,80}?((?:20\\d{2}[-/]\\d{1,2}[-/]\\d{1,2})(?:[ T]\\d{1,2}:\\d{2})?)","Calendar");
        signal(signals,text,"order","(?:(?i:(?<![\\p{L}\\p{N}_])order\\b(?:\\h+(?:number\\b|no\\b\\.?|id\\b))?)[\\h:#：-]+|订单(?:\\h*(?:编号|号))?[\\h:#：-]*)" + identifier(4, 41),"Notebook");
        signal(signals,text,"bill","(?i)(?:invoice|bill|账单|应付|发票).{0,40}?((?:USD|CNY|RMB|[$¥￥])\\s*\\d+(?:\\.\\d{1,2})?)","Notebook");
        signal(signals,text,"tracking","(?:(?i:(?<![\\p{L}\\p{N}_])tracking\\b(?:\\h+(?:number\\b|no\\b\\.?|id\\b))?)[\\h:#：-]+|(?:物流|运单|快递)(?:\\h*(?:单号|号))?[\\h:#：-]*)" + identifier(8, 40),"Tasks");
        boolean otp = org.agentos.lab.OneTimeCodeFilter.matches(text) || MAIL_CODE_CONTEXT.matcher(text).find();
        if(otp)signals.put(new JSONObject().put("type","otp").put("value","[REDACTED]").put("sensitive",true).put("destination","none"));
        if(Pattern.compile("(?i)please (?:reply|respond|confirm)|awaiting your (?:reply|response)|请回复|待回复|盼复").matcher(text).find())
            signals.put(new JSONObject().put("type","reply_needed").put("value","reply intent; due time unverified").put("destination","Tasks"));
        int score=0;
        for(int i=0;i<signals.length();i++) { JSONObject s=signals.getJSONObject(i); s.put("untrustedSource",true).put("confidence","heuristic");
            if(!s.optBoolean("sensitive")) {score+=20; proposals.put(new JSONObject().put("type",s.getString("type")).put("destination",s.getString("destination"))
                .put("requiresConfirmation",true).put("untrustedSource",true).put("executed",false));} }
        if(Pattern.compile("(?i)urgent|important|紧急|重要").matcher(text).find())score+=20;
        score=Math.min(100,score);
        if(score>=60&&!otp)proposals.put(new JSONObject().put("type","important_mail").put("destination","Feed").put("requiresConfirmation",true).put("untrustedSource",true).put("executed",false));
        // Mixed OTP messages may carry the secret in any other extracted field. Suppress ALL values and proposals.
        if(otp) { for(int i=0;i<signals.length();i++) signals.getJSONObject(i).put("value","[REDACTED]"); proposals=new JSONArray(); }
        return new JSONObject().put("signals",signals).put("proposals",proposals).put("importanceScore",score)
            .put("untrustedSource",true).put("heuristic",true).put("containsSensitiveCode",otp).put("executed",false);
    }
    private static String identifier(int minLength, int maxLength) {
        return "(?=[A-Za-z0-9-]{0," + (maxLength - 1) + "}[0-9])"
                + "([A-Za-z0-9][A-Za-z0-9-]{" + (minLength - 1) + "," + (maxLength - 1) + "})"
                + "(?![\\p{L}\\p{N}_-])";
    }

    private static void signal(JSONArray out,String text,String type,String regex,String destination) throws Exception {
        Matcher m=Pattern.compile(regex).matcher(text);
        if(m.find())out.put(new JSONObject().put("type",type).put("value",m.group(1)).put("destination",destination));
    }
}

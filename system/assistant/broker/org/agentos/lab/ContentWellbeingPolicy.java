package org.agentos.lab;

import org.json.JSONObject;

/** Pure policy: actual usage enters via the Android adapter, never through agent arguments. */
public final class ContentWellbeingPolicy {
    public static boolean observation(JSONObject in) {
        return in!=null && "evaluate".equals(in.optString("action"));
    }
    public static void gate(String mode, boolean confirmed) {
        if(!"ask".equals(mode) && !"full".equals(mode)) throw new SecurityException("CONTENT_BUDGET_READ_ONLY");
        if(!confirmed) throw new SecurityException("CONTENT_BUDGET_CONFIRMATION_REQUIRED");
    }
    public static JSONObject budget(JSONObject in) throws Exception {
        return new JSONObject().put("packageName",ContentSignals.usagePackage(in))
            .put("dailyLimitMinutes",ContentSignals.number(in,"dailyLimitMinutes",1,1440))
            .put("warnAtPercent",in.has("warnAtPercent")?ContentSignals.number(in,"warnAtPercent",1,99):80);
    }
    public static JSONObject evaluate(JSONObject budget, JSONObject usage,long now) throws Exception {
        long limit=budget.getLong("dailyLimitMinutes")*60_000L,used=usage.getLong("foregroundMs");
        long warning=limit*budget.getLong("warnAtPercent")/100;
        JSONObject input=new JSONObject().put("packageName",budget.getString("packageName")).put("usage",usage)
            .put("policy",new JSONObject().put("userRuleRef","app-budget:"+budget.getString("revision"))
                .put("windowBudgetMs",used>=limit?limit:warning));
        JSONObject assessment=ContentSignals.budget(input,now);
        String state=used>=limit?"limit_reached":used>=warning?"warning_80":"within_budget";
        return new JSONObject().put("packageName",budget.getString("packageName")).put("revision",budget.getString("revision"))
            .put("usedMinutes",used/60000.0).put("limitMinutes",limit/60000.0).put("percentUsed",used*100.0/limit)
            .put("foregroundMs",used).put("state",state)
            .put("warnAtPercent",budget.getInt("warnAtPercent"))
            .put("coverage",usage.getString("coverage")).put("usage",usage).put("assessment",assessment).put("eventInput",input)
            .put("actionsPerformed",false).put("requiresConfirmation",true);
    }
}

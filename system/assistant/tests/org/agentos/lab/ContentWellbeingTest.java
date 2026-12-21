package org.agentos.lab;

import java.nio.file.Files;
import org.json.JSONObject;

public final class ContentWellbeingTest {
    static int checks;
    static final long NOW=ContentSignalsTest.NOW;
    static final String PKG="com.instagram.android";
    interface Run {void run() throws Exception;}
    static void check(boolean value,String label) {checks++;if(!value)throw new AssertionError(label);}
    static void fails(String code,Run run) throws Exception {
        try {run.run();}catch(Exception error) {check(error.getMessage()!=null&&error.getMessage().startsWith(code),"expected "+code+", got "+error);return;}
        throw new AssertionError("expected "+code);
    }
    static JSONObject request(String action) {return new JSONObject().put("action",action).put("packageName",PKG);}
    static JSONObject config() {return request("set_budget").put("dailyLimitMinutes",30);}
    static JSONObject usage(long ms) {return new JSONObject().put("packageName",PKG).put("from",NOW-4*3_600_000L).put("to",NOW)
        .put("foregroundMs",ms).put("sessionMs",ms).put("coverage","lower_bound");}
    public static void main(String[] args) throws Exception {
        budgets();
        System.out.println("ContentWellbeingTest: "+checks+" checks passed");
    }
    static void budgets() throws Exception {
        java.io.File dir=Files.createTempDirectory("budget-host-").toFile();
        try {
            AppBudgetStore store=new AppBudgetStore(dir);
            for(String action:new String[]{"set_budget","clear_budget","snooze","register_budget_trigger","pause_app","resume_app"}) {
                fails("CONTENT_BUDGET_READ_ONLY",()->store.change(config().put("action",action),"readOnly",true,NOW));
                fails("CONTENT_BUDGET_CONFIRMATION_REQUIRED",()->store.change(config().put("action",action),"full",false,NOW));
            }
            fails("CONTENT_BUDGET_READ_ONLY",()->store.change(config(),"unknown",true,NOW));
            fails("BUDGET_NOT_FOUND",()->store.get(PKG));
            JSONObject row=store.change(config(),"full",true,NOW);
            check(row.getInt("warnAtPercent")==80,"default warning");
            check(new AppBudgetStore(dir).get(PKG).getInt("dailyLimitMinutes")==30,"restart persistence");
            check(dir.list().length==1,"atomic temp cleaned up");
            for(long ms:new long[]{0,1_439_999,1_440_000,1_799_999,1_800_000,1_830_001}) {
                JSONObject value=ContentWellbeingPolicy.evaluate(row,usage(ms),NOW);
                String state=ms>=1_800_000?"limit_reached":ms>=1_440_000?"warning_80":"within_budget";
                check(value.getString("state").equals(state),"threshold "+ms);
                check(value.getDouble("usedMinutes")==ms/60000.0,"no minute rounding");
                check(value.getDouble("percentUsed")==ms*100.0/1_800_000,"exact ratio");
                check(value.getString("coverage").equals("lower_bound"),"coverage honest");
            }
            for (String action:new String[]{"snooze","resume_app","pause_app","register_budget_trigger","go_home","show_reminder"}) {
                fails("BUDGET_ACTION_INVALID",()->store.change(request(action),"full",true,NOW));
            }
            fails("CONTENT_FIELD_INVALID:dailyLimitMinutes",()->store.change(config().put("dailyLimitMinutes",0),"ask",true,NOW));
            fails("CONTENT_FIELD_INVALID:warnAtPercent",()->store.change(config().put("warnAtPercent",100),"ask",true,NOW));
            fails("INVALID_APP_PACKAGE",()->store.change(config().put("packageName","com..other"),"ask",true,NOW));
            fails("BUDGET_REVISION_CHANGED",()->store.change(request("clear_budget").put("expectedRevision","old"),"ask",true,NOW));
            check(store.get(PKG).getString("revision").equals(row.getString("revision")),"invalid requests preserve original setting");
            String other="com.google.android.youtube";
            JSONObject second=store.change(config().put("packageName",other).put("dailyLimitMinutes",10),"ask",true,NOW);
            check(ContentWellbeingPolicy.evaluate(second,usage(600_000).put("packageName",other),NOW)
                .getString("state").equals("limit_reached"),"another app has its own limit");
            fails("CONTENT_USAGE_PACKAGE_MISMATCH",()->ContentWellbeingPolicy.evaluate(second,usage(600_000),NOW));
            fails("BUDGET_REVISION_CHANGED",()->store.change(request("clear_budget")
                .put("packageName",other).put("expectedRevision",row.getString("revision")),"ask",true,NOW));
            JSONObject low=store.change(config().put("dailyLimitMinutes",5),"ask",true,NOW);
            JSONObject reached=ContentWellbeingPolicy.evaluate(low,usage(309660),NOW);
            check(reached.getString("state").equals("limit_reached"),"over limit");
            check(reached.getDouble("percentUsed")==103.22,"exact percent");
            check(store.change(request("clear_budget"),"ask",true,NOW).getBoolean("cleared"),"clear");
            fails("BUDGET_NOT_FOUND",()->new AppBudgetStore(dir).get(PKG));
            check(new AppBudgetStore(dir).get(other).getString("revision").equals(second.getString("revision")),
                "editing and clearing one app leaves the other intact");
            Files.write(new java.io.File(dir,"app-budgets.json").toPath(),"broken".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            boolean corrupt=false;try {store.get(PKG);}catch(org.json.JSONException expected){corrupt=true;}
            check(corrupt,"corrupt storage does not silently reset budgets");
        } finally {for(java.io.File file:dir.listFiles())Files.delete(file.toPath());Files.delete(dir.toPath());}
    }
}

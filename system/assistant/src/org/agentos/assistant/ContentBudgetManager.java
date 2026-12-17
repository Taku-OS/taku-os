package org.agentos.assistant;

import android.content.Context;
import java.time.Instant;
import java.time.ZoneId;
import org.agentos.lab.AppBudgetStore;
import org.agentos.lab.AppUsageProbe;
import org.agentos.lab.ContentWellbeingPolicy;
import org.json.JSONObject;

/** Android adapter. The limit is read and updated only on demand. */
public final class ContentBudgetManager {
    static AppBudgetStore store(Context context) { return new AppBudgetStore(context.getFilesDir()); }
    public static synchronized JSONObject execute(Context context,JSONObject in) throws Exception {
        String action=in.getString("action"),mode=in.optString("permissionMode","readOnly");
        boolean confirmed=Boolean.TRUE.equals(in.opt("confirmed"));
        AppBudgetStore store=store(context); long now=System.currentTimeMillis();
        String pkg=in.getString("packageName");
        if("evaluate".equals(action))return evaluate(context,store.get(pkg),now);
        ContentWellbeingPolicy.gate(mode,confirmed);
        if("set_budget".equals(action))context.getPackageManager().getPackageInfo(pkg,0);
        return store.change(in,mode,confirmed,now);
    }
    private static JSONObject evaluate(Context context,JSONObject row,long now) throws Exception {
        ZoneId zone=ZoneId.systemDefault();
        long from=Instant.ofEpochMilli(now).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli();
        int user=(Integer)Class.forName("android.app.ActivityManager").getMethod("getCurrentUser").invoke(null);
        int contextUser=context.getApplicationInfo().uid/100000;
        if(contextUser!=user)throw new SecurityException("USAGE_CURRENT_USER_ONLY");
        JSONObject usage=AppUsageProbe.readContext(context,user,row.getString("packageName"),from,now);
        return ContentWellbeingPolicy.evaluate(row,usage,now).put("timeZone",zone.getId()).put("from",from).put("to",now).put("systemSuspended",context.getPackageManager().isPackageSuspended(row.getString("packageName")));
    }
}

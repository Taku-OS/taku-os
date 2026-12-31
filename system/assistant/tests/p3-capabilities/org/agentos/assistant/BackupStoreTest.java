package org.agentos.assistant;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.agentos.lab.SensitiveActionConfirmation;
import org.json.JSONObject;

public final class BackupStoreTest {
    private static int checks, sequence;
    private static final String TRANSPORT = "com.stevesoltys.seedvault/.transport.ConfigurableBackupTransport";
    private static void check(boolean ok, String message) { checks++; if (!ok) throw new AssertionError(message); }
    private static final class Fake implements BackupStore.Source {
        Boolean enabled = true, restore = true; String transport = TRANSPORT, scope; int reads, writes; boolean refused;
        public BackupStore.State state() { reads++; return new BackupStore.State(enabled,restore,transport,List.of(TRANSPORT,"person@example.com","Google: secret"),true); }
        public JSONObject seedvault() throws Exception { return new JSONObject().put("installed",true).put("enabled",true).put("packageName","com.stevesoltys.seedvault").put("versionName","1").put("versionCode",1); }
        public void trigger(String scope) { writes++; this.scope=scope; if(refused)throw new SecurityException("private destination person@example.com"); }
    }
    private static JSONObject approved(String scope) throws Exception {
        String key="backup-"+(++sequence),thread="thread",turn="turn";
        JSONObject args=new JSONObject().put("action","trigger_backup").put("scope",scope).put("activeTransport",TRANSPORT);
        String decision=UiConfirmationVouchers.phoneApprovalDecision(new JSONObject().put("tool","taku_phone.backup").put("arguments",args));
        check(decision.equals(SensitiveActionConfirmation.backupTriggerDecision(scope,TRANSPORT)),"UI and provider decision identical");
        args.remove("action");
        return args.put("confirmation",new JSONObject().put("key",key).put("threadId",thread).put("turnId",turn)
                .put("voucher",UiConfirmationVouchers.issue(key,thread,turn,decision)));
    }
    private static void fails(Fake source, String code, JSONObject args) throws Exception {
        try { BackupStore.call(source,"trigger_backup",args); throw new AssertionError("Expected "+code); }
        catch(IllegalStateException|IllegalArgumentException e){check(e.getMessage().equals(code),e.toString());}
    }
    public static void main(String[] unused) throws Exception {
        Fake source=new Fake(); JSONObject status=BackupStore.call(source,"status",new JSONObject());
        check(source.writes==0 && status.getBoolean("backupEnabled") && status.getBoolean("autoRestoreEnabled"),"Status reads only");
        check(!status.toString().contains("person@example.com") && !status.toString().contains("Google:") && status.getJSONArray("availableTransports").length()==1,"No destinations or PII");
        check(status.getJSONObject("seedvault").getBoolean("isActiveTransport") && status.isNull("lastBackupMs") && status.has("lastBackupReason"),"Seedvault and unavailable timestamp");
        source.enabled=null; source.restore=null; source.transport="private@example.com";
        status=BackupStore.call(source,"status",new JSONObject());
        check(status.isNull("backupEnabled")&&status.isNull("autoRestoreEnabled")&&status.isNull("activeTransport"),"Unknown state not assumed");
        source.transport="com.stevesoltys.seedvault.evil/.Transport";
        check(!BackupStore.call(source,"status",new JSONObject()).getJSONObject("seedvault").getBoolean("isActiveTransport"),"Lookalike package is not Seedvault");
        source=new Fake();
        JSONObject frozen=BackupStore.call(source,"resolve_action",new JSONObject());
        check(frozen.getString("scope").equals("all")&&frozen.getString("activeTransport").equals(TRANSPORT)&&source.writes==0,"Preflight freezes live transport and default scope");
        int reads=source.reads;
        fails(source,"BACKUP_CONFIRMATION_REQUIRED",new JSONObject());
        fails(source,"BACKUP_CONFIRMATION_REQUIRED",new JSONObject().put("scope","all").put("activeTransport",TRANSPORT));
        check(source.reads==reads&&source.writes==0,"No backend calls before voucher");
        for(String field:new String[]{"scope","activeTransport","key","threadId","turnId","voucher"}){
            JSONObject original=approved("all"),changed=new JSONObject(original.toString());
            if(field.equals("scope"))changed.put(field,"settings");
            else if(field.equals("activeTransport"))changed.put(field,"com.other/.Transport");
            else changed.getJSONObject("confirmation").put(field,"wrong");
            int before=source.reads; fails(source,"BACKUP_CONFIRMATION_REQUIRED",changed);
            check(source.reads==before,"Binding rejects before service access: "+field);
            JSONObject accepted=BackupStore.call(source,"trigger_backup",original);
            check(accepted.getBoolean("requested")&&!accepted.getBoolean("completed"),"Scheduling is not completion");
            fails(source,"BACKUP_CONFIRMATION_REQUIRED",original);
        }
        JSONObject request=approved("settings"); source.transport="com.other/.Transport";
        int before=source.writes; fails(source,"BACKUP_STATE_CHANGED",request);
        check(source.writes==before,"Transport drift rejected before mutation");
        source.transport=TRANSPORT; fails(source,"BACKUP_CONFIRMATION_REQUIRED",request);
        request=approved("settings"); source.enabled=false; fails(source,"BACKUP_STATE_CHANGED",request);
        source.enabled=true; fails(source,"BACKUP_CONFIRMATION_REQUIRED",request);
        source.refused=true; request=approved("settings"); fails(source,"BACKUP_TRIGGER_UNAVAILABLE",request);
        fails(source,"BACKUP_CONFIRMATION_REQUIRED",request);
        source.refused=false;
        BackupStore.call(source,"trigger_backup",approved("settings")); check(source.scope.equals("settings"),"Exact scope dispatched");
        for(Boolean enabled:new Boolean[]{false,null}){
            source.enabled=enabled;
            try { BackupStore.call(source,"resolve_action",new JSONObject()); throw new AssertionError(); }
            catch(IllegalStateException e){check(e.getMessage().equals("BACKUP_DISABLED"),"Disabled/unknown preflight");}
        }
        source.enabled=true;source.transport=null;
        try { BackupStore.call(source,"resolve_action",new JSONObject()); throw new AssertionError(); }
        catch(IllegalStateException e){check(e.getMessage().equals("BACKUP_TRANSPORT_UNAVAILABLE"),"Missing transport preflight");}
        Fake concurrent=new Fake();JSONObject once=approved("all");AtomicInteger successes=new AtomicInteger(),denials=new AtomicInteger();
        Runnable run=()->{try{BackupStore.call(concurrent,"trigger_backup",new JSONObject(once.toString()));successes.incrementAndGet();}catch(Exception e){if(e.getMessage().equals("BACKUP_CONFIRMATION_REQUIRED"))denials.incrementAndGet();}};
        Thread a=new Thread(run),b=new Thread(run);a.start();b.start();a.join();b.join();
        check(successes.get()==1&&denials.get()==1&&concurrent.writes==1,"Atomic single-use under concurrency");
        System.out.println("BackupStoreTest: "+checks+" checks passed");
    }
}

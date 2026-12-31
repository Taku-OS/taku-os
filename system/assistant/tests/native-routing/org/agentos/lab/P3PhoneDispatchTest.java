package org.agentos.lab;

import java.io.IOException;
import org.json.JSONObject;

/** Production PhoneNativeTools/NativeBridge; all cases reject before any Android endpoint is touched. */
public final class P3PhoneDispatchTest {
    private static final String THREAD = "p3-dispatch-host", TURN = "turn";
    private static int checks;
    private static JSONObject call(String tool, String action) throws Exception {
        JSONObject args = new JSONObject().put("action",action);
        if (tool.equals("device_settings")) args.put("ringerMode","normal");
        return new JSONObject().put("tool","taku_phone."+tool).put("threadId",THREAD).put("turnId",TURN).put("arguments",args);
    }
    private static void denied(String code, PhoneNativeTools.Dispatch work) throws Exception {
        try { work.run(); throw new AssertionError("Expected "+code); }
        catch(IOException e){checks++;if(!e.getMessage().equals(code))throw new AssertionError(e);}
    }
    public static void main(String[] args)throws Exception {
        try {
            for(String tool:new String[]{"device_settings","calculator","updater","backup"})
                denied("TURN_NOT_ACTIVE",PhoneNativeTools.bindForDispatch(call(tool,"status"),true));
            NativeBridge.state.put(THREAD,new JSONObject().put("activeTurnId",TURN));
            NativeBridge.setPhonePermission(THREAD,"full");
            JSONObject settings=call("device_settings","set_ringer_mode");
            PhoneNativeTools.Dispatch frozen=PhoneNativeTools.bindForDispatch(settings,true);
            settings.getJSONObject("arguments").put("action","status").remove("ringerMode");
            NativeBridge.setPhonePermission(THREAD,"readOnly");
            denied("SETTINGS_CONFIRMATION_REQUIRED",frozen);
            for(boolean approved:new boolean[]{true,false}) {
                denied("SETTINGS_CONFIRMATION_REQUIRED",PhoneNativeTools.bindForDispatch(call("device_settings","set_ringer_mode"),approved));
                denied("BACKUP_CONFIRMATION_REQUIRED",PhoneNativeTools.bindForDispatch(call("backup","trigger_backup"),approved));
            }
            NativeBridge.setPhonePermission(THREAD,"ask");
            denied("SETTINGS_CONFIRMATION_REQUIRED",PhoneNativeTools.bindForDispatch(call("device_settings","set_ringer_mode"),false));
            NativeBridge.setPhonePermission(THREAD,"full");
            settings=call("device_settings","set_ringer_mode");settings.getJSONObject("arguments").put("ringerMode","silent");
            denied("SETTINGS_CONFIRMATION_REQUIRED",PhoneNativeTools.bindForDispatch(settings,false));
            denied("BACKUP_CONFIRMATION_REQUIRED",PhoneNativeTools.bindForDispatch(call("backup","trigger_backup"),false));
            denied("BACKUP_CONFIRMATION_REQUIRED",PhoneNativeTools.bindForDispatch(call("backup","trigger_backup"),true));
            frozen=PhoneNativeTools.bindForDispatch(call("device_settings","set_ringer_mode"),true);
            NativeBridge.state.get(THREAD).put("phoneStoppedTurnId",TURN);
            denied("TURN_NOT_ACTIVE",frozen);
        } finally {
            NativeBridge.state.remove(THREAD);NativeBridge.phonePermissions.remove(THREAD);
        }
        System.out.println("P3PhoneDispatchTest: "+checks+" production dispatch checks passed (no device calls)");
    }
}

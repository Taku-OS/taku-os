package org.agentos.lab;

import java.io.IOException;
import org.json.JSONObject;
import static org.agentos.lab.P3BridgeTestSupport.*;

public final class BackupBridgeTest {
    public static void main(String[] unused)throws Exception{
        JSONObject status=new JSONObject().put("action","status"),trigger=new JSONObject().put("action","trigger_backup");
        check(BackupBridge.observation(status)&&!BackupBridge.observation(trigger)&&!BackupBridge.observation(null),"Only status is observation");
        check(BackupBridge.requiresApproval(trigger)&&BackupBridge.requiresVoucher(trigger)&&!BackupBridge.requiresApproval(status),"Mandatory native approval and voucher");
        reply(new JSONObject().put("backupEnabled",true));BackupBridge.control(status);route("backup","status");
        fail("BACKUP_CONFIRMATION_REQUIRED",()->BackupBridge.control(trigger));
        fail("INVALID_ARGUMENT",()->BackupBridge.prepareApproval(new JSONObject(trigger.toString()).put("activeTransport","com.forged/.Transport")));
        fail("INVALID_ARGUMENT",()->BackupBridge.prepareApproval(new JSONObject(trigger.toString()).put("confirmation",new JSONObject())));
        fail("INVALID_SCOPE",()->BackupBridge.prepareApproval(new JSONObject(trigger.toString()).put("scope","private")));
        String transport="com.stevesoltys.seedvault/.transport.ConfigurableBackupTransport";
        reply(new JSONObject().put("scope","all").put("activeTransport",transport));
        BackupBridge.Approval approval=BackupBridge.prepareApproval(trigger);route("backup","resolve_action");
        check(!trigger.has("scope")&&approval.arguments().getString("scope").equals("all")&&approval.arguments().getString("activeTransport").equals(transport),"Provider-authoritative frozen default scope/transport");
        check(approval.details().toString().contains(transport)&&approval.details().toString().contains("off the phone"),"Exact transport and outbound effect visible");
        JSONObject confirmation=new JSONObject().put("voucher","real-ui-voucher").put("key","card");
        reply(new JSONObject().put("requested",true).put("completed",false));
        BackupBridge.control(approval.arguments(),confirmation);route("backup","trigger_backup");
        JSONObject sent=new JSONObject(MemoryBridge.command[9]);
        check(sent.getString("activeTransport").equals(transport)&&sent.getJSONObject("confirmation").getString("key").equals("card")&&!sent.has("action"),"Frozen request plus out-of-band voucher");
        for(String code:new String[]{"BACKUP_DISABLED","BACKUP_TRANSPORT_UNAVAILABLE","BACKUP_STATE_CHANGED","BACKUP_TRIGGER_UNAVAILABLE"}){
            MemoryBridge.result=new JSONObject().put("ok",false).put("code",code);
            try{BackupBridge.control(approval.arguments(),confirmation);throw new AssertionError();}catch(IOException e){check(e.getMessage().equals(code),"Honest provider errors");}
        }
        for(String alias:new String[]{"backup","taku_phone.backup","taku_phone/backup","taku_phone__backup"})check(OffDevicePolicy.contained(alias),"Status may stay on-device; writes remain mandatory approval");
        check(!BackupBridge.definition().getJSONObject("inputSchema").getJSONObject("properties").has("activeTransport"),"Model cannot pick frozen transport");
        System.out.println("BackupBridgeTest: "+checks+" checks passed");
    }
}

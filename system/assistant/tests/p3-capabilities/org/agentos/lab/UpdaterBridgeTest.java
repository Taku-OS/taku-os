package org.agentos.lab;

import org.json.JSONObject;
import static org.agentos.lab.P3BridgeTestSupport.*;

public final class UpdaterBridgeTest {
    public static void main(String[] args)throws Exception{
        reply(new JSONObject().put("os",new JSONObject().put("productVersion","1.4.4")));
        check(UpdaterBridge.control(new JSONObject().put("action","status")).getJSONObject("os").getString("productVersion").equals("1.4.4"),"Live provider facts");route("updater","status");
        check(UpdaterBridge.observation(new JSONObject().put("action","status"))&&!UpdaterBridge.observation(null),"Read observation");
        for(String action:new String[]{"check","download","install","reboot"})fail("UPDATER_ACTION_UNSUPPORTED",()->UpdaterBridge.control(new JSONObject().put("action",action)));
        fail("INVALID_ARGUMENT",()->UpdaterBridge.control(new JSONObject().put("action","status").put("force",true)));
        check(UpdaterBridge.definition().getJSONObject("inputSchema").getJSONObject("properties").length()==1,"Only action in schema");
        for(String alias:new String[]{"updater","taku_phone.updater","taku_phone/updater","taku_phone__updater"})check(OffDevicePolicy.contained(alias),"Contained read aliases");
        System.out.println("UpdaterBridgeTest: "+checks+" checks passed");
    }
}

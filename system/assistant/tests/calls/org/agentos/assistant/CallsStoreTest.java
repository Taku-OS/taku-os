package org.agentos.assistant;
import android.content.Context;
import android.telephony.PhoneNumberUtils;
import org.json.JSONObject;
public final class CallsStoreTest {
    static int checks,sequence;
    static void check(boolean ok,String message){checks++;if(!ok)throw new AssertionError(message);}
    interface Work{void run()throws Exception;}
    static void fails(String code,Work work)throws Exception{
        try{work.run();throw new AssertionError(code);}catch(IllegalArgumentException|IllegalStateException|SecurityException expected){check(code.equals(expected.getMessage()),expected.toString());}
    }
    static JSONObject approved(String number){
        JSONObject a=new JSONObject().put("number",number).put("contactName","Alice");String key="call-"+(++sequence);
        String decision=UiConfirmationVouchers.phoneApprovalDecision(new JSONObject().put("tool","calls").put("arguments",new JSONObject(a.toString()).put("action","place_call")));
        return a.put("confirmation",new JSONObject().put("key",key).put("threadId","thread").put("turnId","turn").put("voucher",UiConfirmationVouchers.issue(key,"thread","turn",decision)));
    }
    public static void main(String[] ignored)throws Exception{
        Context c=new Context();
        JSONObject no=new JSONObject().put("number","+12025550123").put("contactName","Alice");
        fails("CALLS_CONFIRMATION_REQUIRED",()->CallsStore.call(c,"place_call",no));
        check(c.checks==0&&c.serviceLookups==0,"Voucher consumed before permission/services");
        JSONObject denied=approved("+12025550123");c.callGranted=false;
        fails("CALLS_PERMISSION_DENIED",()->CallsStore.call(c,"place_call",denied));
        DeviceEventSources.allowContacts=true;
        c.callGranted=true;fails("CALLS_CONFIRMATION_REQUIRED",()->CallsStore.call(c,"place_call",denied));
        check(c.serviceLookups==0,"Permission denial never touches Telecom; voucher cannot retry");
        for(String number:new String[]{"911","112123","999","110","119","120","122","000","118"})
            fails("EMERGENCY_CALL_UNSUPPORTED",()->CallsStore.call(c,"place_call",approved(number)));
        c.phone.emergency=true;fails("EMERGENCY_CALL_UNSUPPORTED",()->CallsStore.call(c,"place_call",approved("12345")));c.phone.emergency=false;
        PhoneNumberUtils.emergency=true;fails("EMERGENCY_CALL_UNSUPPORTED",()->CallsStore.call(c,"place_call",approved("12345")));PhoneNumberUtils.emergency=false;
        var telecom=c.telecom;c.telecom=null;fails("CALLS_SERVICE_UNAVAILABLE",()->CallsStore.call(c,"place_call",approved("+12025550123")));c.telecom=telecom;
        telecom.denied=true;fails("CALLS_PERMISSION_DENIED",()->CallsStore.call(c,"place_call",approved("+12025550123")));telecom.denied=false;
        check(telecom.calls==0,"Every rejected case stays before placement");
        DeviceEventSources.currentName="Changed";
        JSONObject changed=approved("+12025550123");
        fails("CALLS_CONFIRMATION_REQUIRED",()->CallsStore.call(c,"place_call",changed));
        DeviceEventSources.currentName="Alice";
        fails("CALLS_CONFIRMATION_REQUIRED",()->CallsStore.call(c,"place_call",changed));
        check(telecom.calls==0,"Contact change and voucher replay rejected");
        JSONObject approved=approved("+12025550123"),result=CallsStore.call(c,"place_call",approved);
        check(result.getBoolean("placed")&&result.getString("action").equals("PLACE_CALL")&&result.getString("numberSuffix").equals("0123"),"Call queued with masked identity");
        check(telecom.calls==1&&telecom.target.equals("tel:+12025550123"),"Exact frozen number placed once");
        fails("CALLS_CONFIRMATION_REQUIRED",()->CallsStore.call(c,"place_call",approved));
        DeviceEventSources.allowContacts=true;
        JSONObject resolved=CallsStore.call(c,"resolve_call",new JSONObject().put("number","+1 (202) 555-0123"));
        check(resolved.getString("number").equals("+12025550123")&&resolved.getString("contactName").equals("Alice")&&telecom.calls==1,"Preflight normalizes and reads Contacts without placing");
        fails("EMERGENCY_CALL_UNSUPPORTED",()->CallsStore.call(c,"resolve_call",new JSONObject().put("number","911")));
        fails("INVALID_DIAL_TARGET",()->CallsStore.call(c,"resolve_call",new JSONObject().put("number","12345").put("callId",42)));
        fails("INVALID_PHONE_NUMBER",()->CallsStore.call(c,"resolve_call",new JSONObject().put("number","*123#")));
        System.out.println("CallsStoreTest: "+checks+" checks passed (mock Telecom, no device)");
    }
}

package org.agentos.shopping;

import android.content.Context;
import org.agentos.proactivity.api.*;
import org.json.JSONObject;

public final class ReminderAcceptanceTest {
    private static int checks;
    private static void check(boolean value,String reason){checks++;if(!value)throw new AssertionError(reason);}
    public static void main(String[] args)throws Exception{
        int[] revoked = {0}, errors = {0}, rejected = {0};
        ReminderConnection connection=new ReminderConnection(new Context(),true,new ReminderConnection.Listener(){
            public void state(boolean allowed,String status){}
            public void authorizationRevoked(){revoked[0]++;}
            public void eventRejected(){rejected[0]++;}
            public void event(String type,JSONObject result){if(type.equals("error"))errors[0]++;}
        });
        connection.connect();
        ProactivityClient serviceClient=ProactivityClient.latest;
        ObserverSpec spec=serviceClient.registered;
        check(serviceClient.subscribed,"service owns reminder callbacks");
        ReminderConnection setup=new ReminderConnection(new Context(),false,(allowed,status)->{});
        setup.connect();
        check(!ProactivityClient.latest.subscribed,"settings register without taking ownership of reminder callbacks");
        setup.close();
        serviceClient.receive(new JSONObject().put("ok",true).put("type","register").put("requestId","request").put("result",
            new JSONObject().put("approved",true).put("enabled",true).put("activeRevision",1).put("pendingRevision",0)));
        check(connection.allowed && !connection.notificationProgress && "ready".equals(connection.stateCode),"old hosts keep their optional transport");
        serviceClient.receive(new JSONObject().put("ok",true).put("type","inspect").put("result",
            new JSONObject().put("approved",true).put("enabled",true).put("activeRevision",1).put("pendingRevision",0).put("presentation","island_v2")));
        check(connection.allowed && connection.notificationProgress,"the v2 flow needs observer progress notifications");
        for(String error:new String[]{"notifications_disabled","channel_disabled"}){
            serviceClient.receive(new JSONObject().put("ok",true).put("type","policy_changed").put("result",
                new JSONObject().put("approved",true).put("enabled",true).put("activeRevision",1).put("pendingRevision",0).put("presentationError",error)));
            check(!connection.allowed && connection.displayBlocked() && error.equals(connection.stateCode) && revoked[0]==0,"block automatic classification without revoking approval");
        }
        serviceClient.receive(new JSONObject().put("ok",true).put("type","inspect").put("result",
            new JSONObject().put("approved",true).put("enabled",true).put("activeRevision",1).put("pendingRevision",0)));
        check(connection.allowed && !connection.displayBlocked() && "ready".equals(connection.stateCode),"fresh policy allows a new visit");
        connection.emit("sample", 1);
        serviceClient.receive(new JSONObject().put("ok",false).put("code","rate_limited"));
        check(connection.allowed && rejected[0]==1 && revoked[0]==0,"rate limit rejects the event but preserves approval");
        connection.emit("sample", 1);
        serviceClient.receive(new JSONObject().put("ok",false).put("type","event").put("requestId","event").put("code","invalid_or_unavailable"));
        check(connection.allowed && rejected[0]==2 && revoked[0]==0,"event rejection clears the request without revoking approval");
        serviceClient.receive(new JSONObject().put("ok",false).put("type","error").put("result",
            new JSONObject().put("observerId",ReminderConnection.ID)));
        check(connection.allowed && errors[0]==1 && revoked[0]==0,"display error reaches the listener without revoking approval");
        serviceClient.receive(new JSONObject().put("ok",false).put("type","event").put("code","not_authorized"));
        check(!connection.allowed && revoked[0]==1,"an explicit authorization failure revokes approval");
        check(spec!=null && spec.prompt().equals(new PromptSpec("Try on","Not now")),"registration declares the actual two-button choice");
        check(spec.summary().equals(ReminderConnection.CONSENT_SUMMARY) && spec.summary().contains("camera video"),"original billed video consent remains in the prompt");
        check(ProactivityWire.spec(spec).getJSONObject("prompt").getString("acceptLabel").equals("Try on"),"main wire uses public PromptSpec");
        check(ReminderConnection.isTryOnAcceptance(new JSONObject().put("promptType","choice").put("actionId","accept")),"only the choice accept marker authorizes direct preparation");
        check(!ReminderConnection.isTryOnAcceptance(null),"missing receipt does not authorize");
        check(!ReminderConnection.isTryOnAcceptance(new JSONObject().put("actionId","accept")),"legacy Viewed receipt needs a new confirmation tap");
        check(!ReminderConnection.isTryOnAcceptance(new JSONObject().put("promptType","hint").put("actionId","accept")),"modern Viewed hint needs a new confirmation tap");
        check(!ReminderConnection.isTryOnAcceptance(new JSONObject().put("promptType","choice").put("actionId","cancel")),"Not now cannot authorize");
        check(!ReminderConnection.isTryOnAcceptance(new JSONObject().put("promptType","choice")),"choice publication alone cannot authorize");
        check(!ReminderConnection.isTryOnAcceptance(new JSONObject().put("promptType",true).put("actionId","accept")),"prompt type is not coerced");
        check(!ReminderConnection.isTryOnAcceptance(new JSONObject().put("promptType","choice").put("actionId",1)),"action ID is not coerced");
        check(!ReminderConnection.isTryOnAcceptance(new JSONObject().put("promptType","choice").put("actionId","try_on")),"legacy action requires the isolated verified adapter");
        connection.close();
        System.out.println(checks+" reminder explicit-choice assertions passed (offline; no capture/model/device work)");
    }
}

package org.agentos.shopping;
import android.content.Context;
import android.os.Handler;
import org.json.JSONObject;

public final class ReminderAcceptanceTest {
    static int checks;
    static void check(boolean value,String reason){checks++;if(!value)throw new AssertionError(reason);}
    public static void main(String[] args)throws Exception {
        Context context=new Context();
        boolean[] granted={false},eligible={true},providerAvailable={true}; long[] revision={1}; int[] accepted={0},rejected={0},revoked={0},published={0};
        context.resolver.answer=fields->{
            if(!providerAvailable[0])throw new IllegalStateException("provider disconnected");
            if("status".equals(fields.optString("operation")))return new JSONObject().put("allowed",granted[0]).put("eligible",eligible[0])
                .put("bindingId","bnd_1").put("revision",revision[0]).put("code","not_authorized");
            if(!granted[0])throw new IllegalStateException("revoked");
            if("choice".equals(fields.optString("operation")))return new JSONObject().put("promptType","choice").put("actionId",fields.getString("actionId"));
            return new JSONObject(fields.toString()).put("token","server-token");
        };
        ReminderConnection c=new ReminderConnection(context,true,new ReminderConnection.Listener(){
            public void state(boolean a,String s){}
            public void eventRejected(){rejected[0]++;}
            public void authorizationRevoked(){revoked[0]++;}
            public void event(String type,JSONObject receipt){if(type.equals("accepted"))accepted[0]++;if(type.equals("published"))published[0]++;}
        });
        c.connect();Handler.next();check(!c.allowed,"no local authorization before bus grant");
        granted[0]=true;refresh(c);check(c.allowed,"bus grant projected");
        c.emit("shopping-test",7);Handler.next();check(published[0]==1 && LiveChoiceIsland.latest.visible,"owned invitation publication");
        granted[0]=false;LiveChoiceIsland.latest.choose("accept");Handler.next();
        check(accepted[0]==0&&rejected[0]==1,"choice rechecks authoritative bus even before next poll");
        refresh(c);check(!c.allowed && revoked[0]==1,"revocation clears grant");
        granted[0]=true;refresh(c);c.emit("shopping-next",8);Handler.next();
        LiveChoiceIsland.latest.choose("accept");Handler.next();check(accepted[0]==1,"explicit accept callback");
        eligible[0]=false;refresh(c);check(c.allowed&&revoked[0]==1,"accepted connection keeps polling during cooldown");
        revision[0]++;refresh(c);check(revoked[0]==2,"grant revision changes invalidate retained sessions");
        eligible[0]=true;refresh(c);c.emit("shopping-revoke",9);Handler.next();
        LiveChoiceIsland.latest.choose("accept");Handler.next();check(accepted[0]==2,"accepted invitation stays connected");
        granted[0]=false;refresh(c);check(!c.allowed&&revoked[0]==3,"accepted connection reports grant revoked during preparation");
        granted[0]=true;refresh(c);c.emit("shopping-provider-loss",10);Handler.next();
        LiveChoiceIsland.latest.choose("accept");Handler.next();check(accepted[0]==3,"accepted before provider loss");
        providerAvailable[0]=false;refresh(c);check(!c.connected&&!c.allowed&&revoked[0]==4,"accepted connection reports provider loss");
        providerAvailable[0]=true;refresh(c);
        LiveChoiceIsland.block="channel_disabled";refresh(c);check(!c.allowed&&c.displayBlocked(),"channel off gates classification");
        c.close();check(!LiveChoiceIsland.latest.visible,"close withdraws card");
        check(ReminderConnection.CONSENT_SUMMARY.contains("camera video")&&ReminderConnection.CONSENT_SUMMARY.contains("Billed"),"billed video consent retained");
        check(ReminderConnection.isTryOnAcceptance(new JSONObject().put("promptType","choice").put("actionId","accept")),"only explicit choice accepted");
        for(JSONObject receipt:new JSONObject[]{null,new JSONObject().put("actionId","accept"),new JSONObject().put("promptType","hint").put("actionId","accept"),
            new JSONObject().put("promptType","choice").put("actionId","cancel"),new JSONObject().put("promptType","choice"),
            new JSONObject().put("promptType",true).put("actionId","accept"),new JSONObject().put("promptType","choice").put("actionId",1),
            new JSONObject().put("promptType","choice").put("actionId","try_on")})check(!ReminderConnection.isTryOnAcceptance(receipt),"invalid or legacy choice refused");
        System.out.println(checks+" mainline reminder assertions passed");
    }
    static void refresh(ReminderConnection c)throws Exception {
        var method=ReminderConnection.class.getDeclaredMethod("refresh");method.setAccessible(true);method.invoke(c);Handler.next();
    }
}

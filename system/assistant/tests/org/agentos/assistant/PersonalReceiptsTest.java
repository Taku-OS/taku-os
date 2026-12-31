package org.agentos.assistant;

import java.io.IOException;
import java.util.ArrayList;
import java.util.concurrent.RejectedExecutionException;
import org.json.JSONObject;

/** The producer must not publish an accepted arrival again because Memory is busy. */
public final class PersonalReceiptsTest {
    private static final String ARRIVAL="org.agentos.environment.arrival";
    private static int checks;
    private static void check(boolean ok,String label){
        checks++;
        if(!ok)throw new AssertionError(label);
    }

    public static void main(String[] args)throws Exception{
        var result=new JSONObject().put("eventId","evt_21").put("deliveries",1).put("duplicate",false);
        var fields=new JSONObject().put("eventId","visit-7").put("placeId","Studio")
                .put("arrivedAtMs",1234).put("latitude",45.0);
        var input=new JSONObject().put("source","location_arrival").put("fields",fields);
        var attempts=new ArrayList<JSONObject>();
        var pending=new ArrayList<Runnable>();
        var reply=PersonalReceipts.acknowledge(result,ARRIVAL,input,signal->{
            attempts.add(signal);
            if(attempts.size()==1)throw new IOException("RECEIPT_QUEUE_UNAVAILABLE");
        },pending::add);
        check(reply.getBoolean("ok") && reply.getJSONObject("result")==result,"original Broker acknowledgement");
        check(attempts.size()==1 && pending.size()==1,"only the rejected work item is scheduled for retry");
        fields.put("placeId","changed");
        pending.remove(0).run();
        check(attempts.size()==2 && pending.isEmpty(),"one retry");
        var retried=attempts.get(1);
        check("Studio".equals(retried.getString("placeId")) && retried.getLong("at")==1234
                && !retried.has("latitude") && "visit-7".equals(retried.getString("eventId")),
                "only projected fields from the original publication");
        var denied=PersonalReceipts.acknowledge(result,ARRIVAL,input,signal->{
            throw new IOException("scheduler rejected");
        },task->{throw new RejectedExecutionException();});
        check(denied.getBoolean("ok") && denied.getJSONObject("result")==result,"retry rejection stays local");
        var malformed=PersonalReceipts.acknowledge(result,ARRIVAL,
                new JSONObject().put("source","location_arrival").put("fields",new JSONObject()),attempts::add,pending::add);
        check(malformed.getBoolean("ok") && attempts.size()==2,"projection errors cannot change acknowledgement");
        var skipped=new JSONObject().put("skipped","duplicate");
        check(PersonalReceipts.acknowledge(skipped,ARRIVAL,input,attempts::add,pending::add)
                .getJSONObject("result")==skipped && attempts.size()==2,"skipped publication has no side effects");
        PersonalReceipts.acknowledge(result,ARRIVAL,input,attempts::add,pending::add);
        check(attempts.size()==3 && pending.isEmpty(),"accepted work is never rescheduled");
        System.out.println("PersonalReceiptsTest: "+checks+" checks passed");
    }
}

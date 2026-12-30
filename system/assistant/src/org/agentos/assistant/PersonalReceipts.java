package org.agentos.assistant;

import java.io.IOException;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.logging.Logger;
import org.json.JSONObject;

/** A broker acknowledgement is final even if the optional Memory projection fails. */
final class PersonalReceipts {
    private static final Logger LOG=Logger.getLogger("TakuEvents");

    interface Queue {
        void enqueue(JSONObject signal) throws IOException;
    }

    private PersonalReceipts() {}

    static JSONObject acknowledge(JSONObject result,String producer,JSONObject input,Queue queue,Executor retry)
            throws org.json.JSONException {
        var response=new JSONObject().put("ok",true).put("result",result);
        if(result.has("skipped"))return response;
        try{
            var signal=project(producer,input.optString("source"),input.optJSONObject("fields"));
            if(signal!=null){
                try{queue.enqueue(signal);}
                catch(IOException rejected){
                    // Only the projected IDs and timestamp survive until the retry.
                    // JobScheduler owns redelivery once it accepts a work item.
                    retry.execute(()->{
                        try{queue.enqueue(signal);}
                        catch(IOException | RuntimeException failed){LOG.warning("Personal receipt queue unavailable");}
                    });
                }
            }
        }catch(Exception failed){
            // Android and the JVM disagree on whether JSONException is checked.
            // No projection or scheduler exception can undo an accepted event.
            LOG.warning("Optional personal receipt unavailable: "+failed.getClass().getSimpleName());
        }
        return response;
    }

    static JSONObject project(String producer,String kind,JSONObject input) throws org.json.JSONException {
        if ("location_arrival".equals(kind) && "org.agentos.environment.arrival".equals(producer))
            return new JSONObject().put("kind","arrival").put("eventId",input.getString("eventId"))
                    .put("placeId",input.getString("placeId")).put("at",input.getLong("arrivedAtMs"));
        if (Set.of("offer","choice","memory_nudge").contains(kind) && "org.agentos.proactivity".equals(producer))
            return new JSONObject().put("kind","plugin").put("candidateId",input.getString("candidateId"))
                    .put("observerId",input.getString("observerId")).put("policyRevision",input.getLong("policyRevision"))
                    .put("at",input.getLong(kind.equals("offer")?"publishedAt":"acceptedAt"))
                    .put("state",kind.equals("offer")?"presented":"accepted");
        return null;
    }
}

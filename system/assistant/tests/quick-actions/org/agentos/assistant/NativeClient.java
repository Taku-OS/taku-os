package org.agentos.assistant;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** The host controls how the broker socket stalls, completes or fails. */
final class NativeClient {
    interface Exchange { JSONObject call(JSONObject request, int timeoutMs) throws Exception; }
    static volatile Exchange broker;

    static JSONObject exchangeWhole(JSONObject request, int timeoutMs) throws Exception {
        return broker.call(request, timeoutMs);
    }

    static final CountDownLatch sent=new CountDownLatch(1), done=new CountDownLatch(1);
    static String stopId;
    static JSONObject exchange(JSONObject request) throws Exception {
        stopId=request.getJSONObject("arguments").getString("stopOperationId");
        sent.countDown();
        try { done.await(5,TimeUnit.SECONDS); } catch(InterruptedException consumed) { done.await(5,TimeUnit.SECONDS); }
        throw new IOException("OPERATION_CANCELLED");
    }
}

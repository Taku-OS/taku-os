package org.agentos.lab;

import java.io.File;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Isolated emulator only. Consume the production native runtime inbox in
 * place of the remote model, with no chat task, login or network connection. */
public final class DecisionDriver {
    static void require(boolean ok){if(!ok)throw new AssertionError();}
    public static void main(String[] args)throws Exception{
        // A stock AVD has no Taku boot service. Run the normal first-boot
        // settings migration once, before starting the system-UID test driver.
        if (args.length == 1 && "--init-system-ai".equals(args[0])) {
            require(android.os.Process.myUid() == 0);
            SystemAi.config();
            return;
        }
        require(android.os.Process.myUid()==1000);
        File stop=new File(args[0]);
        require(MemoryProviderClient.call("decisionInputs","{}").has("items"));
        ProactiveEvents.install(new File(TaskBroker.ROOT,"events"),TaskBroker.TASKS,
                n->{throw new AssertionError("Unexpected subscription");},
                ()->MemoryProviderClient.call("decisionInputs","{}"));
        AgentAccount.read(new JSONObject().put("account",new JSONObject().put("type","fixture")));
        NativeBridge.start();
        System.out.println("READY uid=1000");
        while(!stop.exists()){
            NativeBridge.Call call=NativeBridge.inbox.poll(250,TimeUnit.MILLISECONDS);
            if(call==null)continue;
            JSONObject p=call.params;
            switch(call.method){
                case "thread/start" -> {
                    require(!call.userWords && p.getBoolean("ephemeral")
                            && p.getString("sandbox").equals("read-only") && p.getJSONArray("dynamicTools").length()==0
                            && !p.getBoolean("allowProviderModelFallback"));
                    call.result.complete(new JSONObject().put("thread",new JSONObject().put("id",UUID.randomUUID().toString()))
                            .put("model","isolated-fixture"));
                }
                case "turn/start" -> {
                    String thread=p.getString("threadId");
                    require(!call.userWords && MemoryGen.owns(thread) && p.getJSONArray("input").length()==1
                            && p.getJSONObject("sandboxPolicy").getString("type").equals("readOnly"));
                    require(p.getJSONArray("input").getJSONObject(0).getString("text").isEmpty());
                    if(new File(stop.getParent(),"hold").exists()){
                        System.out.println("WAIT dispatch");
                        File waiting=new File(stop.getParent(),"waiting");
                        require(waiting.createNewFile());
                        while(new File(stop.getParent(),"hold").exists() && !stop.exists())Thread.sleep(25);
                        require(waiting.delete());
                    }
                    try{p=call.dispatchParams();call.claimDispatch();}
                    catch(Exception cancelled){
                        call.result.completeExceptionally(cancelled);
                        System.out.println("BLOCKED before write");
                        continue;
                    }
                    var input=new JSONObject(p.getJSONArray("input").getJSONObject(0).getString("text"));
                    require(input.length()==3 && input.has("observedAt") && input.has("zone"));
                    String text=input.getString("message");
                    require(text.startsWith("Synthetic "));
                    System.out.println("PASS single event, no chat, history, plan text, tools or userWords");
                    call.result.complete(new JSONObject());
                    if(text.contains("delayed"))Thread.sleep(4000);
                    String day=LocalDate.now(ZoneOffset.UTC).plusDays(2).toString();
                    var result=new JSONObject().put("intent","invite_self").put("zone","UTC")
                            .put("start",day+(text.contains("later")?"T21:00":"T19:30"))
                            .put("end",day+(text.contains("later")?"T22:00":"T20:30"));
                    if(text.contains("start only")){
                        require(p.getJSONObject("outputSchema").toString().contains("invite_start"));
                        result.put("intent","invite_start").put("end","")
                                .put("start",day+(text.contains("earlier")?"T18:30":"T19:30"));
                    }
                    var gen=MemoryGen.threads.get(thread);
                    if(gen==null)continue;
                    gen.usage=new JSONObject().put("total",new JSONObject().put("totalTokens",123));
                    gen.done.complete(result.toString());
                }
                case "thread/unsubscribe" -> call.result.complete(new JSONObject());
                default -> call.result.completeExceptionally(new IllegalStateException(call.method));
            }
        }
        System.exit(0);
    }
}

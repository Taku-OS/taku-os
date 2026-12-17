package org.agentos.lab;

import java.io.File;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/** One deterministic pending tool call for the installed Agent chat. Only the model endpoint is synthetic. */
public final class MemoryChatTurn {
    private static final int REQUEST = 490;
    private static final String thread = UUID.randomUUID().toString();

    public static void main(String[] args) throws Exception {
        String quote = args[0], text = "Please remember " + quote;
        String turn = UUID.randomUUID().toString();
        CodexAppServer server = new CodexAppServer();
        CodexAppServer.shared = server;
        NativeBridge.start();
        JSONObject message = new JSONObject().put("type","userMessage").put("id","user-1")
                .put("content",new JSONArray().put(new JSONObject().put("type","text").put("text",text)));
        JSONObject current = new JSONObject().put("id",turn).put("status","inProgress")
                .put("items",new JSONArray().put(message));
        JSONObject session = new JSONObject().put("id",thread).put("name","Saved memories").put("preview",text)
                .put("createdAt",System.currentTimeMillis()/1000).put("updatedAt",System.currentTimeMillis()/1000)
                .put("turns",new JSONArray().put(current));
        AgentViews.save(session);
        NativeBridge.setPhonePermission(thread,"full");
        JSONObject params = new JSONObject().put("threadId",thread);
        TakuChatMemory.taskTurn(new JSONObject().put("conversationId",thread).put("userWords",true).put("prompt",text),params);
        JSONObject event = new JSONObject().put("method","turn/started").put("params",params.put("turn",current));
        NativeBridge.event(event);
        TakuChatMemory.event(event);
        NativeBridge.request(server,new JSONObject().put("id",REQUEST).put("method","item/tool/call")
                .put("params",new JSONObject().put("threadId",thread).put("turnId",turn).put("namespace","taku_phone")
                        .put("tool","memory_remember").put("arguments",new JSONObject().put("text",quote))));
        System.out.println("THREAD "+thread);
        System.out.flush();
        long end=System.currentTimeMillis()+90000;
        // Resolve metadata requests against this same turn. The button's answer
        // travels on NativeBridge's socket and never through these task files.
        while (System.currentTimeMillis() < end) {
            for(File task:TaskBroker.TASKS.listFiles()) {
                if(!new File(task,"ready").exists() || new File(task,"response.json").exists())continue;
                JSONObject req=new JSONObject(TaskBroker.read(new File(task,"request.json")));
                if(!"agent_control".equals(req.optString("kind"))) continue;
                String method=req.getString("method");

                JSONObject result=switch(method){
                    case "thread/list" -> new JSONObject().put("data",new JSONArray().put(session));
                    case "thread/read" -> new JSONObject().put("threadId",thread).put("loaded",true);
                    default -> null;
                };
                JSONObject reply=new JSONObject().put("ok",result!=null).put("result",result);
                TaskBroker.write(new File(task,"response.json"),reply.toString());
            }
            JSONObject receipt=server.replies.remove(REQUEST);
            if (receipt != null) {
                System.out.println("RECEIPT "+receipt);
                System.out.flush();
                // Let the gateway finish the socket response before ending this fixture process.
                Thread.sleep(500);
                System.exit(0);
            }
            Thread.sleep(120);
        }
        throw new AssertionError("No tool response after 90 seconds");
    }
}

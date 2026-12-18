package org.agentos.lab;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Screen-free bridge. Confirmation comes from the native approval receipt, never JSON arguments. */
final class PhoneContentWellbeing {
    interface Gateway { JSONObject call(JSONObject args,int user) throws Exception; }

    static JSONObject execute(JSONObject call,boolean approved) throws Exception {
        return execute(call,approved,PhoneContentWellbeing::gateway);
    }

    static JSONObject execute(JSONObject call,boolean approved,Gateway gateway) throws Exception {
        JSONObject args=new JSONObject(call.getJSONObject("arguments").toString());
        String mode=NativeBridge.phonePermission(call.optString("threadId"));
        boolean read=ContentWellbeingPolicy.observation(args);
        if(!read)ContentWellbeingPolicy.gate(mode,approved);
        String pkg=ContentSignals.usagePackage(args);
        // Revoking app access must never trap its existing rule. Only confirmed removal
        // bypasses the package check. Approval ownership and revision checks still apply.
        if(!"clear_budget".equals(args.opt("action")))WorkspacePolicy.requireAppAllowed(pkg);
        args.put("permissionMode",mode).put("confirmed",approved);
        int user=PhoneAppCatalog.currentUser();
        if(!read && user!=call.optInt("_budgetUser",-1))throw new IOException("ANDROID_USER_CHANGED");
        JSONObject result=gateway.call(args,user);
        if(user!=PhoneAppCatalog.currentUser())throw new IOException("ANDROID_USER_CHANGED");
        if(read)WorkspacePolicy.requireAppAllowed(pkg);
        return result;
    }
    private static JSONObject gateway(JSONObject args,int user) throws Exception {
        Process process=new ProcessBuilder("/system/bin/content","call","--user",Integer.toString(user),"--uri",
            "content://org.agentos.assistant.open-access","--method","nativeContentWellbeing","--arg",args.toString()).redirectErrorStream(true).start();
        FutureTask<String> read=new FutureTask<>(()->{
            byte[] bytes=process.getInputStream().readNBytes(200001);
            if(bytes.length>200000)throw new IOException("CONTENT_BUDGET_RESULT_TOO_LARGE");
            return new String(bytes,StandardCharsets.UTF_8);
        });
        Thread thread=new Thread(read,"content-budget-gateway");thread.setDaemon(true);thread.start();
        try {
            if(!process.waitFor(10,TimeUnit.SECONDS))throw new IOException("CONTENT_BUDGET_TIMEOUT");
            String output=read.get(1,TimeUnit.SECONDS);int start=output.indexOf("result="),end=output.lastIndexOf("}]");
            if(process.exitValue()!=0||start<0||end<start)throw new IOException("CONTENT_BUDGET_UNAVAILABLE");
            JSONObject envelope=new JSONObject(output.substring(start+7,end).trim());
            if(!envelope.optBoolean("ok"))throw new IOException(envelope.optString("code","CONTENT_BUDGET_UNAVAILABLE"));
            return envelope.getJSONObject("result");
        } finally {process.destroyForcibly();read.cancel(true);}
    }
}

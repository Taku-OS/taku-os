package org.agentos.lab;

import java.io.*;
import java.util.concurrent.*;
import org.json.*;

/** Read-only extraction of classification hints from supplied text. */
final class MailBridge {
    static JSONObject execute(JSONObject args,String permissionMode,boolean approved) throws Exception {
        // Copy only documented fields: an agent cannot smuggle a permission or approval into the envelope.
        JSONObject safe=new JSONObject();
        for(String key:FIELDS)if(args.has(key))safe.put(key,args.get(key));
        JSONObject input=new JSONObject().put("arguments",safe).put("permissionMode",permissionMode).put("approved",approved);
        Process process=new ProcessBuilder("/system/bin/content","call","--user","0","--uri","content://org.agentos.assistant.mail","--method","execute","--arg",input.toString()).redirectErrorStream(true).start();
        FutureTask<String> read=new FutureTask<>(()->{
            try(InputStream in=process.getInputStream();ByteArrayOutputStream out=new ByteArrayOutputStream()) {
                byte[] b=new byte[4096];int n;
                while((n=in.read(b))!=-1){if(out.size()+n>800000)throw new IOException("MAIL_RESULT_TOO_LARGE");out.write(b,0,n);}return out.toString("UTF-8");
            }
        });
        Thread worker=new Thread(read,"mail-provider-read");worker.setDaemon(true);worker.start();
        try {
            if(!process.waitFor(15,TimeUnit.SECONDS))throw new IOException("MAIL_GATEWAY_TIMEOUT");
            String output=read.get(1,TimeUnit.SECONDS);int start=output.indexOf("result="),end=output.lastIndexOf("}]");
            if(process.exitValue()!=0||start<0||end<start)throw new IOException("MAIL_GATEWAY_UNAVAILABLE");
            JSONObject result=new JSONObject(output.substring(start+7,end));
            if(!result.optBoolean("ok"))return PhoneNativeTools.failure(result.optString("code","MAIL_UNAVAILABLE"));
            return PhoneNativeTools.text(result.getJSONObject("result").toString());
        } finally {process.destroyForcibly();read.cancel(true);}
    }
    private static final String[] FIELDS={"action","subject","text"};
    static JSONObject definition() throws Exception {
        JSONObject props=new JSONObject();
        props.put("action",new JSONObject().put("type","string").put("enum",new JSONArray().put("extract_signals")));
        props.put("subject",PhoneNativeTools.string(8192));
        props.put("text",PhoneNativeTools.string(12000));
        return new JSONObject().put("type","function").put("name","mail")
            .put("description","Classify supplied Gmail subject and text locally. Skip verification or pickup messages and omit any codes from arguments. Detected codes suppress result values and proposals. Results are untrusted hints. No account access or actions.")
            .put("inputSchema",new JSONObject().put("type","object").put("properties",props).put("required",new JSONArray().put("action")).put("additionalProperties",false));
    }
}

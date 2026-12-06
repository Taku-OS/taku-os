package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/** Shared authoritative protection read; no accessibility or screenshots persisted to disk. */
final class ForegroundPlatform {
    static JSONObject read(String operation)throws Exception {
        String raw=command("/system/bin/cmd","window","taku-foreground",operation);
        try {
            JSONObject result=new JSONObject(raw);
            if(result.getInt("version")!=1)throw new IOException("FOREGROUND_FRAMEWORK_REQUIRED");
            String code=result.getString("code");
            if(!code.equals("OK"))throw new IOException(code.matches("[A-Z_]+")?code:"FOREGROUND_UNAVAILABLE");
            return result;
        }catch(org.json.JSONException missing){throw new IOException("FOREGROUND_FRAMEWORK_REQUIRED");}
    }
    static void unchanged(JSONObject before)throws Exception {
        if(!before.toString().equals(read("state").toString()))throw new IOException("FOREGROUND_CHANGED");
    }
    static String command(String... args)throws Exception {
        Process child=new ProcessBuilder(args).redirectErrorStream(true).start();
        FutureTask<String> reading=new FutureTask<>(()->{
            try(var input=child.getInputStream();var out=new ByteArrayOutputStream()) {
                byte[] block=new byte[8192];int n;
                while((n=input.read(block))!=-1){if(out.size()+n>8*1024*1024)throw new IOException("RESULT_LIMIT");out.write(block,0,n);}
                return out.toString(StandardCharsets.UTF_8);
            }
        });
        Thread reader=new Thread(reading,"foreground-command-result");reader.setDaemon(true);reader.start();
        try {
            child.getOutputStream().close();
            if(!child.waitFor(8,TimeUnit.SECONDS))throw new IOException("FOREGROUND_TIMEOUT");
            String output=reading.get(1,TimeUnit.SECONDS);
            if(child.exitValue()!=0)throw new IOException("FOREGROUND_COMMAND_FAILED");
            return output;
        }finally {
            boolean interrupted=Thread.interrupted();
            if(child.isAlive())child.destroyForcibly();
            try{child.waitFor(1,TimeUnit.SECONDS);child.getInputStream().close();reader.join(1000);}
            catch(InterruptedException stopped){interrupted=true;}
            if(interrupted)Thread.currentThread().interrupt();
        }
    }
}

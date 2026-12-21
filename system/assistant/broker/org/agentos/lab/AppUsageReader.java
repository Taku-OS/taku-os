package org.agentos.lab;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import org.json.JSONObject;

final class AppUsageReader {
    static JSONObject read(JSONObject args) throws Exception {
        String pkg=ContentSignals.usagePackage(args); WorkspacePolicy.requireAppAllowed(pkg);
        long now=System.currentTimeMillis(), from=ContentSignals.number(args,"from",1,now-1),to=ContentSignals.number(args,"to",from+1,now);
        if(to-from>31*ContentSignals.DAY)throw new IllegalArgumentException("INVALID_USAGE_WINDOW");
        int user=PhoneAppCatalog.currentUser();
        ProcessBuilder builder=new ProcessBuilder("/system/bin/app_process","/system/bin",AppUsageProbe.class.getName(),Integer.toString(user),pkg,Long.toString(from),Long.toString(to));
        builder.environment().put("CLASSPATH",System.getProperty("java.class.path"));
        Process process=builder.redirectErrorStream(true).start();
        ExecutorService reader=Executors.newSingleThreadExecutor(r->{Thread t=new Thread(r,"usage-probe");t.setDaemon(true);return t;});
        Future<String> output=reader.submit(()->{byte[] bytes=process.getInputStream().readNBytes(16385);if(bytes.length>16384)throw new IOException("USAGE_OUTPUT_LIMIT");return new String(bytes,StandardCharsets.UTF_8);});
        try {
            if(!process.waitFor(8,TimeUnit.SECONDS))throw new IOException("USAGE_QUERY_TIMEOUT");
            String value=output.get(1,TimeUnit.SECONDS),marker="TAKU_APP_USAGE:";int at=value.indexOf(marker);
            if(process.exitValue()!=0||at<0||value.indexOf(marker,at+marker.length())>=0)throw new IOException("USAGE_ACCESS_UNAVAILABLE");
            JSONObject result=new JSONObject(value.substring(at+marker.length()));
            if(result.getInt("userId")!=user||PhoneAppCatalog.currentUser()!=user)throw new IOException("ANDROID_USER_CHANGED");
            WorkspacePolicy.requireAppAllowed(pkg);
            return result;
        } finally {if(process.isAlive())process.destroyForcibly();output.cancel(true);reader.shutdownNow();}
    }
}

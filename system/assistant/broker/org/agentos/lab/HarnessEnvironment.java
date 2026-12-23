package org.agentos.lab;

import android.util.Log;
import org.json.*;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.time.DateTimeException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

/**
 * Explicit public environment facts only; no serial numbers, auth files, config or home scans.
 * Every probe is informational: a denied or failing probe reports an empty or "unknown" value
 * and never stops a thread or turn from starting.
 */
final class HarnessEnvironment {
    /** Read in process; forking getenforce costs a process and is denied by policy on some builds. */
    static File enforceFile=new File("/sys/fs/selinux/enforce");
    static File toolchain=new File("/data/local/agentos/toolchain");
    /** Answers that hold until the next boot (ro.*); a failed read is asked again. */
    static final Map<String,String> fixed=new ConcurrentHashMap<>();
    /** The toolchain files the last successful preflight verified. */
    static volatile String verifiedToolchain;
    private static String property(String key) throws InterruptedException {
        String known=fixed.get(key);
        if(known!=null)return known;
        try {
            String value=TaskBroker.command("/system/bin/getprop",key).trim();
            if(key.startsWith("ro."))fixed.put(key,value);
            return value;
        }
        catch(InterruptedException cancelled){Thread.currentThread().interrupt();throw cancelled;}
        catch(Exception unavailable){ return ""; }
    }
    static String enforcement() {
        try {
            String value=new String(Files.readAllBytes(enforceFile.toPath()),StandardCharsets.US_ASCII).trim();
            return "1".equals(value)?"Enforcing":"0".equals(value)?"Permissive":"unknown";
        } catch(Exception unavailable) { return "unknown"; }
    }
    /** Every toolchain file by path, size and change time, which a write cannot set back; null when they cannot be listed. */
    private static String toolchainFiles() {
        StringBuilder files=new StringBuilder();
        try(Stream<Path> paths=Files.walk(toolchain.toPath().toRealPath())) {
            for(Path path:(Iterable<Path>)paths.sorted()::iterator) {
                Map<String,Object> state=Files.readAttributes(path,"unix:size,ctime",LinkOption.NOFOLLOW_LINKS);
                files.append(path).append(' ').append(state.get("size")).append(' ').append(state.get("ctime")).append('\n');
            }
            return files.toString();
        } catch(Exception unreadable) {
            Log.w("TakuHarness","toolchain files cannot be listed, checking it every time: "+unreadable);
            return null;
        }
    }
    /** The preflight hashes the whole toolchain and starts a VM, so a success stands until a file changes; a second caller waits for it. */
    private static synchronized boolean nativeCompilerPrepared() throws InterruptedException {
        try {
            String files=toolchainFiles();
            if(files!=null&&files.equals(verifiedToolchain))return true;
            String status = TaskBroker.command("/system/bin/sh", "/system_ext/etc/taku/app-kit/build-native.sh", "--check-env");
            boolean ready=status.trim().endsWith("APP_KIT_STATUS=ready");
            verifiedToolchain=ready?files:null;
            return ready;
        } catch (InterruptedException cancelled) {
            Thread.currentThread().interrupt();
            throw cancelled;
        } catch (Exception unavailable) {
            return false;
        }
    }
    private static ZoneId deviceTimeZone() throws Exception {
        String id=property("persist.sys.timezone");
        if(!id.isEmpty())try { return ZoneId.of(id); } catch(DateTimeException invalid) { /* Use Android's default below. */ }
        return ZoneId.systemDefault();
    }
    /** The device itself, without anything about the current moment. */
    static JSONObject device() throws Exception {
        String lineage=property("ro.lineage.version");
        JSONObject os=new JSONObject().put("family","Android").put("distribution",lineage.isEmpty()?"AOSP":"LineageOS")
                .put("release",property("ro.build.version.release")).put("api",property("ro.build.version.sdk"))
                .put("abi",property("ro.product.cpu.abi")).put("model",property("ro.product.model"))
                .put("device",property("ro.product.device")).put("buildType",property("ro.build.type"))
                .put("imageChannel",property("ro.taku.image.channel")).put("emulator","1".equals(property("ro.kernel.qemu")));
        String enforcement=enforcement();
        JSONObject capabilities=new JSONObject().put("runtimeUid",android.os.Process.myUid())
                .put("globalSelinux",enforcement)
                .put("backgroundDisplayTool",new File("/system_ext/bin/phone-display").canExecute())
                .put("nativeCompilerPrepared",nativeCompilerPrepared())
                .put("lightAppKitPrepared",new File("/data/local/agentos/light-app-lab/free-app-kit/runtime/esbuild").canExecute())
                .put("productionIsolationVerified",false);
        return new JSONObject().put("os",os).put("capabilities",capabilities);
    }
    static JSONObject collect(JSONObject request) throws Exception {
        JSONObject current=HarnessTime.current(Instant.now(),deviceTimeZone(),request.optLong("createdAt",0))
                .put("backgroundDisplayId",request.optString("displayId"))
                .put("foreground",request.optString("foreground"))
                .put("includeScreenshot",!request.has("conversationId")||request.optBoolean("includeScreenshot",false))
                .put("responseStyle",request.optString("responseStyle","concise"))
                .put("outputMode",request.has("conversationId")?"conversation":"task-schema");
        JSONObject result=device().put("current",current);
        if(!request.optBoolean("omitAppCatalog")){
            try{result.put("apps",PhoneAppCatalog.summary().put("available",true));}
            catch(InterruptedException cancelled){Thread.currentThread().interrupt();throw cancelled;}
            catch(Exception unavailable){result.put("apps",new JSONObject().put("available",false).put("deviceScope","this_android_device")
                    .put("discoveryTool","taku_phone.apps").put("reason","APP_DISCOVERY_UNAVAILABLE")
                    .put("instruction","Read actual apps with taku_phone.apps before app planning; do not guess installed packages or inspect another device."));}
        }
        return result;
    }
}

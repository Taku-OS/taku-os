package org.agentos.lab;

import org.json.*;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.time.ZoneId;
import java.time.DateTimeException;

/**
 * Explicit public environment facts only; no serial numbers, auth files, config or home scans.
 * Every probe is informational: a denied or failing probe reports an empty or "unknown" value
 * and never stops a thread or turn from starting.
 */
final class HarnessEnvironment {
    /** Read in process; forking getenforce costs a process and is denied by policy on some builds. */
    static File enforceFile=new File("/sys/fs/selinux/enforce");
    private static String property(String key) throws InterruptedException {
        try { return TaskBroker.command("/system/bin/getprop",key).trim(); }
        catch(InterruptedException cancelled){Thread.currentThread().interrupt();throw cancelled;}
        catch(Exception unavailable){ return ""; }
    }
    static String enforcement() {
        try {
            String value=new String(Files.readAllBytes(enforceFile.toPath()),StandardCharsets.US_ASCII).trim();
            return "1".equals(value)?"Enforcing":"0".equals(value)?"Permissive":"unknown";
        } catch(Exception unavailable) { return "unknown"; }
    }
    private static boolean nativeCompilerPrepared(String enforcement) throws InterruptedException {
        // The enforcing worker policy denies execution from taku_data_file. A successful
        // probe as the broker could not grant that capability to the worker.
        if (!"Permissive".equals(enforcement)) return false;
        try {
            String status = TaskBroker.command("/system/bin/sh", "/system_ext/etc/taku/app-kit/build-native.sh", "--check-env");
            return status.trim().endsWith("APP_KIT_STATUS=ready");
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
    static JSONObject collect(JSONObject request) throws Exception {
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
                .put("nativeCompilerPrepared",nativeCompilerPrepared(enforcement))
                .put("lightAppKitPrepared",new File("/data/local/agentos/light-app-lab/free-app-kit/runtime/esbuild").canExecute())
                .put("productionIsolationVerified",false);
        JSONObject current=HarnessTime.current(Instant.now(),deviceTimeZone(),request.optLong("createdAt",0))
                .put("backgroundDisplayId",request.optString("displayId"))
                .put("foreground",request.optString("foreground"))
                .put("includeScreenshot",!request.has("conversationId")||request.optBoolean("includeScreenshot",false))
                .put("responseStyle",request.optString("responseStyle","concise"))
                .put("outputMode",request.has("conversationId")?"conversation":"task-schema");
        JSONObject result=new JSONObject().put("os",os).put("capabilities",capabilities).put("current",current);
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

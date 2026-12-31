package org.agentos.assistant;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

public final class UpdaterLogicTest {
    public static void main(String[] args) {
        Set<String> read = new HashSet<>();
        Map<String,Object> result = UpdaterLogic.os(new UpdaterLogic.Source() {
            public String property(String name) { read.add(name); return name.equals("ro.taku.product.name") ? "TakuOS" : name.equals("ro.taku.product.version") ? "1.4.4" : ""; }
            public String androidRelease() { return "16"; } public int sdkInt() { return 36; }
            public String fingerprint() { return "test/fingerprint"; } public String device() { return "tokay"; }
        });
        if (result.size()!=16 || !result.get("productName").equals("TakuOS") || !result.get("productVersion").equals("1.4.4")
                || result.get("channel")!=null || result.get("lineageVersion")!=null || !result.get("device").equals("tokay")
                || !result.get("sdkInt").equals(36) || read.size()!=13 || read.contains("persist.sys.account")) throw new AssertionError(result);
        UpdaterLogic.validate("status",Map.of());
        for (String action : new String[]{"check","download","install","reboot"}) {
            try { UpdaterLogic.validate(action,Map.of()); throw new AssertionError(action); }
            catch (IllegalArgumentException e) { if (!e.getMessage().equals("UPDATER_ACTION_UNSUPPORTED")) throw e; }
        }
        try { UpdaterLogic.validate("status",Map.of("force",true)); throw new AssertionError(); }
        catch (IllegalArgumentException e) { if (!e.getMessage().equals("INVALID_ARGUMENT")) throw e; }
        if (!UpdaterLogic.OTA_REASON.contains("no network check") || UpdaterLogic.nullable("unknown")!=null) throw new AssertionError();
        System.out.println("UpdaterLogicTest: property allowlist, null facts, build fallback and read-only boundary passed");
    }
}

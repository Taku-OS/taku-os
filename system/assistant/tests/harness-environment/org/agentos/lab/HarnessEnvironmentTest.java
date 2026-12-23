package org.agentos.lab;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.JSONObject;

/** Environment probes are facts for the prompt; a denied probe must never fail thread/start. */
public final class HarnessEnvironmentTest {
    private static int checks;
    private static void check(boolean value, String reason) {
        checks++;
        if (!value) throw new AssertionError(reason);
    }

    public static void main(String[] args) throws Exception {
        File dir = Files.createTempDirectory("harness-environment").toFile();
        File enforce = new File(dir, "enforce");
        HarnessEnvironment.enforceFile = enforce;
        File compiler = new File(dir, "toolchain/ecj.jar");
        compiler.getParentFile().mkdir();
        Files.write(compiler.toPath(), new byte[]{1});
        HarnessEnvironment.toolchain = compiler.getParentFile();
        TaskBroker.properties.put("ro.build.version.release", "17");
        TaskBroker.properties.put("ro.product.model", "Pixel 9");
        TaskBroker.properties.put("ro.lineage.version", "24.0");

        Files.write(enforce.toPath(), "1".getBytes(StandardCharsets.US_ASCII));
        JSONObject ok = HarnessEnvironment.collect(new JSONObject().put("omitAppCatalog", true));
        check(ok.getJSONObject("capabilities").getString("globalSelinux").equals("Enforcing"), "1 is Enforcing");
        check(ok.getJSONObject("capabilities").getBoolean("nativeCompilerPrepared"), "Enforcing images probe the ROM tools");
        check(ok.getJSONObject("os").getString("distribution").equals("LineageOS"), "Lineage version is read");
        check(!TaskBroker.commands.contains("/system/bin/getenforce"), "Enforcement is read in process, not by forking getenforce");

        Files.write(enforce.toPath(), "0\n".getBytes(StandardCharsets.US_ASCII));
        check(HarnessEnvironment.enforcement().equals("Permissive"), "0 is Permissive");
        JSONObject request = new JSONObject().put("omitAppCatalog", true);
        check(HarnessEnvironment.collect(request).getJSONObject("capabilities").getBoolean("nativeCompilerPrepared"),
                "Permissive development image passes the actual builder preflight");
        TaskBroker.commands.clear();
        JSONObject again = HarnessEnvironment.device();
        check(TaskBroker.commands.isEmpty(), "Nothing changed, so a new conversation runs no process");
        check(again.toString().equals(new JSONObject().put("os", ok.getJSONObject("os"))
                .put("capabilities", again.getJSONObject("capabilities")).toString()), "Remembered facts are the observed ones");
        HarnessEnvironment.verifiedToolchain = null;
        TaskBroker.compilerMs = 200;
        Thread first = new Thread(() -> { try { HarnessEnvironment.device(); } catch (Exception failed) { throw new AssertionError(failed); } });
        first.start();
        HarnessEnvironment.device();
        first.join();
        TaskBroker.compilerMs = 0;
        check(TaskBroker.commands.equals(java.util.List.of("/system/bin/sh")), "Two callers at once share one preflight");
        TaskBroker.compilerStatus = null;
        var modified = Files.getLastModifiedTime(compiler.toPath());
        Thread.sleep(20);
        Files.write(compiler.toPath(), new byte[]{2});
        Files.setLastModifiedTime(compiler.toPath(), modified);
        check(!HarnessEnvironment.collect(request).getJSONObject("capabilities").getBoolean("nativeCompilerPrepared"),
                "A changed tool is checked again, and a failed preflight disables native routing");
        TaskBroker.compilerStatus = "APP_KIT_STATUS=ready";
        check(HarnessEnvironment.device().getJSONObject("capabilities").getBoolean("nativeCompilerPrepared"),
                "A failure is not remembered");
        Files.delete(compiler.toPath());
        compiler.getParentFile().delete();
        // Files that cannot be listed: the preflight alone decides, every time, as it did before.
        for (int i = 0; i < 2; i++) {
            TaskBroker.commands.clear();
            check(HarnessEnvironment.device().getJSONObject("capabilities").getBoolean("nativeCompilerPrepared")
                    && TaskBroker.commands.equals(java.util.List.of("/system/bin/sh")), "Unlisted tools are checked every time");
        }
        TaskBroker.compilerStatus = null;
        check(!HarnessEnvironment.device().getJSONObject("capabilities").getBoolean("nativeCompilerPrepared"),
                "A removed toolchain is not prepared");
        HarnessEnvironment.fixed.clear(); // As after a restart.

        // Enforcing device regression: selinuxfs unreadable and Lineage/attestation props denied.
        enforce.delete();
        TaskBroker.denied.add("ro.lineage.version");
        TaskBroker.denied.add("ro.product.model");
        TaskBroker.denied.add("persist.sys.timezone");
        JSONObject denied = HarnessEnvironment.collect(new JSONObject().put("omitAppCatalog", true).put("conversationId", "t1"));
        check(denied.getJSONObject("capabilities").getString("globalSelinux").equals("unknown"), "Unreadable selinuxfs reports unknown");
        check(!denied.getJSONObject("capabilities").getBoolean("nativeCompilerPrepared"), "Unknown worker policy fails closed");
        check(denied.getJSONObject("os").getString("model").isEmpty(), "Denied property reports empty");
        check(denied.getJSONObject("os").getString("distribution").equals("AOSP"), "Denied Lineage version falls back");
        check(denied.getJSONObject("os").getString("release").equals("17"), "Readable properties are still reported");
        check(denied.getJSONObject("current").getString("outputMode").equals("conversation"), "Current context is still built");

        // Cancellation is not a probe failure: it still stops the caller.
        TaskBroker.interrupt = true;
        boolean cancelled = false;
        try {
            HarnessEnvironment.collect(new JSONObject().put("omitAppCatalog", true));
        } catch (InterruptedException expected) {
            cancelled = Thread.interrupted();
        }
        check(cancelled, "Interruption propagates with the interrupt flag restored");
        System.out.println("HarnessEnvironmentTest passed " + checks + " checks");
    }
}

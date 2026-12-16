package org.agentos.lab;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.json.*;

/** Dispatch approved foreground searches without acquiring a background screen. */
final class PhoneFoodDelivery {
    interface DeviceOps {
        JSONObject launchForeground(JSONObject call, JSONObject plan, String pkg) throws Exception;
    }

    static final DeviceOps DEVICE_OPS = new OnDeviceOps();

    static JSONObject execute(JSONObject call, String mode, boolean approved) throws Exception {
        return execute(call, mode, approved, DEVICE_OPS);
    }

    static JSONObject execute(JSONObject call, String mode, boolean approved, DeviceOps ops) throws Exception {
        JSONObject args = call.getJSONObject("arguments");
        FoodDeliveryTool.gate(args, mode, approved);

        JSONObject result = FoodDeliveryTool.execute(args, mode, approved);
        if (FoodDeliveryTool.launchesApp(args)) {
            String pkg = FoodDeliveryTool.packageName(args.getString("platform"));
            return ops.launchForeground(call, result, pkg);
        }
        return result;
    }

    private static final class OnDeviceOps implements DeviceOps {
        private static JSONObject callGateway(String method, JSONObject payload, String errPrefix) throws Exception {
            Process process = new ProcessBuilder("/system/bin/content", "call", "--user", "0",
                    "--uri", "content://org.agentos.assistant.agent-gateway",
                    "--method", method, "--arg", payload.toString())
                    .redirectErrorStream(true).start();
            FutureTask<String> read = new FutureTask<>(() -> {
                try (InputStream in = process.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (out.size() + n > 200_000) throw new IOException(errPrefix + "_RESULT_TOO_LARGE");
                        out.write(buf, 0, n);
                    }
                    return out.toString("UTF-8");
                }
            });
            Thread reader = new Thread(read, "food-gateway-" + method);
            reader.setDaemon(true);
            reader.start();
            try {
                if (!process.waitFor(8, TimeUnit.SECONDS)) throw new IOException(errPrefix + "_TIMEOUT");
                String output = read.get(1, TimeUnit.SECONDS);
                int start = output.indexOf("result="), end = output.lastIndexOf("}]");
                if (process.exitValue() != 0 || start < 0 || end < start) throw new IOException(errPrefix + "_UNAVAILABLE");
                JSONObject envelope = new JSONObject(output.substring(start + 7, end).trim());
                if (!envelope.optBoolean("ok")) throw new IOException(envelope.optString("code", errPrefix + "_UNAVAILABLE"));
                return envelope.getJSONObject("result");
            } finally {
                process.destroyForcibly();
                read.cancel(true);
            }
        }

        @Override
        public JSONObject launchForeground(JSONObject call, JSONObject plan, String pkg) throws Exception {
            PhoneTextInput.AUTOMATION_LOCK.lockInterruptibly();
            try {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                try (CleanupWork.Held ignored = NativeBridge.lock()) {
                    if (!NativeBridge.phoneTurnActive(call)) throw FoodDeliveryTool.invalid("TURN_STOPPED");
                    if ("readOnly".equals(NativeBridge.phonePermission(call.optString("threadId"))))
                        throw FoodDeliveryTool.invalid("READ_ONLY");
                }
                WorkspacePolicy.requireAppAllowed(pkg);
                PhoneAppCatalog.requireLaunchable(pkg);
                DiningPollInput.requireAutomationAvailable();
                int user = PhoneAppCatalog.currentUser();
                for (var task : PhoneTasks.DEVICE.list()) {
                    if (pkg.equals(task.packageName()) && task.displayId() != 0) {
                        throw FoodDeliveryTool.invalid("HELD_ON_ANOTHER_SCREEN");
                    }
                }
                String url = plan.getJSONObject("intent").getString("url");
                JSONObject launched = callGateway("nativeFoodLaunch",
                        new JSONObject().put("packageName", pkg).put("url", url), "FOOD_DELIVERY_LAUNCH");
                boolean fallbackHome = launched.optBoolean("fallbackToAppHome", false);
                return plan.put("launched", true)
                        .put("displayId", 0)
                        .put("backgroundScreenUsed", false)
                        .put("fallbackToAppHome", fallbackHome)
                        .put("submitted", false)
                        .put("autoExecute", false);
            } finally {
                PhoneTextInput.AUTOMATION_LOCK.unlock();
            }
        }
    }
}

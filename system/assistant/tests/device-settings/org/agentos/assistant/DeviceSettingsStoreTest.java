package org.agentos.assistant;

import java.util.HashMap;
import java.util.Map;
import org.json.JSONObject;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public final class DeviceSettingsStoreTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private interface Action { void run() throws Exception; }
    private static void fails(String code, Action action) throws Exception {
        try { action.run(); throw new AssertionError("Expected " + code); }
        catch (IllegalArgumentException | IllegalStateException | SecurityException expected) { check(code.equals(expected.getMessage()), expected.toString()); }
    }
    private static JSONObject call(Fake source, String method, String input) throws Exception { return DeviceSettingsStore.call(source, method, new JSONObject(input)); }
    private static final class Fake implements DeviceSettingsStore.Source {
        DeviceSettingsStore.Battery battery = new DeviceSettingsStore.Battery(75, 100, 2, 2, 315, 4210, true);
        DeviceSettingsStore.Storage storage = new DeviceSettingsStore.Storage(1000, 250);
        DeviceSettingsStore.Display display = new DeviceSettingsStore.Display(100, "auto", true, 60000);
        Map<String, DeviceSettingsStore.Volume> volumes = new HashMap<>();
        DeviceSettingsStore.Dnd dnd = new DeviceSettingsStore.Dnd("off", 1, 0, true);
        DeviceSettingsStore.Connectivity connectivity = new DeviceSettingsStore.Connectivity(true, "on", "on", false);
        int writes, reads, connectivityReads, delayReads, ringer = 2, ringerDelay; Integer pendingRinger; boolean noTitles; long clock;
        boolean accepts = true, ignoreWrites, deny, interrupt, missingBattery;
        Boolean pendingWifi, pendingBluetooth;
        Fake() { for (String stream : DeviceSettingsLogic.STREAMS) volumes.put(stream, new DeviceSettingsStore.Volume(5, 0, 10, false)); }
        final CountDownLatch locating = new CountDownLatch(1), located = new CountDownLatch(1);
        @Override public JSONObject diningArea() throws Exception {
            locating.countDown();
            if (!located.await(3, TimeUnit.SECONDS)) throw new IllegalStateException("LOCATION_GEOCODER_TIMEOUT");
            return new JSONObject().put("area", "Oakland, California").put("countryCode", "US");
        }
        private void read() { reads++; if (deny) throw new SecurityException("sensitive platform exception"); }
        @Override public DeviceSettingsStore.Battery battery() { read(); return missingBattery ? null : battery; }
        @Override public DeviceSettingsStore.Storage storage() { read(); return storage; }
        @Override public DeviceSettingsStore.Display display() { read(); return display; }
        @Override public boolean putDisplay(String field, Object value) {
            writes++; if (!accepts || ignoreWrites) return accepts;
            display = new DeviceSettingsStore.Display(field.equals("brightness") ? ((Number) value).intValue() : display.brightness(),
                    field.equals("brightnessMode") ? (String) value : display.brightnessMode(), field.equals("autoRotate") ? (Boolean) value : display.autoRotate(),
                    field.equals("screenTimeoutMs") ? ((Number) value).intValue() : display.screenTimeoutMs());
            return true;
        }
        @Override public DeviceSettingsStore.Volume volume(String stream) { read(); return volumes.get(stream); }
        @Override public int ringerMode() { read(); if (pendingRinger != null && ringerDelay-- <= 0) { ringer = pendingRinger; pendingRinger = null; } return ringer; }
        @Override public String ringtoneTitle(int type) { return noTitles ? null : switch (type) { case 1 -> "Orion"; case 2 -> "Argon"; default -> "Hassium"; }; }
        @Override public void setRingerMode(int mode) { writes++; if (deny) throw new SecurityException("secret"); if (!ignoreWrites) pendingRinger = mode; }
        @Override public void setVolume(String stream, int level) {
            writes++; if (deny) throw new SecurityException("secret"); if (ignoreWrites) return;
            var old = volumes.get(stream); volumes.put(stream, new DeviceSettingsStore.Volume(level, old.min(), old.max(), level == 0));
        }
        @Override public DeviceSettingsStore.Dnd dnd() { read(); return dnd; }
        @Override public void setDnd(String mode) {
            writes++; if (!dnd.policyAccessGranted()) throw new SecurityException("secret"); if (ignoreWrites) return;
            int filter = Map.of("off", 1, "priority", 2, "none", 3, "alarms", 4).get(mode);
            dnd = new DeviceSettingsStore.Dnd(mode, filter, Map.of("off", 0, "priority", 1, "none", 2, "alarms", 3).get(mode), true);
        }
        @Override public DeviceSettingsStore.Connectivity connectivity() {
            read(); connectivityReads++;
            if (delayReads-- <= 0 && !ignoreWrites) {
                connectivity = new DeviceSettingsStore.Connectivity(pendingWifi == null ? connectivity.wifi() : pendingWifi,
                        pendingWifi == null ? connectivity.wifiState() : pendingWifi ? "on" : "off",
                        pendingBluetooth == null ? connectivity.bluetooth() : pendingBluetooth ? "on" : "off", connectivity.airplaneMode());
                pendingWifi = null; pendingBluetooth = null;
            }
            return connectivity;
        }
        @Override public boolean setWifi(boolean enabled) {
            writes++; if (!accepts) return false; pendingWifi = enabled;
            connectivity = new DeviceSettingsStore.Connectivity(false, enabled ? "turning_on" : "turning_off", connectivity.bluetooth(), connectivity.airplaneMode()); return true;
        }
        @Override public boolean setBluetooth(boolean enabled) {
            writes++; if (!accepts) return false; pendingBluetooth = enabled;
            connectivity = new DeviceSettingsStore.Connectivity(connectivity.wifi(), connectivity.wifiState(), enabled ? "turning_on" : "turning_off", connectivity.airplaneMode()); return true;
        }
        @Override public long elapsedMs() { return clock; }
        CountDownLatch verifying, resume;
        @Override public void pause(long millis) throws InterruptedException {
            if (verifying != null) {
                verifying.countDown();
                if (!resume.await(3, TimeUnit.SECONDS)) throw new AssertionError("Read blocked by verification");
            }
            if (interrupt) throw new InterruptedException(); clock += millis; }
    }
    private static void independentReadDuringVerification() throws Exception {
        Fake source = new Fake();
        source.delayReads = 2;
        source.verifying = new CountDownLatch(1);
        source.resume = new CountDownLatch(1);
        JSONObject request = new JSONObject().put("wifi", false);
        JSONObject ticket = DeviceSettingsStore.dispatch(1000, source, "connectivity/set", request);
        try {
            check(ticket.getBoolean("pending") && source.verifying.await(2, TimeUnit.SECONDS), "Write verification runs on worker");
            fails("OPERATION_BUSY", () -> DeviceSettingsStore.dispatch(2000, source, "connectivity/set", request));
            fails("OPERATION_NOT_FOUND", () -> DeviceSettingsStore.dispatch(2000, source, "operation/status", ticket));
            fails("OPERATION_NOT_CANCELLABLE", () -> DeviceSettingsStore.dispatch(1000, source, "operation/cancel", ticket));
            var read = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try { return DeviceSettingsStore.dispatch(1000, source, "status", new JSONObject().put("section", "battery")); }
                catch (Exception failure) { throw new RuntimeException(failure); }
            });
            check(!read.get(1, TimeUnit.SECONDS).optBoolean("pending"), "An unrelated read finishes while verification is paused");
        } finally { source.resume.countDown(); }
        JSONObject result = awaitResult(source, ticket);
        check(result.has("connectivity"), "Verified result becomes visible");
        check(DeviceSettingsStore.dispatch(1000, source, "operation/status", ticket).similar(result), "Repeat status leaves original result unchanged");
    }

    private static JSONObject awaitResult(Fake source, JSONObject ticket) throws Exception {
        JSONObject result;
        long start = System.nanoTime();
        do {
            Thread.sleep(5);
            result = DeviceSettingsStore.dispatch(1000, source, "operation/status", ticket);
        } while (result.optBoolean("pending") && System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2));
        check(!result.optBoolean("pending"), "Operation finished before timeout");
        return result;
    }

    private static void independentReadDuringLocation() throws Exception {
        Fake source = new Fake();
        String method = "location/dining_area";
        fails("LOCATION_AREA_UNAVAILABLE", () -> DeviceSettingsStore.dispatch(1000, source, method, new JSONObject().put("city", "ignored")));
        JSONObject ticket = DeviceSettingsStore.dispatch(1000, source, method, new JSONObject());
        try {
            check(ticket.getBoolean("pending") && source.locating.await(1, TimeUnit.SECONDS), "Location returns a worker ticket");
            fails("OPERATION_BUSY", () -> DeviceSettingsStore.dispatch(1000, source, method, new JSONObject()));
            fails("OPERATION_NOT_FOUND", () -> DeviceSettingsStore.dispatch(2000, source, "operation/status", ticket));
            fails("OPERATION_NOT_FOUND", () -> DeviceSettingsStore.dispatch(2000, source, "operation/cancel", ticket));
            JSONObject read = DeviceSettingsStore.dispatch(1000, source, "status", new JSONObject().put("section", "battery"));
            check(read.has("battery") && DeviceSettingsStore.dispatch(1000, source, "operation/status", ticket).getBoolean("pending"),
                    "Battery status completes while the geocoder is still blocked");
            DeviceSettingsStore.dispatch(1000, source, "operation/cancel", ticket);
            fails("OPERATION_CANCELLED", () -> awaitResult(source, ticket));
        } finally { source.located.countDown(); }
        JSONObject result = awaitResult(source, DeviceSettingsStore.dispatch(1000, source, method, new JSONObject()));
        check(result.length() == 2 && "Oakland, California".equals(result.getString("area"))
                && "US".equals(result.getString("countryCode")), "The next ticket returns only the coarse area");
    }

    public static void main(String[] args) throws Exception {
        independentReadDuringLocation();
        independentReadDuringVerification();
        Fake all = new Fake(); JSONObject status = call(all, "status", "{}");
        check(status.length() == 7 && all.writes == 0, "All seven authoritative sections, no writes");
        JSONObject battery = status.getJSONObject("battery");
        check(battery.getDouble("percentage") == 75 && battery.getDouble("temperatureC") == 31.5 && battery.getInt("voltageMv") == 4210
                && battery.getBoolean("charging") && battery.getBoolean("powerSaveMode") && battery.getString("status").equals("charging"), "Battery units and state");
        check(status.getJSONObject("storage").getLong("usedBytes") == 750 && status.getJSONObject("storage").getDouble("usedPercent") == 75, "Storage math");
        check(status.getJSONObject("volume").length() == 5 && status.getJSONObject("volume").getJSONObject("alarm").getInt("max") == 10, "Each stream plus ringer mode");
        for (String section : DeviceSettingsLogic.SECTIONS) check(call(new Fake(), "status", "{\"section\":\"" + section + "\"}").length() == 1, "Scoped read " + section);
        JSONObject sound = status.getJSONObject("sound");
        check(sound.getString("ringerMode").equals("normal") && sound.getInt("ringerModeCode") == 2
                && sound.getString("ringtoneTitle").equals("Orion") && sound.getString("notificationTitle").equals("Argon")
                && sound.getString("alarmTitle").equals("Hassium"), "Read authoritative mode and default titles without writes");
        Fake ringing = new Fake(); ringing.noTitles = true;
        check(call(ringing, "status", "{\"section\":\"sound\"}").getJSONObject("sound").isNull("ringtoneTitle"), "Unset ringtone stays null");
        ringing.ringer = -1;
        sound = call(ringing, "status", "{\"section\":\"sound\"}").getJSONObject("sound");
        check(sound.getString("ringerMode").equals("unknown") && sound.isNull("ringerModeCode"), "Unknown mode is not normal");
        for (String mode : new String[]{"vibrate", "silent", "normal"}) {
            ringing.ringerDelay = 3;
            sound = call(ringing, "sound/set", "{\"ringerMode\":\"" + mode + "\"}").getJSONObject("sound");
            check(sound.getString("ringerMode").equals(mode), "Ringer readback " + mode);
        }
        check(ringing.clock > 0 && ringing.clock <= 9000, "Ringer bounded async retry");
        ringing.ignoreWrites = true;
        fails("SETTINGS_UPDATE_NOT_VERIFIED", () -> call(ringing, "sound/set", "{\"ringerMode\":\"silent\"}"));
        fails("INVALID_RINGER_MODE", () -> call(ringing, "sound/set", "{\"ringerMode\":0}"));
        ringing.deny = true;
        fails("SETTINGS_PERMISSION_DENIED", () -> call(ringing, "sound/set", "{\"ringerMode\":\"silent\"}"));
        Fake missing = new Fake(); missing.missingBattery = true;
        fails("SETTINGS_SOURCE_UNAVAILABLE", () -> call(missing, "status", "{}"));
        check(call(missing, "status", "{\"section\":\"storage\"}").has("storage"), "Scoped read does not depend on unrelated battery");
        missing.battery = new DeviceSettingsStore.Battery(-1, -1, 1, null, null, null, false); missing.missingBattery = false;
        battery = call(missing, "status", "{\"section\":\"battery\"}").getJSONObject("battery");
        check(battery.isNull("percentage") && battery.isNull("level") && battery.isNull("temperatureC") && battery.isNull("plugged"), "Absent telemetry stays null");
        for (int value : new int[]{3, 4, 5}) {
            missing.battery = new DeviceSettingsStore.Battery(50, 100, value, 1, 300, 4000, false);
            check(!call(missing, "status", "{\"section\":\"battery\"}").getJSONObject("battery").getBoolean("charging"), "Plug alone does not mean charging");
        }
        missing.storage = new DeviceSettingsStore.Storage(0, 0);
        fails("SETTINGS_SOURCE_UNAVAILABLE", () -> call(missing, "status", "{\"section\":\"storage\"}"));
        Fake display = new Fake(); JSONObject saved = call(display, "display/set", "{\"brightness\":128}").getJSONObject("display");
        check(saved.getInt("brightness") == 128 && saved.getString("brightnessMode").equals("auto") && display.writes == 1, "Brightness alone retains auto mode and returns both");
        saved = call(display, "display/set", "{\"brightnessMode\":\"manual\",\"autoRotate\":false,\"screenTimeoutMs\":15000}").getJSONObject("display");
        check(saved.getString("brightnessMode").equals("manual") && !saved.getBoolean("autoRotate") && saved.getInt("screenTimeoutMs") == 15000, "Display patch readback");
        Fake ignored = new Fake(); ignored.ignoreWrites = true;
        fails("SETTINGS_UPDATE_NOT_VERIFIED", () -> call(ignored, "display/set", "{\"brightness\":200}"));
        Fake rejected = new Fake(); rejected.accepts = false;
        fails("SETTINGS_UPDATE_NOT_VERIFIED", () -> call(rejected, "display/set", "{\"brightness\":100}"));
        Fake invalid = new Fake();
        fails("INVALID_TIMEOUT", () -> call(invalid, "display/set", "{\"brightness\":200,\"screenTimeoutMs\":1}"));
        check(invalid.writes == 0 && invalid.reads == 0, "Validate entire patch before reading/writing");
        Fake volume = new Fake(); volume.volumes.put("alarm", new DeviceSettingsStore.Volume(5, 1, 7, false));
        fails("INVALID_VOLUME_LEVEL", () -> call(volume, "volume/set", "{\"stream\":\"alarm\",\"level\":0}"));
        fails("INVALID_VOLUME_LEVEL", () -> call(volume, "volume/set", "{\"stream\":\"alarm\",\"level\":8}"));
        check(volume.writes == 0, "Stream-specific range checked before write");
        for (String stream : DeviceSettingsLogic.STREAMS) {
            saved = call(volume, "volume/set", "{\"stream\":\"" + stream + "\",\"level\":7}").getJSONObject("volume");
            check(saved.getInt("level") == 7 && saved.getString("stream").equals(stream), "Verify stream " + stream);
        }
        fails("SETTINGS_UPDATE_NOT_VERIFIED", () -> call(ignored, "volume/set", "{\"stream\":\"media\",\"level\":1}"));
        Fake dnd = new Fake();
        for (String mode : new String[]{"priority", "none", "alarms", "off"})
            check(call(dnd, "dnd/set", "{\"mode\":\"" + mode + "\"}").getJSONObject("dnd").getString("mode").equals(mode), "DND effective readback " + mode);
        dnd.dnd = new DeviceSettingsStore.Dnd("off", 1, 0, false);
        fails("SETTINGS_PERMISSION_DENIED", () -> call(dnd, "dnd/set", "{\"mode\":\"none\"}"));
        fails("SETTINGS_UPDATE_NOT_VERIFIED", () -> call(ignored, "dnd/set", "{\"mode\":\"none\"}"));
        for (boolean airplane : new boolean[]{true, false}) {
            Fake radios = new Fake();
            fails("SETTINGS_WRITE_UNSUPPORTED", () -> call(radios, "connectivity/set", "{\"wifi\":false,\"airplaneMode\":" + airplane + "}"));
            check(radios.writes == 0 && radios.reads == 0, "Airplane unsupported before any radio effects");
        }
        Fake radios = new Fake(); radios.delayReads = 4;
        saved = call(radios, "connectivity/set", "{\"wifi\":false,\"bluetooth\":false}").getJSONObject("connectivity");
        check(!saved.getBoolean("wifi") && saved.getString("wifiState").equals("off") && saved.getString("bluetooth").equals("off")
                && radios.connectivityReads >= 5 && radios.clock > 0, "Async radio disable only succeeds at stable state");
        saved = call(radios, "connectivity/set", "{\"wifi\":true,\"bluetooth\":true}").getJSONObject("connectivity");
        check(saved.getBoolean("wifi") && saved.getString("bluetooth").equals("on"), "Enable verifies stable on");
        fails("SETTINGS_UPDATE_NOT_VERIFIED", () -> call(rejected, "connectivity/set", "{\"wifi\":true}"));
        fails("SETTINGS_UPDATE_NOT_VERIFIED", () -> call(rejected, "connectivity/set", "{\"bluetooth\":true}"));
        fails("SETTINGS_UPDATE_NOT_VERIFIED", () -> call(ignored, "connectivity/set", "{\"wifi\":false,\"bluetooth\":false}"));
        check(ignored.clock >= 3000 && ignored.clock <= 12000, "Verification bounded, no fake transition success");
        Fake unknown = new Fake(); unknown.connectivity = new DeviceSettingsStore.Connectivity(true, "on", "unknown", false);
        check(call(unknown, "status", "{\"section\":\"connectivity\"}").getJSONObject("connectivity").getString("bluetooth").equals("unknown"), "Unavailable Bluetooth never means off");
        fails("SETTINGS_SOURCE_UNAVAILABLE", () -> call(unknown, "connectivity/set", "{\"wifi\":false,\"bluetooth\":false}"));
        check(unknown.writes == 0, "Unavailable requested adapter preflight before other writes");
        Fake denied = new Fake(); denied.deny = true;
        fails("SETTINGS_PERMISSION_DENIED", () -> call(denied, "status", "{}"));
        Fake interrupted = new Fake(); interrupted.ignoreWrites = true; interrupted.interrupt = true;
        fails("SETTINGS_UPDATE_NOT_VERIFIED", () -> call(interrupted, "volume/set", "{\"stream\":\"media\",\"level\":1}"));
        check(Thread.interrupted(), "Interrupt status restored");
        System.out.println("DeviceSettingsStoreTest: " + checks + " checks passed");
    }
}

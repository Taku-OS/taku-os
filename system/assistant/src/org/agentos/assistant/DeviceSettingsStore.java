package org.agentos.assistant;

import android.app.NotificationManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.PowerManager;
import android.os.StatFs;
import android.provider.Settings;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONObject;

/** Reads and verifies the same Android services/settings used by the system UI. No shadow state. */
final class DeviceSettingsStore {
    private static final long VERIFY_MS = 3000;
    record Battery(int level, int scale, int status, Integer plugged, Integer temperatureTenthsC, Integer voltageMv, boolean powerSaveMode) {}
    record Storage(long totalBytes, long availableBytes) {}
    record Display(int brightness, String brightnessMode, boolean autoRotate, int screenTimeoutMs) {}
    record Volume(int level, int min, int max, boolean muted) {}
    record Dnd(String mode, int interruptionFilter, int zenMode, boolean policyAccessGranted) {}
    record Connectivity(boolean wifi, String wifiState, String bluetooth, boolean airplaneMode) {}

    interface Source {
        Battery battery();
        Storage storage();
        Display display();
        boolean putDisplay(String field, Object value);
        Volume volume(String stream);
        int ringerMode();
        void setVolume(String stream, int level);
        Dnd dnd();
        void setDnd(String mode);
        Connectivity connectivity();
        boolean setWifi(boolean enabled);
        boolean setBluetooth(boolean enabled);
        default long elapsedMs() { return System.nanoTime() / 1_000_000; }
        default void pause(long millis) throws InterruptedException { Thread.sleep(millis); }
    }

    private static final NativeProviderJobs JOBS = new NativeProviderJobs("DeviceSettingsWrite", 4, 2);

    static JSONObject dispatch(int uid, Context context, String method, JSONObject input) throws Exception {
        return dispatch(uid, new Device(context), method, input);
    }

    static JSONObject dispatch(int uid, Source source, String method, JSONObject input) throws Exception {
        String resource = switch (method == null ? "" : method) {
            case "display/set", "volume/set", "dnd/set", "connectivity/set" -> method;
            default -> null;
        };
        if (resource != null || NativeProviderJobs.handles(method))
            return JOBS.call(uid, method, input, resource, false, () -> call(source, method, input));
        return call(source, method, input);
    }

    static JSONObject call(Source source, String method, JSONObject input) throws Exception {
        Map<String, Object> fields = new LinkedHashMap<>();
        for (var keys = input.keys(); keys.hasNext();) { String key = keys.next(); fields.put(key, input.get(key)); }
        DeviceSettingsLogic.validate(method, fields);
        try {
            return switch (method) {
                case "status" -> status(source, (String) fields.getOrDefault("section", "all"));
                case "display/set" -> setDisplay(source, fields);
                case "volume/set" -> setVolume(source, (String) fields.get("stream"), fields.get("level"));
                case "dnd/set" -> setDnd(source, (String) fields.get("mode"));
                case "connectivity/set" -> setConnectivity(source, fields);
                default -> throw new IllegalArgumentException("SETTINGS_ACTION_UNSUPPORTED");
            };
        } catch (SecurityException denied) { throw new SecurityException("SETTINGS_PERMISSION_DENIED"); }
        catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt(); throw new IllegalStateException("SETTINGS_UPDATE_NOT_VERIFIED");
        }
    }

    private static JSONObject status(Source source, String section) throws Exception {
        JSONObject result = new JSONObject();
        for (String name : DeviceSettingsLogic.SECTIONS) if (section.equals("all") || section.equals(name)) {
            result.put(name, switch (name) {
                case "battery" -> battery(require(source.battery()));
                case "storage" -> storage(require(source.storage()));
                case "display" -> display(require(source.display()));
                case "volume" -> volumes(source);
                case "dnd" -> dnd(require(source.dnd()));
                case "connectivity" -> connectivity(require(source.connectivity()));
                default -> throw new IllegalStateException("SETTINGS_SOURCE_UNAVAILABLE");
            });
        }
        return result;
    }

    private static JSONObject setDisplay(Source source, Map<String, Object> fields) throws Exception {
        require(source.display());
        for (var field : fields.entrySet()) if (!source.putDisplay(field.getKey(), field.getValue())) unverified();
        JSONObject actual = display(require(source.display()));
        for (var field : fields.entrySet()) {
            Object saved = actual.get(field.getKey()), requested = field.getValue();
            boolean equal = requested instanceof Number n && saved instanceof Number s ? n.longValue() == s.longValue() : requested.equals(saved);
            if (!equal) unverified();
        }
        return new JSONObject().put("display", actual);
    }
    private static JSONObject setVolume(Source source, String stream, Object value) throws Exception {
        Volume before = require(source.volume(stream));
        int level = DeviceSettingsLogic.integer(value, before.min(), before.max(), "INVALID_VOLUME_LEVEL");
        source.setVolume(stream, level);
        long deadline = source.elapsedMs() + VERIFY_MS;
        do {
            Volume actual = require(source.volume(stream));
            if (actual.level() == level) return new JSONObject().put("volume", new JSONObject().put("stream", stream)
                    .put("level", actual.level()).put("min", actual.min()).put("max", actual.max())
                    .put("muted", actual.muted()).put("ringerMode", source.ringerMode()));
        } while (pause(source, deadline));
        throw new IllegalStateException("SETTINGS_UPDATE_NOT_VERIFIED");
    }
    private static JSONObject setDnd(Source source, String mode) throws Exception {
        require(source.dnd());
        // A policy-access check alone is not proof of denial for a platform system caller.
        // Let NotificationManager enforce access, then verify the effective filter.
        source.setDnd(mode);
        long deadline = source.elapsedMs() + VERIFY_MS;
        do {
            Dnd actual = require(source.dnd());
            if (mode.equals(actual.mode())) return new JSONObject().put("dnd", dnd(actual));
        } while (pause(source, deadline));
        throw new IllegalStateException("SETTINGS_UPDATE_NOT_VERIFIED");
    }
    private static JSONObject setConnectivity(Source source, Map<String, Object> fields) throws Exception {
        // There is no public ConnectivityManager airplane-mode setter. Never write its backing setting.
        if (fields.containsKey("airplaneMode")) throw new IllegalArgumentException("SETTINGS_WRITE_UNSUPPORTED");
        Connectivity before = require(source.connectivity());
        if (fields.containsKey("bluetooth") && !java.util.Set.of("on", "off", "turning_on", "turning_off").contains(before.bluetooth()))
            throw new IllegalStateException("SETTINGS_SOURCE_UNAVAILABLE");
        if (fields.containsKey("wifi") && before.wifiState().equals("unknown")) throw new IllegalStateException("SETTINGS_SOURCE_UNAVAILABLE");
        if (fields.containsKey("wifi") && !source.setWifi((Boolean) fields.get("wifi"))) unverified();
        if (fields.containsKey("bluetooth") && !source.setBluetooth((Boolean) fields.get("bluetooth"))) unverified();
        long deadline = source.elapsedMs() + VERIFY_MS;
        do {
            Connectivity actual = require(source.connectivity());
            boolean wifi = !fields.containsKey("wifi") || (actual.wifi() == (Boolean) fields.get("wifi")
                    && actual.wifiState().equals((Boolean) fields.get("wifi") ? "on" : "off"));
            boolean bluetooth = !fields.containsKey("bluetooth") || actual.bluetooth().equals((Boolean) fields.get("bluetooth") ? "on" : "off");
            if (wifi && bluetooth) return new JSONObject().put("connectivity", connectivity(actual));
        } while (pause(source, deadline));
        throw new IllegalStateException("SETTINGS_UPDATE_NOT_VERIFIED");
    }
    private static boolean pause(Source source, long deadline) throws InterruptedException {
        long remaining = deadline - source.elapsedMs();
        if (remaining <= 0) return false;
        source.pause(Math.min(75, remaining)); return true;
    }
    private static void unverified() { throw new IllegalStateException("SETTINGS_UPDATE_NOT_VERIFIED"); }
    private static <T> T require(T value) {
        if (value == null) throw new IllegalStateException("SETTINGS_SOURCE_UNAVAILABLE");
        return value;
    }
    private static Object nullable(Object value) { return value == null ? JSONObject.NULL : value; }
    private static JSONObject battery(Battery b) throws Exception {
        String status = switch (b.status()) {
            case BatteryManager.BATTERY_STATUS_CHARGING -> "charging";
            case BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging";
            case BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not_charging";
            case BatteryManager.BATTERY_STATUS_FULL -> "full";
            default -> "unknown";
        };
        return new JSONObject().put("level", b.level() < 0 ? JSONObject.NULL : b.level()).put("scale", b.scale() <= 0 ? JSONObject.NULL : b.scale())
                .put("percentage", b.scale() > 0 && b.level() >= 0 ? 100.0 * b.level() / b.scale() : JSONObject.NULL)
                .put("status", status).put("plugged", nullable(b.plugged())).put("charging", b.status() == BatteryManager.BATTERY_STATUS_CHARGING)
                .put("temperatureC", b.temperatureTenthsC() == null ? JSONObject.NULL : b.temperatureTenthsC() / 10.0)
                .put("voltageMv", nullable(b.voltageMv())).put("powerSaveMode", b.powerSaveMode());
    }
    private static JSONObject storage(Storage s) throws Exception {
        if (s.totalBytes() <= 0 || s.availableBytes() < 0 || s.availableBytes() > s.totalBytes()) throw new IllegalStateException("SETTINGS_SOURCE_UNAVAILABLE");
        long used = s.totalBytes() - s.availableBytes();
        return new JSONObject().put("path", "/data").put("totalBytes", s.totalBytes()).put("availableBytes", s.availableBytes())
                .put("usedBytes", used).put("usedPercent", 100.0 * used / s.totalBytes());
    }
    private static JSONObject display(Display d) throws Exception {
        return new JSONObject().put("brightness", d.brightness()).put("brightnessMode", d.brightnessMode())
                .put("autoRotate", d.autoRotate()).put("screenTimeoutMs", d.screenTimeoutMs());
    }
    private static JSONObject volume(Volume v) throws Exception {
        return new JSONObject().put("level", v.level()).put("min", v.min()).put("max", v.max()).put("muted", v.muted());
    }
    private static JSONObject volumes(Source source) throws Exception {
        JSONObject result = new JSONObject().put("ringerMode", source.ringerMode());
        for (String stream : DeviceSettingsLogic.STREAMS) result.put(stream, volume(require(source.volume(stream))));
        return result;
    }
    private static JSONObject dnd(Dnd d) throws Exception {
        return new JSONObject().put("mode", d.mode()).put("interruptionFilter", d.interruptionFilter())
                .put("zenMode", d.zenMode()).put("policyAccessGranted", d.policyAccessGranted());
    }
    private static JSONObject connectivity(Connectivity c) throws Exception {
        return new JSONObject().put("wifi", c.wifi()).put("wifiState", c.wifiState()).put("bluetooth", c.bluetooth()).put("airplaneMode", c.airplaneMode());
    }

    private static final class Device implements Source {
        private final Context context;
        private final ContentResolver resolver;
        Device(Context context) { this.context = context; resolver = context.getContentResolver(); }
        private <T> T service(Class<T> type) { return require(context.getSystemService(type)); }
        @Override public Battery battery() {
            Intent state = require(context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED)));
            return new Battery(state.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), state.getIntExtra(BatteryManager.EXTRA_SCALE, -1),
                    state.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN), extra(state, BatteryManager.EXTRA_PLUGGED),
                    extra(state, BatteryManager.EXTRA_TEMPERATURE), extra(state, BatteryManager.EXTRA_VOLTAGE), service(PowerManager.class).isPowerSaveMode());
        }
        private static Integer extra(Intent intent, String key) { return intent.hasExtra(key) ? intent.getIntExtra(key, 0) : null; }
        @Override public Storage storage() { StatFs stat = new StatFs("/data"); return new Storage(stat.getTotalBytes(), stat.getAvailableBytes()); }
        @Override public Display display() {
            try {
                int mode = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE);
                return new Display(Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS),
                        mode == Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL ? "manual" : mode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC ? "auto" : "unknown",
                        Settings.System.getInt(resolver, Settings.System.ACCELEROMETER_ROTATION) != 0,
                        Settings.System.getInt(resolver, Settings.System.SCREEN_OFF_TIMEOUT));
            } catch (Settings.SettingNotFoundException missing) { throw new IllegalStateException("SETTINGS_SOURCE_UNAVAILABLE"); }
        }
        @Override public boolean putDisplay(String field, Object value) {
            String key = switch (field) {
                case "brightness" -> Settings.System.SCREEN_BRIGHTNESS;
                case "brightnessMode" -> Settings.System.SCREEN_BRIGHTNESS_MODE;
                case "autoRotate" -> Settings.System.ACCELEROMETER_ROTATION;
                case "screenTimeoutMs" -> Settings.System.SCREEN_OFF_TIMEOUT;
                default -> throw new IllegalArgumentException("INVALID_ARGUMENT");
            };
            int number = field.equals("brightnessMode") ? (value.equals("auto") ? Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC : Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
                    : field.equals("autoRotate") ? ((Boolean) value ? 1 : 0) : ((Number) value).intValue();
            return Settings.System.putInt(resolver, key, number);
        }
        private static int stream(String name) {
            return switch (name) {
                case "media" -> AudioManager.STREAM_MUSIC;
                case "ring" -> AudioManager.STREAM_RING;
                case "alarm" -> AudioManager.STREAM_ALARM;
                case "notification" -> AudioManager.STREAM_NOTIFICATION;
                default -> throw new IllegalArgumentException("INVALID_STREAM");
            };
        }
        @Override public Volume volume(String name) {
            AudioManager audio = service(AudioManager.class); int stream = stream(name);
            return new Volume(audio.getStreamVolume(stream), audio.getStreamMinVolume(stream), audio.getStreamMaxVolume(stream), audio.isStreamMute(stream));
        }
        @Override public int ringerMode() { return service(AudioManager.class).getRingerMode(); }
        @Override public void setVolume(String name, int level) { service(AudioManager.class).setStreamVolume(stream(name), level, 0); }
        @Override public Dnd dnd() {
            NotificationManager notifications = service(NotificationManager.class);
            int filter = notifications.getCurrentInterruptionFilter();
            String mode = switch (filter) {
                case NotificationManager.INTERRUPTION_FILTER_ALL -> "off";
                case NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "priority";
                case NotificationManager.INTERRUPTION_FILTER_ALARMS -> "alarms";
                case NotificationManager.INTERRUPTION_FILTER_NONE -> "none";
                default -> "unknown";
            };
            return new Dnd(mode, filter, Settings.Global.getInt(resolver, "zen_mode", -1), notifications.isNotificationPolicyAccessGranted());
        }
        @Override public void setDnd(String mode) {
            int filter = switch (mode) {
                case "off" -> NotificationManager.INTERRUPTION_FILTER_ALL;
                case "priority" -> NotificationManager.INTERRUPTION_FILTER_PRIORITY;
                case "alarms" -> NotificationManager.INTERRUPTION_FILTER_ALARMS;
                case "none" -> NotificationManager.INTERRUPTION_FILTER_NONE;
                default -> throw new IllegalArgumentException("INVALID_DND_MODE");
            };
            service(NotificationManager.class).setInterruptionFilter(filter);
        }
        private BluetoothAdapter adapter() { return require(service(BluetoothManager.class).getAdapter()); }
        @Override public Connectivity connectivity() {
            WifiManager wifi = service(WifiManager.class);
            String bluetooth = "unknown";
            try {
                BluetoothManager manager = context.getSystemService(BluetoothManager.class);
                BluetoothAdapter adapter = manager == null ? null : manager.getAdapter();
                if (adapter != null) bluetooth = switch (adapter.getState()) {
                    case BluetoothAdapter.STATE_ON -> "on";
                    case BluetoothAdapter.STATE_OFF -> "off";
                    case BluetoothAdapter.STATE_TURNING_ON -> "turning_on";
                    case BluetoothAdapter.STATE_TURNING_OFF -> "turning_off";
                    default -> "unknown";
                };
            } catch (SecurityException denied) { bluetooth = "unknown"; }
            String wifiState = switch (wifi.getWifiState()) {
                case WifiManager.WIFI_STATE_ENABLED -> "on";
                case WifiManager.WIFI_STATE_DISABLED -> "off";
                case WifiManager.WIFI_STATE_ENABLING -> "turning_on";
                case WifiManager.WIFI_STATE_DISABLING -> "turning_off";
                default -> "unknown";
            };
            return new Connectivity(wifi.isWifiEnabled(), wifiState, bluetooth,
                    Settings.Global.getInt(resolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0);
        }
        @SuppressWarnings("deprecation")
        @Override public boolean setWifi(boolean enabled) { return service(WifiManager.class).setWifiEnabled(enabled); }
        @SuppressWarnings("deprecation")
        @Override public boolean setBluetooth(boolean enabled) { return enabled ? adapter().enable() : adapter().disable(); }
    }
    private DeviceSettingsStore() {}
}

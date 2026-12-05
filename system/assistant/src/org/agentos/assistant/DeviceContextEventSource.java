package org.agentos.assistant;

import android.app.UiModeManager;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import org.json.JSONObject;

/**
 * The `device_context` proactive event source: raw device state changes from protected system
 * broadcasts (charger connected or disconnected, a Bluetooth audio or car device connected or
 * disconnected, car mode entered or left). Each change is sent as it happens; the task service
 * debounces it (the new state must hold for 10 seconds) and applies a per-signal cooldown, so a loose
 * cable or a head unit that reconnects several times produces one event or none.
 *
 * <p>Bluetooth hardware addresses are hashed before they leave the app.
 */
public final class DeviceContextEventSource extends BroadcastReceiver {
    /** {@link UiModeManager#ACTION_ENTER_CAR_MODE} and {@link UiModeManager#ACTION_EXIT_CAR_MODE}, as switch constants. */
    static final String ENTER_CAR_MODE = "android.app.action.ENTER_CAR_MODE", EXIT_CAR_MODE = "android.app.action.EXIT_CAR_MODE";

    @Override public void onReceive(Context context, Intent intent) {
        String action = intent.getAction();
        if (action == null) return;
        JSONObject fields;
        try {
            fields = fields(context, intent, action);
        } catch (Exception malformed) {
            return;
        }
        if (fields == null) return;
        PendingResult pending = goAsync();
        new Thread(() -> {
            try { DeviceEventSources.publish("device_context", fields); }
            finally { pending.finish(); }
        }, "device-context-events").start();
    }

    static JSONObject fields(Context context, Intent intent, String action) throws Exception {
        long now = System.currentTimeMillis();
        switch (action) {
            case Intent.ACTION_POWER_CONNECTED:
                return new JSONObject().put("signal", "charging").put("state", "connected").put("plugType", plugType(context)).put("changedAt", now);
            case Intent.ACTION_POWER_DISCONNECTED:
                return new JSONObject().put("signal", "charging").put("state", "disconnected").put("changedAt", now);
            case ENTER_CAR_MODE:
                return new JSONObject().put("signal", "driving").put("state", "started").put("changedAt", now);
            case EXIT_CAR_MODE:
                return new JSONObject().put("signal", "driving").put("state", "stopped").put("changedAt", now);
            case BluetoothDevice.ACTION_ACL_CONNECTED:
            case BluetoothDevice.ACTION_ACL_DISCONNECTED: {
                BluetoothDevice device = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice.class);
                if (device == null) return null;
                String signal = bluetoothSignal(device.getBluetoothClass());
                if (signal == null) return null; // Watches, keyboards and phones are not device context.
                JSONObject fields = new JSONObject().put("signal", signal)
                        .put("state", BluetoothDevice.ACTION_ACL_CONNECTED.equals(action) ? "connected" : "disconnected")
                        .put("deviceId", DeviceEventSources.hashed(device.getAddress())).put("changedAt", now);
                String name = device.getName();
                if (name != null) fields.put("deviceName", name);
                return fields;
            }
            default:
                return null;
        }
    }

    /** `car_bluetooth` for car kits and hands-free units, `bluetooth_audio` for other audio devices, else null. */
    static String bluetoothSignal(BluetoothClass type) {
        if (type == null || type.getMajorDeviceClass() != BluetoothClass.Device.Major.AUDIO_VIDEO) return null;
        int device = type.getDeviceClass();
        if (device == BluetoothClass.Device.AUDIO_VIDEO_CAR_AUDIO || device == BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE) return "car_bluetooth";
        return "bluetooth_audio";
    }

    private static String plugType(Context context) {
        Intent battery = context.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        int plugged = battery == null ? 0 : battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
        switch (plugged) {
            case BatteryManager.BATTERY_PLUGGED_AC: return "ac";
            case BatteryManager.BATTERY_PLUGGED_USB: return "usb";
            case BatteryManager.BATTERY_PLUGGED_WIRELESS: return "wireless";
            case BatteryManager.BATTERY_PLUGGED_DOCK: return "dock";
            default: return "";
        }
    }
}

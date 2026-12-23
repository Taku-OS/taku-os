# System quick settings through Android CLI

Use standard on-device `settings`, `cmd` and `dumpsys` for everyday device controls and status. No additional `taku_phone` tool is needed. These commands reach the same settings/services as the GUI; read the value first and read it back after an authorized change. Run in the trusted device shell, with the active Android user for per-user settings. Do not treat a successful settings write as proof of hardware behavior.

Ask for user confirmation before disabling connectivity (including Wi-Fi off or airplane mode on), disconnecting Bluetooth devices, silencing alarms, or unexpectedly turning DND off/changing its interruption policy. Explicit user authorization for that exact change already counts. Preserve unrelated settings; read-only conversations do not authorize writes. A disconnect can terminate the agent's own connection, so establish how the user will reconnect before applying it.

The command syntax below is checked against the platform source; hardware and GUI readback still need verification on the deployed Android 17 image. Service availability and shell permissions vary by image. `Unknown command`, `Permission Denial`, `SecurityException`, `null`, or nonzero exit status are not successful reads or writes. Use the service's `help` for capability discovery; never invent a setting or fall back to scrolling Quick Settings.

## Battery and storage

```sh
dumpsys battery
df -h /data
```

Battery output supplies level/scale, status and AC/USB/wireless power flags. Status 2 means charging, 3 discharging, 4 not charging, 5 full; a connected power source alone does not prove active charging. Do not use `dumpsys battery set` or `unplug`: those simulate state for testing. `df` reports filesystem total/used/available space, not an inventory of downloaded documents; use [Files](files.md) to find those.

## Brightness, rotation and timeout

```sh
U=$(am get-current-user)
settings --user "$U" get system screen_brightness
settings --user "$U" get system screen_brightness_mode
settings --user "$U" get system accelerometer_rotation
settings --user "$U" get system screen_off_timeout

# Independent examples; apply only the requested change.
settings --user "$U" put system screen_brightness_mode 0
settings --user "$U" put system screen_brightness 128
settings --user "$U" put system screen_brightness_mode 1
settings --user "$U" put system accelerometer_rotation 1
settings --user "$U" put system accelerometer_rotation 0
settings --user "$U" put system screen_off_timeout 60000
```

Brightness mode 0 is manual and 1 automatic. `screen_brightness` is the legacy integer level (normally 0..255), not nits or a guaranteed percentage; automatic mode, display limits and thermal policy can alter actual brightness. Set manual mode only if the user requested manual brightness. Rotation 1 allows the sensor, 0 locks rotation; this does not specify a new orientation. Timeout is milliseconds (60000 = one minute); device policy or an app keeping the screen awake may change the observed behavior. A missing setting returns `null`, not zero.

## Volume

```sh
cmd media_session volume --show --stream 3 --get
cmd media_session volume --show --stream 2 --get
cmd media_session volume --show --stream 4 --get
cmd media_session volume --show --stream 5 --get
# Example only: choose an index within the range returned for this stream/device.
cmd media_session volume --show --stream 3 --set 5 --get
```

Streams are 3 media, 2 ring, 4 alarm, 5 notification. Substitute the stream in the `--set` form as requested. `--get` reports the current index and min/max; stream ranges are not percentages and are not interchangeable. `--show` displays UI during a change. DND, ringer mode, route-specific volume and linked ring/notification streams may affect audible output. Confirm before muting alarms. The command uses AudioService validation, not direct settings writes. [Platform volume command](https://raw.githubusercontent.com/aosp-mirror/platform_frameworks_base/master/services/core/java/com/android/server/media/VolumeCtrl.java).

## Do Not Disturb

```sh
cmd notification help
settings get global zen_mode
# Only if this image's help advertises it:
cmd notification get_dnd

# Alternatives, not a sequence; apply only the requested policy.
cmd notification set_dnd off
cmd notification set_dnd priority
cmd notification set_dnd alarms
cmd notification set_dnd none
```

The pinned platform implements `set_dnd` but does not implement `get_dnd`; do not report that optional read as verified on this image. Use `settings get global zen_mode`: 0 off, 1 priority, 2 none/total silence, 3 alarms-only. `off` permits interruptions, `priority` uses the user's configured exceptions, `alarms` allows alarms, and `none` suppresses interruptions including alarms. These modes do not delete or disable DeskClock alarm records. Never write `zen_mode` directly to replace the service operation. Automatic rules can subsequently change the effective mode; read back after setting it. The pinned notification shell command requires root or ADB shell identity; system UID alone is not accepted upstream. If denied, report it instead of claiming success. [Pinned NotificationShellCmd](https://raw.githubusercontent.com/LineageOS/android_frameworks_base/a13cf5bff16adc794aabde96c1855f2851fcbd4f/services/core/java/com/android/server/notification/NotificationShellCmd.java).

## Wi-Fi, Bluetooth and airplane mode

```sh
cmd wifi status
cmd wifi set-wifi-enabled enabled
# After confirmation for this disconnect:
cmd wifi set-wifi-enabled disabled

settings get global bluetooth_on
dumpsys bluetooth_manager
cmd bluetooth_manager help
cmd bluetooth_manager enable
# After confirmation for this disconnect:
cmd bluetooth_manager disable

cmd connectivity airplane-mode
# After confirmation for this disconnect:
cmd connectivity airplane-mode enable
cmd connectivity airplane-mode disable
```

Wi-Fi `status` reports enabled/connection state; enabling Wi-Fi does not prove association or Internet reachability. Use `enabled`/`disabled` exactly, not true/false. Read back with `cmd wifi status`. [Pinned Wi-Fi commands](https://raw.githubusercontent.com/LineageOS/android_packages_modules_Wifi/a037b186db71f3a2de964875925f026842c24d6f/service/java/com/android/server/wifi/WifiShellCommand.java).

`bluetooth_on` is persisted preference (0 off, 1 on; some airplane-mode transitions use 2), not a connected-device inventory or a guarantee that the adapter has finished transitioning. Use `dumpsys bluetooth_manager` for actual adapter state and the service help before toggling; do not invent `cmd bluetooth_manager status` or write `bluetooth_on` directly. `enable` and `disable` use BluetoothManager. [Platform Bluetooth shell](https://android.googlesource.com/platform/packages/modules/Bluetooth/+/refs/heads/main/service/src/com/android/server/bluetooth/BluetoothShellCommand.java).

The no-argument airplane-mode command returns enabled/disabled. Toggle through ConnectivityService, then read back. Airplane mode may retain user-enabled Wi-Fi/Bluetooth, so check their own services when relevant; do not assume all radios are off. Do not directly write `airplane_mode_on`, which bypasses service behavior. [Platform connectivity command](https://android.googlesource.com/platform/packages/modules/Connectivity/+/refs/heads/main/service/src/com/android/server/ConnectivityService.java).

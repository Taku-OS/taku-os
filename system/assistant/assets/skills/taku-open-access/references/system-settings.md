# Native device quick settings

Use `taku_phone.device_settings` as the primary authoritative path for battery, storage, brightness, rotation, timeout, volume, sound/ringer mode, DND, Wi-Fi, Bluetooth and airplane-mode status. It calls `content://org.agentos.assistant.device-settings` in the native system app, which reads the same Android APIs/settings as the GUI. NEVER guess battery or settings from a screenshot or scroll/tap Quick Settings to discover state.

The agent worker runs in SELinux domain `taku_agent_worker`. Raw `dumpsys`/`cmd` service discovery is blocked there (for example, `dumpsys battery` can say `Can't find service: battery` even when the phone has a battery). Use the native tool/provider, not shell retries or inferred values. The system app has the service access; no additional SELinux rules are needed.

## Actions and arguments

JSON types are strict: integers cannot be strings or decimals, booleans cannot be strings or 0/1, enums are case-sensitive, and unknown keys are errors. Each mutation returns its named section with authoritative readback. `status` returns named section objects; `section: "all"` returns all seven sections. Missing services fail honestly; use a narrower section to read an independent service.

| Tool action | Provider method | Arguments |
| --- | --- | --- |
| `status` | `status` | Optional `section`: `all` (default), `battery`, `storage`, `display`, `volume`, `sound`, `dnd`, `connectivity` |
| `set_display` | `display/set` | At least one: `brightness` integer 0..255, `brightnessMode` `manual`/`auto`, `autoRotate` boolean, `screenTimeoutMs` integer 15000..1800000 |
| `set_volume` | `volume/set` | Required `stream`: `media`/`ring`/`alarm`/`notification`, and integer `level` within the returned stream's `min`..`max` |
| `set_ringer_mode` | `sound/set` | Required `ringerMode`: `normal`/`vibrate`/`silent` |
| `set_dnd` | `dnd/set` | Required `mode`: `off`/`priority`/`alarms`/`none` |
| `set_connectivity` | `connectivity/set` | At least one boolean `wifi` or `bluetooth`. `airplaneMode` is recognized but any write is unsupported, including false or an unchanged value. |

Tool examples (independent requests, not a sequence):

```json
{"action":"status"}
{"action":"status","section":"battery"}
{"action":"set_display","brightness":128}
{"action":"set_display","brightnessMode":"manual","brightness":128,"autoRotate":true,"screenTimeoutMs":60000}
{"action":"set_volume","stream":"media","level":5}
{"action":"set_dnd","mode":"priority"}
{"action":"set_connectivity","wifi":true}
```

Read the stream's range before choosing a volume index; 5 is only an example, not a portable percentage. Only request the fields the user wants changed.

## Approval and read-only behavior

`status` is a local observation: it works read-only without approval. All mutations are blocked in read-only conversations. Ordinary mutations require native approval in `ask` mode. The following always require native approval, including in `full` mode: alarm `level: 0`, DND `mode: "none"`, Wi-Fi or Bluetooth `false`, airplaneMode `true`, and ringerMode `"silent"` (Android policy can also alter DND). Prior conversational consent does not bypass this card; do not call `confirm_action` separately.

The confirmation card fetches the current section through the provider and shows both current state and requested fields. Disabling radios can drop the agent connection or disconnect accessories; reconnection may need the phone controls. Airplane-mode cards explicitly explain that the write is unsupported and no fields in that request will run. If the current section cannot be read, no confirmation is queued.

## Authoritative data and limitations

Battery uses sticky `ACTION_BATTERY_CHANGED` and `PowerManager.isPowerSaveMode()`, never `dumpsys battery`. Fields: `level`, `scale`, `percentage`, `status` (`charging`, `discharging`, `not_charging`, `full`, `unknown`), `plugged` (Android power-source bitmask, 0 means unplugged), `charging`, `temperatureC`, `voltageMv`, `powerSaveMode`. Unavailable telemetry is JSON null. `charging` is true only for Android's CHARGING status; plugged or full alone does not assert active charging. Never use battery simulation commands (`set` or `unplug`) for real status.

Storage uses `StatFs("/data")`: `path`, `totalBytes`, `availableBytes`, `usedBytes` (total minus available), `usedPercent`. This is filesystem availability, not a file inventory; use [Files](files.md) for downloaded documents.

Display reads/writes `Settings.System` for the provider's Android user: `screen_brightness`, `screen_brightness_mode`, `accelerometer_rotation`, `screen_off_timeout`. Setting only `brightness` preserves the current mode; every display response includes both brightness and brightnessMode. The integer is a legacy level, not nits or a guaranteed percentage. Auto brightness and thermal policy can alter actual luminance. Auto-rotation permits the sensor or locks current rotation; it does not select an orientation. Timeout is milliseconds; device policy or an app keeping the screen awake can affect behavior. Missing settings are errors, not invented defaults. Writes check the platform return value and read back the requested settings.

Volume reads `AudioManager` stream `level`, `min`, `max`, `muted`, plus numeric `ringerMode` (0 silent, 1 vibrate, 2 normal). Status has four named streams. Mutation readback has `stream`, `level`, `min`, `max`, `muted`, `ringerMode` inside `volume`. Writes use `setStreamVolume(stream, level, 0)` with no volume UI or sound flags. DND, routing and linked ring/notification volumes can affect audible output; a verified index does not prove audibility.

Sound returns `ringerMode` (`silent`/`vibrate`/`normal`/`unknown`), `ringerModeCode` (0/1/2, null if unknown), and `ringtoneTitle`, `notificationTitle`, `alarmTitle` (strings or null). It reads `AudioManager.getRingerMode()` and actual default URIs through `RingtoneManager.getActualDefaultRingtoneUri()` followed by title lookup only. An unset/silent ringtone URI or unavailable title is null. Ringer silence does not erase the configured default titles. No audio preview, playback or vibration is triggered. `sound/set` uses `AudioManager.setRingerMode()` and polls readback for at most three seconds. `silent` always has a native approval notice showing current/requested mode and DND implications; `normal`/`vibrate` ask in ask mode and run in full. All writes recheck the live turn and permission before dispatch. Never test mode mutations on a person's phone without authorization; use host mocks or an isolated emulator.

DND returns `mode`, `interruptionFilter`, raw `zenMode` (-1 if unavailable), and `policyAccessGranted`. `off` allows interruptions; `priority` uses configured exceptions; `alarms` allows alarms; `none` suppresses interruptions including alarms. These modes do not delete DeskClock records. Writes call `NotificationManager.setInterruptionFilter()` and verify the effective filter. Policy access failures return `SETTINGS_PERMISSION_DENIED`; automatic rules may subsequently change the mode. Never write `zen_mode` directly.

Connectivity returns `wifi` from `WifiManager.isWifiEnabled()`, `wifiState` and `bluetooth` (`on`, `off`, `turning_on`, `turning_off`, `unknown`), and boolean `airplaneMode`. Unknown Bluetooth means the adapter is absent or inaccessible; it is not off. Wi-Fi enabled does not prove association or Internet access. Writes call public `WifiManager.setWifiEnabled()` / `BluetoothAdapter.enable()` / `disable()`, check their acceptance and wait up to three seconds for stable requested states. Transitional states are never reported as a completed change. Platform policy can reject these APIs even for a system component.

Airplane mode is readable through `Settings.Global.AIRPLANE_MODE_ON`. There is no public SDK `ConnectivityManager.setAirplaneMode()` API; the provider returns `SETTINGS_WRITE_UNSUPPORTED` for any request containing `airplaneMode`, before changing Wi-Fi/Bluetooth. No reflection, hidden APIs or direct `airplane_mode_on` writes are used. Airplane mode may retain Wi-Fi/Bluetooth; read their actual states separately.

## Direct provider and errors

Trusted root/system/ADB shell (UID 0/1000/2000) and platform-signed callers may use the provider directly; ordinary third-party callers are denied before JSON parsing or identity changes. The native conversation bridge owns approvals and read-only enforcement; these cards are not implemented by direct provider calls. Agents must use `taku_phone.device_settings` for mutations to preserve those checks. Trusted diagnostic calls must respect the same user authorization.

Setting writes run on bounded workers. The native tool polls automatically. With the CLI, a result of `{"pending":true,"operationId":"..."}` means the operation is still running. From the same UID and Android user, replace `ID` below with that value and poll until the final result or error.

```sh
content call --user "$(am get-current-user)" --uri content://org.agentos.assistant.device-settings --method operation/status --arg '{"operationId":"ID"}'
```

Writes to the same settings section return `OPERATION_BUSY` while verification is running. Reads and writes to independent sections remain available. Do not repeat or cancel a submitted write. Read the section again if the result is uncertain. Each provider accepts at most two concurrent jobs per UID and four in total. Excess work returns `OPERATION_BUSY`. The provider retains up to 16 completed results for up to two minutes in memory. Missing or expired tickets return `OPERATION_NOT_FOUND`.

```sh
# U is the active Android user ID supplied by the native broker/host.
content call --user "$U" --uri content://org.agentos.assistant.device-settings --method status --arg '{}'
content call --user "$U" --uri content://org.agentos.assistant.device-settings --method status --arg '{"section":"battery"}'
content call --user "$U" --uri content://org.agentos.assistant.device-settings --method status --arg '{"section":"sound"}'
# Authorized trusted-shell diagnostic examples only (use an isolated emulator for sound changes):
content call --user "$U" --uri content://org.agentos.assistant.device-settings --method sound/set --arg '{"ringerMode":"normal"}'
content call --user "$U" --uri content://org.agentos.assistant.device-settings --method display/set --arg '{"brightness":128}'
content call --user "$U" --uri content://org.agentos.assistant.device-settings --method volume/set --arg '{"stream":"media","level":5}'
content call --user "$U" --uri content://org.agentos.assistant.device-settings --method dnd/set --arg '{"mode":"priority"}'
content call --user "$U" --uri content://org.agentos.assistant.device-settings --method connectivity/set --arg '{"wifi":true}'
```

`Bundle.result` is `{"ok":true,"result":{...}}` or `{"ok":false,"code":"...","message":"..."}`; caller rejection is `SecurityException: SETTINGS_PERMISSION_DENIED`. Requests are bounded to 32000 characters. Only `call` is supported; query/insert/update/delete authorize first, then throw `UnsupportedOperationException("Use call")`.

Errors: `SETTINGS_PERMISSION_DENIED`, `SETTINGS_ACTION_UNSUPPORTED`, `INVALID_JSON`, `REQUEST_TOO_LARGE`, `INVALID_SECTION`, `INVALID_ARGUMENT`, `INVALID_BRIGHTNESS`, `INVALID_TIMEOUT`, `INVALID_STREAM`, `INVALID_VOLUME_LEVEL`, `INVALID_DND_MODE`, `INVALID_RINGER_MODE`, `SETTINGS_WRITE_UNSUPPORTED`, `SETTINGS_UPDATE_NOT_VERIFIED`, `SETTINGS_SOURCE_UNAVAILABLE`, `SETTINGS_PROVIDER_ERROR`. Raw exception messages and stack traces are never returned. A failed multi-field write may leave earlier fields changed; there is no cross-service transaction or rollback. `SETTINGS_UPDATE_NOT_VERIFIED` or a lost reply can mean a pending transition or partial change. Read back before retrying; never report success from command exit alone.

## Remaining trusted-shell diagnostics

A host root/ADB shell outside `taku_agent_worker` may have service access. Discover capabilities through service help, and verify results; `Permission Denial`, `Can't find service`, `Unknown command`, null or nonzero exit are not valid state. `dumpsys battery` and `df -h /data` are diagnostic alternatives only in that trusted domain. Per-user `settings --user "$U" get system ...` reads the display keys above. `cmd media_session volume --stream 3 --get` reads media volume (2 ring, 4 alarm, 5 notification); avoid `--show`, which displays UI. The pinned notification shell supports `set_dnd` but not `get_dnd`; `settings get global zen_mode` is a raw diagnostic, and shell DND commands require root/ADB shell upstream, not merely system UID. `cmd connectivity airplane-mode` can read mode and its `enable`/`disable` forms use ConnectivityService only when the trusted shell is authorized. These are not fallbacks available to the worker. Never write airplane/bluetooth/zen backing settings to bypass service behavior.

Host tests cover validation, service-source readback and native approval routing. Hardware/GUI verification is still required on an isolated Android image before claiming this implementation is device-verified.

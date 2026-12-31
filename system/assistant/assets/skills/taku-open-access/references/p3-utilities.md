# Calculator, system update and backup

Use `taku_phone.calculator`, `taku_phone.updater` and `taku_phone.backup` for the capabilities below. Each uses the provider for the active Android user. Do not read private app databases, scrape these apps' screens, infer missing state, or use a worker-shell `dumpsys` fallback. Status reads do not launch apps, play sounds, open backup destinations, check the network, or trigger updates/backups.

All three providers are trusted-only: root, system, ADB shell (UID 0/1000/2000) and platform-signed callers. Ordinary apps are denied before parsing or clearing Binder identity, regardless of App Permission Center grants. URI grants are disabled. `call` is the only data entrypoint; query/insert/update/delete check the same caller and then reject. Arguments are strict JSON; unknown fields, coercible strings and fractional integers are rejected. Requests are limited to 32000 characters. `Bundle.result` is `{"ok":true,"result":{...}}` or `{"ok":false,"code":"...","message":"..."}`. Check that envelope, not just the command exit code. Errors never return raw backend exceptions.

## Calculator

Authority: `content://org.agentos.assistant.calculator`. Tool actions and provider methods are both `evaluate` and `status`; both are local observations allowed in `readOnly` without approval.

`evaluate` takes required `expression` (string, 1..500 characters), optional `angleUnit` (`rad` default or `deg`), and optional `precision` (integer 1..15, default 12 significant digits, half-even rounding). It returns `expression`, `normalizedExpression` (Unicode operators converted to ASCII and names lowercased; spacing retained), `result` (decimal string), `numericValue` (finite JSON number), `angleUnit`, and `exact`. Use the string result to preserve the displayed decimal representation. Decimal +, -, *, and terminating / stay exact; nonterminating division uses 50 working significant digits. `exact` is false when an operand/result is approximate or display precision rounds it. Transcendental functions and pi/e use IEEE-754 Math. This is Taku's authoritative calculation, independent of Calculator's private history.

The recursive-descent grammar supports `+ - * /`, Unicode `× ÷ −`, unary signs, parentheses (maximum nesting 64), right-associative `^`, scientific decimal notation, `pi` / `π` / `e`, and these functions:

| Functions | Meaning |
| --- | --- |
| `abs`, `sqrt`, `cbrt` | Absolute value, square root, cube root |
| `ln`, `log` / `log10`, `exp` | Natural log, base-10 log, exponential |
| `sin`, `cos`, `tan`, `asin`, `acos`, `atan` | Direct angles and inverse outputs follow `angleUnit` |
| `floor`, `ceil`, `round` | Integer rounding; `round` ties toward positive infinity |
| `min`, `max` | At least two comma-separated operands |
| `pow(a,b)`, `mod(a,b)` | Power; signed remainder (sign follows dividend) |

Postfix `%` means division by 100, so `200*10%` is `20`. It is not binary modulo: use `mod(10,3)`. No implicit multiplication: write `2*pi`. Power binds more tightly than unary minus: `-2^2=-4`, `2^-2=0.25`, `2^3^2=512`. Calculation size and numeric range are bounded; non-finite and nonzero decimal values outside representable double range are rejected.

```json
{"action":"evaluate","expression":"0.1+0.2"}
{"action":"evaluate","expression":"sin(30)","angleUnit":"deg","precision":12}
{"action":"status"}
```

`status` reports live `calculatorAppInstalled`, `calculatorPackage` (`com.android.calculator2`), `calculatorVersionName`, `calculatorVersionCode`, `systemHistoryAvailable:false` and `systemHistoryReason`. Absent package versions are null. AOSP Calculator does not export a history ContentProvider; private history is genuinely unavailable and is not fabricated.

Errors: `INVALID_EXPRESSION` (syntax, arity, size or nesting), `INVALID_ANGLE_UNIT`, `INVALID_PRECISION`, `DIVISION_BY_ZERO`, `MATH_DOMAIN_ERROR`, `NUMERIC_OVERFLOW`, plus `INVALID_ARGUMENT`, `CALCULATOR_ACTION_UNSUPPORTED`, `CALCULATOR_PERMISSION_DENIED`, `CALCULATOR_PROVIDER_ERROR`, `INVALID_JSON`, `REQUEST_TOO_LARGE`. Broker transport failures can return `CALCULATOR_SOURCE_UNAVAILABLE` or `ANDROID_USER_CHANGED`.

## System updater

Authority: `content://org.agentos.assistant.updater`. Only tool action/provider method `status`, with no other parameters. It is strictly read-only, including in `full` mode.

`os` contains `productName`, `productVersion`, `displayVersion`, `channel` from `ro.taku.*`; `buildDisplayId`, `buildIncremental`, `securityPatch`, `buildDate`, `buildDateUtc` from `ro.build.*`; `androidRelease`, `sdkInt`, `fingerprint` from Android Build; and `lineageVersion`, `lineageDisplayVersion`, `lineageReleaseType`, `device` from `ro.lineage.*` (device falls back to Build.DEVICE). Unset/unreadable/unknown values are null; `buildDateUtc` is the raw seconds-since-epoch property string. No versions are hardcoded.

`updaterApp` reports live `installed`, `enabled`, `packageName:"org.lineageos.updater"`, `versionName`, `versionCode`. `otaState` reports `updateCheckTriggered:false`, `pendingUpdatesAvailable:false` and `reason`. Here false denotes unavailable pending-update data, not a finding that the device is up to date. LineageOS Updater exports no public status ContentProvider. Private update databases are not read. No network check, download, installation or reboot is supported or triggered.

Errors: `UPDATER_ACTION_UNSUPPORTED`, `INVALID_ARGUMENT`, `UPDATER_PERMISSION_DENIED`, `UPDATER_PROVIDER_ERROR`, `INVALID_JSON`, `REQUEST_TOO_LARGE`; broker `UPDATER_SOURCE_UNAVAILABLE` / `ANDROID_USER_CHANGED`.

## Backup

Authority: `content://org.agentos.assistant.backup`. `status` is a local read permitted in `readOnly`, with no extra parameters. It returns:

| Field | Authoritative source and unavailable behavior |
| --- | --- |
| `backupEnabled` | IBackupManager.isBackupEnabledForUser; fallback Secure `backup_enabled`; null if unreadable/unset |
| `autoRestoreEnabled` | Secure `backup_auto_restore`; null if unreadable/unset |
| `activeTransport` | IBackupManager's current transport component/name; fallback Secure `backup_transport`; null if unavailable |
| `availableTransports` | Only transport component identifiers from listAllTransportComponentsForUser; never account labels, destinations or dumpsys output |
| `availableTransportsAvailable`, `availableTransportsReason` | Distinguish an empty known list from an unavailable list |
| `seedvault` | Live installed/enabled/packageName/versionName/versionCode for `com.stevesoltys.seedvault`, and `isActiveTransport` |
| `lastBackupMs`, `lastBackupReason` | null and an explicit reason: Android BackupManager / Seedvault has no public last-backup timestamp API |

Transport component identifiers may be flattened `package/class` names or the fully qualified transport identifier returned by the legacy platform API. No email addresses or user-facing destination strings are exposed.

`trigger_backup` accepts optional `scope:"all"` (default) or `"settings"`. It is blocked in `readOnly` and ALWAYS requires native UI approval plus a single-use provider-consumed voucher, including `full`. The model cannot supply `confirmation` or choose the approved `activeTransport`. Do not call `confirm_action` separately.

The read-only provider preflight `resolve_action` accepts `scope` and freezes `{scope,activeTransport}` from live status. Disabled or unknown backup returns `BACKUP_DISABLED`; missing transport returns `BACKUP_TRANSPORT_UNAVAILABLE`. The approval card shows the exact scope and transport and explains that device data may leave the phone. At execution the provider atomically validates and consumes the voucher bound to card, thread, turn, scope and transport BEFORE calling any backup API. It then rereads enabled state and the current transport; any drift returns `BACKUP_STATE_CHANGED`. The voucher cannot be replayed, including after backend refusal or state drift.

Scope `all` calls IBackupManager.backupNowForUser to schedule the current eligible pending backup pass. It does not promise a fresh full-device snapshot or force every installed app to participate. Scope `settings` uses requestBackupForUser for `android` and `@pm@` only, with immediate platform acceptance checked. A successful response is `{scope,activeTransport,requested:true,completed:false,message:...}`: scheduling is not completion. Backup eligibility, provisioning, the transport and the OS still control actual execution. A reflective API, SELinux or OS refusal returns `BACKUP_TRIGGER_UNAVAILABLE`, never simulated success. There is no `bmgr` or direct database fallback. The existing system-app API service access is used; no broker/worker backup SELinux access is added.

Raw `content call --method trigger_backup --arg '{}'` fails closed with `BACKUP_CONFIRMATION_REQUIRED`; root/system/shell cannot bypass the native approval using that endpoint. `resolve_action` only reads and does not mint a voucher. Missing/forged/mismatched/used vouchers return `BACKUP_CONFIRMATION_REQUIRED`. Other errors are `INVALID_SCOPE`, `INVALID_ARGUMENT`, `BACKUP_ACTION_UNSUPPORTED`, `BACKUP_PERMISSION_DENIED`, `BACKUP_PROVIDER_ERROR`, `INVALID_JSON`, `REQUEST_TOO_LARGE`; broker `BACKUP_SOURCE_UNAVAILABLE` / `ANDROID_USER_CHANGED`.

## Read-only CLI examples

`U` is the active Android user supplied by the native broker/host. These commands never mutate sound mode, trigger backup, or contact OTA servers.

```sh
content call --user "$U" --uri content://org.agentos.assistant.calculator --method evaluate --arg '{"expression":"0.1+0.2"}'
content call --user "$U" --uri content://org.agentos.assistant.calculator --method status --arg '{}'
content call --user "$U" --uri content://org.agentos.assistant.updater --method status --arg '{}'
content call --user "$U" --uri content://org.agentos.assistant.backup --method status --arg '{}'
content call --user "$U" --uri content://org.agentos.assistant.backup --method resolve_action --arg '{"scope":"settings"}'
```

Host tests exercise parsers, live-source adapters, privacy, mandatory native routing and voucher replay/concurrency/drift handling. Actual Android service, SELinux and GUI correspondence still requires isolated emulator/device verification; host success is not proof of runtime backup availability.

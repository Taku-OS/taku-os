# Installed apps and permissions

Use `taku_phone.apps` or `content://org.agentos.assistant.apps` for installed-app metadata and permission management. PackageManager is the source of truth shared with Android Settings; Taku scopes come from the existing App Permission Center, not a second grant database. These operations need no background screen. `launch` opens the main screen; background task app allocation still uses `request_apps` / `open_app`.

## Compatibility and tool inputs

Omitting `action` preserves the original read-only app catalog unchanged: `{query?, offset?, limit?}`, default limit 20, maximum 50. It returns the legacy launcher catalog with `label`, policy/agent/background eligibility, current user, revision and observation metadata. An exact package query can include an app without a launcher. `HarnessEnvironment` uses this same legacy path. Installed/launchable/allowed does not establish login, background compatibility or business capabilities.

Explicit actions:

| action / provider method | Inputs | Behavior |
| --- | --- | --- |
| `list` | `scope=user\|system\|all` (user), `query` (optional, ≤200 characters), `launchableOnly=false`, `includeDisabled=true`, `sort=name\|package\|installedAt\|updatedAt` (name), `offset=0` (0..4096), `limit=50` (1..100) | Read-only installed packages for this Android user. Updated system apps count as system apps. Query matches case-insensitive substrings in name or package, including Chinese. Name/package ascending; installation/update time newest first; all ties use package name. |
| `details` | `packageName` | Read-only metadata, actual storage stats, runtime permission counts and Taku permission status. |
| `permissions` | `packageName` | Read-only requested dangerous permissions and Taku scope decisions. No audit entry or automatic review is created. |
| `launch` | `packageName` | Checks installed, enabled, not suspended, launcher and WorkspacePolicy. Asks in ask mode, runs in full, blocked readOnly. Approval names the exact app/package/launcher activity and pins its installation identity. |
| `set_permission` | `packageName`, `target`, target-specific fields below | Mandatory native approval in both ask and full. Blocked readOnly. |
| `revoke_permission` | `packageName`, `target`, target-specific permission/scope | Same mandatory approval. Implies `deny` for Taku, `revoke` for Android; a conflicting state is rejected. |

`target=taku`: `scope=memory.read|memory.write|taku.control|taku.agent.invoke`, `state=allow|deny|default`. `default` removes only this scope's override and follows the current mode; other scope decisions are retained. In Auto mode an existing app-level manual grant keeps default scopes denied, without triggering automatic review. `taku.root` is protected and rejected by this interface in every state; use the permission center's manual root controls. The returned `allowed` is the effective policy decision: setting `allow` does not override global Deny mode (except the existing user-approved `taku.agent.invoke` exception).

`target=android`: `permission` must be a permission actually declared by the app, with dangerous protection level and target SDK ≥23. `set_permission` takes `state=grant|revoke`. Ordinary app IDs only; the Assistant itself, `android`, core UIDs, platform-signed packages and shared UIDs cannot be modified. No AppOps substitution, app installation, disabling, data clearing, permission flag changes, or fixed-policy bypass is exposed.

## Commands and responses

Root, system, ADB shell and platform-signed components can call this provider. Ordinary apps are rejected before request parsing, including apps with broad Taku scope grants. Use the current Android user:

```sh
apps_user="$(am get-current-user)"
content call --user "$apps_user" --uri content://org.agentos.assistant.apps --method list --arg '{"scope":"user","query":"微信","includeDisabled":true,"limit":50}'
content call --user "$apps_user" --uri content://org.agentos.assistant.apps --method list --arg '{"scope":"all","sort":"updatedAt","offset":0,"limit":100}'
content call --user "$apps_user" --uri content://org.agentos.assistant.apps --method details --arg '{"packageName":"com.example.app"}'
content call --user "$apps_user" --uri content://org.agentos.assistant.apps --method permissions --arg '{"packageName":"com.example.app"}'
content call --user "$apps_user" --uri content://org.agentos.assistant.apps --method launch --arg '{"packageName":"com.example.app"}'
```

Provider results use `{"ok":true,"result":{...}}`, or `{"ok":false,"code":"...","message":"..."}`. Untrusted callers get a `SecurityException: APPS_PERMISSION_DENIED` at the boundary. Unsupported query/insert/update/delete entrypoints are trusted-only and return `Use call`. No URI permission grants are available.

`list` returns `{total,offset,limit,nextOffset,scope,sort,apps}`; nextOffset is null at the end. App rows contain `packageName,appName,versionName,versionCode,isSystem,isUpdatedSystemApp,enabled,suspended,launchable,firstInstallTimeMs,lastUpdateTimeMs,uid`. An absent version name is null. A disabled app can still be listed; its launcher intent may be unavailable while disabled.

`details` adds `targetSdkVersion,minSdkVersion,launchActivity` (null when absent), `sourceDir,dataDir,storageStats,runtimePermissionsSummary,takuPermissions,appIdentity`. Storage uses `StorageStatsManager.queryStatsForPackage` for the package's storage UUID and process user. Available stats have `available=true,appBytes,dataBytes,cacheBytes,totalBytes`; total is appBytes + dataBytes because dataBytes already includes cache. Permission, I/O, removal or unavailable-service failures have `available=false,reason` with no invented byte counts. This is allocated package storage, not a private-file listing.

`permissions` returns `packageName,uid,appIdentity,runtimePermissions,takuPermissions`. `runtimePermissions.permissions` lists `{name,granted,protectionLevel,group,revocable,requestedFlags}`. `granted` is read with PackageManager.checkPermission. `summary` contains granted/denied/total and complete; unresolved permission definitions are listed separately. `requestedFlags` are PackageInfo's declaration/grant flags (or null), not system-fixed/policy-fixed flags. Those latter flags are not exposed by the public SDK used here, so `permissionFlagsAvailable=false` and `revocable=null`. Never infer that an OS grant/revoke must work from this list.

`takuPermissions` includes `available,trusted,platformSigned,mode,override,scopes`. Each of the five scopes (`memory.read`, `memory.write`, `taku.control`, `taku.root`, `taku.agent.invoke`) is an authoritative `audit=false` peek with `allowed/by` and mode when supplied. Trusted subjects can have different root eligibility; inspect the root verdict separately. External app overrides include `grantSource,scopes,scopeOverrides,effectiveScopes`; `scopeOverrides` is `allow|deny|default`. Unmanaged/shared UID subjects may have no override. Broker/read failures set available=false rather than reporting guessed grants.

`launch` returns `{launched:true,packageName,appName,launchActivity}` after Android accepts the intent. It does not prove the app's UI loaded or that the user is logged in.

## Mandatory permission approval and platform limits

Examples for the native tool (do not call `confirm_action` separately):

```json
{"action":"revoke_permission","packageName":"com.example.app","target":"android","permission":"android.permission.CAMERA"}
{"action":"set_permission","packageName":"com.example.app","target":"taku","scope":"memory.read","state":"deny"}
{"action":"set_permission","packageName":"com.example.app","target":"taku","scope":"taku.control","state":"default"}
```

The UI alone mints a 60-second, single-use voucher. It is bound to the card/thread/turn, exact action, package, target, permission/scope, state and installation identity (UID, signing certificate, version and install/update times). Caller-supplied `approved`, `confirmation`, `appIdentity` or `launchActivity` are not public tool inputs. An app changed while approval was pending fails `APP_CHANGED` and needs a fresh approval.

Raw `content call --method set_permission` or `revoke_permission` without a matching live native voucher fails `APPS_CONFIRMATION_REQUIRED`, including for root and ADB shell. Approval preparation (`resolve_action`) only validates and reads. Taku writes consume the voucher inside AppsStore before the existing broker `appPermissions/setScope` operation, then verify the returned override/effective policy.

Android writes follow Provider → trusted Assistant socket → broker → Provider `consume_permission_voucher` → `/system/bin/pm grant|revoke --user <id> <package> <permission>` → Provider permission read-back. The inner provider call revalidates the package and dangerous declaration and atomically consumes the voucher before any `pm` invocation. `consume_permission_voucher` is not an approval bypass; it has the same trusted caller guard and requires the original exact single-use voucher. The broker-only `appsRuntimePermission` socket operation requires both the real Assistant UID/SELinux peer and that provider consumption. Successful mutations return the exact target/state and `verified:true` only after actual read-back matches; never retry a timed-out mutation automatically.

The checked-in ROM service runs `taku_broker` as **system UID 1000**, not root. Its SELinux domain permits execution of system/pm code and access to package, permission and permission-manager services. This does not itself grant Android `GRANT_RUNTIME_PERMISSIONS` / `REVOKE_RUNTIME_PERMISSIONS`, and Assistant has no public SDK grant/revoke API. On builds where PackageManager rejects that UID, Android changes return `PERMISSION_MODIFICATION_UNAVAILABLE`; the implementation neither escalates UID nor changes SELinux/AppOps to evade the restriction. Actual Enforcing-device support must be verified on the target build. Taku policy changes do not depend on these Android grant/revoke privileges.

Errors include `APP_NOT_FOUND`, `APP_DISABLED`, `APP_SUSPENDED`, `APP_NOT_LAUNCHABLE`, `APP_NOT_ALLOWED`, `APP_CHANGED`, `PROTECTED_PACKAGE`, `PERMISSION_MODIFICATION_DENIED`, `PERMISSION_NOT_DECLARED`, `PERMISSION_NOT_RUNTIME`, `TAKU_ROOT_PROTECTED`, `APPS_CONFIRMATION_REQUIRED`, `PERMISSION_MODIFICATION_UNAVAILABLE`, `PERMISSION_UPDATE_NOT_VERIFIED`, `TAKU_PERMISSIONS_UNAVAILABLE`, `ANDROID_USER_CHANGED`, invalid argument/scope/state/target/permission/sort/query/offset/limit errors, `REQUEST_TOO_LARGE`, `RESULT_TOO_LARGE_NARROW_QUERY`, `APPS_SOURCE_UNAVAILABLE` and `APPS_PROVIDER_ERROR`. Fixed or policy-controlled Android permissions may cause pm refusal; fixed flags are unavailable, so this interface does not pretend to distinguish every OS refusal. Missing packages and access failures are not empty successful results.

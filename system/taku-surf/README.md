# Taku Surf (`system/taku-surf`)

`TakuSurf` (`org.taku.surf`) is a platform-signed Android browser installed in `system_ext` on Taku OS development images. It shares browser sessions, User-Agent settings, and Home-installed web app records between the human UI and Taku Agents.

## Key components

| Path | Responsibility |
| --- | --- |
| `Android.bp`, `AndroidManifest.xml` | Soong platform-signed APK definition (`TakuSurf`, minSdk 36 / targetSdk 37), `CREDENTIAL_MANAGER_SET_ORIGIN` for browser WebAuthn/passkeys, and `org.taku.surf.open-access` provider registration |
| `src/org/taku/surf/SurfActivity.kt`, `SurfChrome.kt`, `SurfPanels.kt`, `SurfSettingsPage.kt` | Browser window, full-width address bar, bottom navigation bar, tab sheet, and User-Agent settings page |
| `src/org/taku/surf/SurfBrowser.kt`, `SurfPage.kt`, `SurfPageScripts.kt`, `SurfState.kt`, `SurfTarget.kt`, `SurfTabCache.kt` | WebView session lifecycle, dynamic live renderer pool with disk-backed WebView state hibernation and WebP previews, tab groups & pinning, persistent state across restarts, navigation, document-start scripts, and `taku.surf.cdp/1` CDP bridge |
| `src/org/taku/surf/SurfTabs.kt` | Android-free tab rules: separate session capacity (500 owner tabs, 32 per Agent allocation, 32 per ephemeral display, 32 per ordinary app and 128 for all apps) and disk budgets, one case-insensitive group identity, cleanup selections, the `sessions/list` page budget, generation-checked hibernation snapshots, the previews the grid holds, and passkey availability per display |
| `src/org/taku/surf/SurfWebAuthn.kt` | The one place that configures passkeys (WebAuthn) on a WebView |
| `src/org/taku/surf/SurfWebApps.kt`, `SurfReconcileReceiver.kt` | Web app inspection, Taku Home installation (`org.agentos.agent.home-layout`), and boot reconciliation |
| `src/org/taku/surf/SurfProvider.kt`, `SurfAccess.kt` | Exported `content://org.taku.surf.open-access` ContentProvider; caller authorization and the sessions each caller or window reaches |
| `build.sh` | Standalone development APK build script |

## Default browser & ROM integration

In ROM builds (`image/taku-core.mk`), `TakuSurf` is packaged alongside `TakuSurfBrowserOverlay`, which sets `org.taku.surf` as the default Android browser role (`config_defaultBrowser`) when no existing role holder is configured. Android Settings controls the active default browser, and shell callers can inspect it with:

```sh
cmd role get-role-holders --user 0 android.app.role.BROWSER
```

## Passkeys

On the phone's own display, where this WebView can pass WebAuthn to Android's Credential Manager and a credential provider is installed (Google Password Manager, a password manager app), Surf serves passkeys for any site as a browser (`WEB_AUTHENTICATION_SUPPORT_FOR_BROWSER`, with `CREDENTIAL_MANAGER_SET_ORIGIN`). Everywhere else (an Agent's BScreen, an emulator image without a provider, an older WebView, or a WebView that refused the setting) the WebView would still show pages the API and fail every request ("Error connecting to Web Authentication service"), leaving a sign-in such as Instagram's stuck on its passkey step; Surf then hides WebAuthn from every frame before the page's scripts run (`SURF_NO_WEBAUTHN_SCRIPT`), so sites offer their other ways to sign in, and password and other credential requests are untouched. `SurfWebAuthn.kt` is the only code that configures this; `capabilities` reports whether passkeys are available for the caller's display and why not (`webAuthenticationSupport.reason`).

## Links that leave the web

A page can only navigate to `http` and `https`. The one exception is Taku's own return links, `taku://auth/callback` (the Taku account's Google sign-in; auth.taku.ai returns to no other address) and `taku-account://composio/callback`: when a sign-in that began in Taku (the Taku account's, or an outside app's on the Connector page) redirects the main frame to one, Surf hands it to `org.agentos.assistant` and to no other app. It does so only when the link comes straight from one of Taku's own services (`https` on `taku.ai` or a subdomain: the page shown, or the redirect just before the link), so no other site can send the browser into Taku. Every other non-web link is ignored.

## Agent access & permissions

Surf exposes `content://org.taku.surf.open-access` with session management (`sessions/list`, `sessions/create`, `sessions/update`, `sessions/groups`, `sessions/show`, `sessions/close`, `sessions/closeAll`, `sessions/deduplicate`, `sessions/closeGroup`, `sessions/closeInactive`, `sessions/navigate`, `sessions/back`, `sessions/forward`, `sessions/reload`, `sessions/stop`), settings (`settings/read`, `settings/set`), bookmarks and history (`bookmarks/list`, `bookmarks/add`, `bookmarks/remove`, `history/list`, `history/clear`), cache and cookies (`data/clear`), web apps (`webapps/inspect`, `webapps/install`, `webapps/open`, `webapps/remove`), capability discovery (`capabilities`), and `taku.surf.cdp/1` CDP commands (`cdp/send` supporting `Target.getTargets`, `Page.navigate`, `Page.reload`, `Page.getNavigationHistory`, `Runtime.evaluate`, `Page.addScriptToEvaluateOnNewDocument`, and `Page.removeScriptToEvaluateOnNewDocument`).

- Trusted callers (`UID 0 / 1000 / 2000`, platform-signed `org.agentos.assistant`, and platform-signed `org.agentos.agent` for `webapps/open` and `webapps/remove`) have direct access.
- `agent/execute` and `agent/revoke` require the Broker's identity: `UID 0` in development installs, `UID 1000` (`taku_broker`) on the ROM.
- Ordinary third-party apps (`UID >= 10000`) are governed by the central App Permission Center (`content://org.agentos.assistant.permissions`, default `deny`), requiring `taku.control` for read-only methods and `taku.root` for state-changing, script, and session operations. Bookmarks, history and `data/clear` are the owner's browsing data and are refused to these apps whatever they were granted.
- Such an app reaches only the sessions it created (`sessions/create`, `webapps/open`). `sessions/list`, `Target.getTargets` and `sessions/closeAll` cover only those; any other session ID returns `SESSION_NOT_FOUND`, any other target ID returns `TARGET_GONE` (inside the CDP `error` for `cdp/send`), and `webapps/install` of a preview made on another session returns `STALE_DOCUMENT`. Surf does not save which app created a session (Android can give a removed app's UID to another app), so after Surf restarts only trusted callers reach it. Trusted callers reach every session.
- A Surf window on any display other than the phone's own, such as an Agent's BScreen, shows only the sessions opened on that display and those of the BScreen allocations admitted to it. Its start page, address suggestions, tab count and **Tabs** sheet leave out the owner's bookmarks, history, other tabs and their previews; its menu has no **Bookmarks** or **History** and its settings page no **Privacy & data**. A tab the window cannot show returns `SESSION_NOT_FOUND`, and owner-data methods from the window return `PERMISSION_DENIED`.

`data/clear` (**Clear cache & cookies**) clears the HTTP cache, stored site icons, every cookie and the site storage of the JavaScript storage APIs (`localStorage`, IndexedDB, Web SQL and the other origin storage WebView's `WebStorage.deleteAllData` removes). An open page still holds what it already loaded and can write it back, so reload or close signed-in tabs after clearing. History, bookmarks, tabs and installed websites are kept.

Full on-device Agent commands and error codes are documented in the preinstalled [taku-open-access skill](../assistant/assets/skills/taku-open-access/SKILL.md#taku-surf).

## Standalone build

Requires Android SDK 37.0, JDK 17+, Kotlin toolchain, and pinned AndroidX WebKit/Core archives from `image/runtime-assets.lock.json` (fetched automatically by `build.sh` via `scripts/prepare-image-assets.py`):

```sh
bash system/taku-surf/build.sh
# Output: system/taku-surf/out/TakuSurf.apk
```

Installing websites onto Taku Home also requires a matching platform-signed `TakuAgent` APK on the target device.

## Host checks

`bash system/taku-surf/test-host.sh` (JDK 17+, Android SDK platform, Kotlin compiler, Node; no device) runs the Vault fill script and the passkey-hiding script in Node (`tests/fill-script-harness.mjs`, `tests/no-webauthn-harness.mjs`) and checks the Android-free rules in `SurfAccess.kt`, `SurfState.kt` and `SurfTabs.kt`: which callers reach which methods, which sessions an app or an off-display window reaches, how address-bar input becomes an address or a search, and the tab rules (`SurfTabsTest`: a cold 500-tab grid decodes only the cards on screen; an older snapshot never restores over newer navigation, including an immediate reopen and an oversized second save; a restored form result is not a GET; deduplication keeps every shown tab; case variants are one group and **Pinned** is not a group; all 500 sessions with long URLs and unique groups page through `sessions/list`; apps, allocations and the owner have separate capacity and byte budgets; passkey availability on the default and leased displays with and without a provider; the search field at four to three tabs). The scoped model tool's schema, validation and per-allocation leases are checked in `system/assistant/test-native-routing-host.sh` (`DiningBrokerTest`).

### On an isolated emulator

These need a Surf build on an isolated emulator; the rules behind them are host-tested:

- Open 300+ tabs with saved previews, open **Tabs** cold and scroll: memory stays flat (`dumpsys meminfo org.taku.surf`), cards fill in as they scroll into view and blank again far off screen.
- Navigate a tab A → B, let it hibernate (open more tabs than `maxLiveTargets`), reopen it at once: it shows B with its back history. Repeat with a page whose state is over 256 KiB: it reopens at B without history, never at A.
- GET a page, submit a form, hibernate and reopen, then `am force-stop org.taku.surf` and reopen: the tab opens the GET page, not the form result.
- Show the same URL in two windows (main display and a BScreen) plus a background copy, run **Clean up > Close duplicates**: only the background copy closes.
- Create groups `Research` and `research` from two tabs: one chip, counted together; closing it closes both. A group named `__pinned__` is separate from **Pinned**.
- With four tabs, search for one, close it: the search field stays and clearing it shows the other three.
- `capabilities` on the main display and through an Agent lease, with and without a credential provider installed: `webAuthenticationSupport.reason` is `AVAILABLE`, `DISPLAY_UNSUPPORTED` or `NO_CREDENTIAL_PROVIDER`; a passkey sign-in works only where it is `AVAILABLE`, and elsewhere the site offers another method.
- Through the Agent `surf` tool on two BScreen allocations: `sessions_list` paging, `session_update`, `sessions_close_group` and `sessions_close_inactive` each touch only their own allocation; `readOnly` refuses the writes and `ask` shows them for approval.

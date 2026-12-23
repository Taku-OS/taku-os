# Taku Surf (`system/taku-surf`)

`TakuSurf` (`org.taku.surf`) is a platform-signed Android browser installed in `system_ext` on Taku OS development images. It shares browser sessions, User-Agent settings, and Home-installed web app records between the human UI and Taku Agents.

## Key components

| Path | Responsibility |
| --- | --- |
| `Android.bp`, `AndroidManifest.xml` | Soong platform-signed APK definition (`TakuSurf`, minSdk 36 / targetSdk 37) and `org.taku.surf.open-access` provider registration |
| `src/org/taku/surf/SurfActivity.kt`, `SurfChrome.kt`, `SurfPanels.kt`, `SurfSettingsPage.kt` | Browser window, full-width address bar, bottom navigation bar, tab sheet, and User-Agent settings page |
| `src/org/taku/surf/SurfBrowser.kt`, `SurfPage.kt`, `SurfPageScripts.kt`, `SurfState.kt`, `SurfTarget.kt` | WebView session lifecycle, persistent tab state across restarts, navigation, document-start scripts, and `taku.surf.cdp/1` CDP bridge |
| `src/org/taku/surf/SurfWebApps.kt`, `SurfReconcileReceiver.kt` | Web app inspection, Taku Home installation (`org.agentos.agent.home-layout`), and boot reconciliation |
| `src/org/taku/surf/SurfProvider.kt`, `SurfAccess.kt` | Exported `content://org.taku.surf.open-access` ContentProvider; caller authorization and the sessions each caller or window reaches |
| `build.sh` | Standalone development APK build script |

## Default browser & ROM integration

In ROM builds (`image/taku-core.mk`), `TakuSurf` is packaged alongside `TakuSurfBrowserOverlay`, which sets `org.taku.surf` as the default Android browser role (`config_defaultBrowser`) when no existing role holder is configured. Android Settings controls the active default browser, and shell callers can inspect it with:

```sh
cmd role get-role-holders --user 0 android.app.role.BROWSER
```

## Passkeys

Where this WebView can pass WebAuthn to Android's Credential Manager and a credential provider is installed (Google Password Manager, a password manager app), Surf serves passkeys for any site as a browser (`WEB_AUTHENTICATION_SUPPORT_FOR_BROWSER`, with `CREDENTIAL_MANAGER_SET_ORIGIN`). Where it cannot, as on an emulator image without a provider, the WebView would still show pages the API and fail every request ("Error connecting to Web Authentication service"), leaving a sign-in such as Instagram's stuck on its passkey step. Surf then hides WebAuthn from every frame before the page's scripts run (`SURF_NO_WEBAUTHN_SCRIPT`, `SurfWebAuthn.kt`), so sites offer their other ways to sign in; password and other credential requests are untouched.

## Links that leave the web

A page can only navigate to `http` and `https`. The one exception is Taku's own return links, `taku://auth/callback` (the Taku account's Google sign-in; auth.taku.ai returns to no other address) and `taku-account://composio/callback`: when a sign-in that began in Taku (the Taku account's, or an outside app's on the Connector page) redirects the main frame to one, Surf hands it to `org.agentos.assistant` and to no other app. It does so only when the link comes straight from one of Taku's own services (`https` on `taku.ai` or a subdomain: the page shown, or the redirect just before the link), so no other site can send the browser into Taku. Every other non-web link is ignored.

## Agent access & permissions

Surf exposes `content://org.taku.surf.open-access` with session management (`sessions/list`, `sessions/create`, `sessions/show`, `sessions/close`, `sessions/closeAll`, `sessions/navigate`, `sessions/back`, `sessions/forward`, `sessions/reload`, `sessions/stop`), settings (`settings/read`, `settings/set`), bookmarks and history (`bookmarks/list`, `bookmarks/add`, `bookmarks/remove`, `history/list`, `history/clear`), cache and cookies (`data/clear`), web apps (`webapps/inspect`, `webapps/install`, `webapps/open`, `webapps/remove`), capability discovery (`capabilities`), and `taku.surf.cdp/1` CDP commands (`cdp/send` supporting `Target.getTargets`, `Page.navigate`, `Page.reload`, `Page.getNavigationHistory`, `Runtime.evaluate`, `Page.addScriptToEvaluateOnNewDocument`, and `Page.removeScriptToEvaluateOnNewDocument`).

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

`bash system/taku-surf/test-host.sh` (JDK 17+, Android SDK platform, Kotlin compiler, Node; no device) runs the passkey-hiding script in Node against a page that has WebAuthn (`tests/no-webauthn-harness.mjs`) and checks the Android-free rules in `SurfAccess.kt` and `SurfState.kt`: which callers reach which methods, which sessions an app or an off-display window reaches, and how address-bar input becomes an address or a search.

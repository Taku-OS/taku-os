# Taku Surf (`system/taku-surf`)

`TakuSurf` (`org.taku.surf`) is a platform-signed Android browser installed in `system_ext` on Taku OS development images. It shares browser sessions, User-Agent settings, and Home-installed web app records between the human UI and Taku Agents.

## Key components

| Path | Responsibility |
| --- | --- |
| `Android.bp`, `AndroidManifest.xml` | Soong platform-signed APK definition (`TakuSurf`, minSdk 36 / targetSdk 37) and `org.taku.surf.open-access` provider registration |
| `src/org/taku/surf/SurfActivity.kt`, `SurfChrome.kt`, `SurfPanels.kt`, `SurfSettingsPage.kt` | Browser window, full-width address bar, bottom navigation bar, tab sheet, and User-Agent settings page |
| `src/org/taku/surf/SurfBrowser.kt`, `SurfPage.kt`, `SurfPageScripts.kt`, `SurfState.kt`, `SurfTarget.kt` | WebView session lifecycle, persistent tab state across restarts, navigation, document-start scripts, and `taku.surf.cdp/1` CDP bridge |
| `src/org/taku/surf/SurfWebApps.kt`, `SurfReconcileReceiver.kt` | Web app inspection, Taku Home installation (`org.agentos.agent.home-layout`), and boot reconciliation |
| `src/org/taku/surf/SurfProvider.kt` | Exported `content://org.taku.surf.open-access` ContentProvider enforcing caller authorization |
| `build.sh` | Standalone development APK build script |

## Default browser & ROM integration

In ROM builds (`image/taku-core.mk`), `TakuSurf` is packaged alongside `TakuSurfBrowserOverlay`, which sets `org.taku.surf` as the default Android browser role (`config_defaultBrowser`) when no existing role holder is configured. Android Settings controls the active default browser, and shell callers can inspect it with:

```sh
cmd role get-role-holders --user 0 android.app.role.BROWSER
```

## Links that leave the web

A page can only navigate to `http` and `https`. The one exception is Taku's own return links, `taku-account://auth/callback` and `taku-account://composio/callback`: when a sign-in that began in Taku (the Taku account's, or an outside app's on the Connector page) redirects the main frame to one, Surf hands it to `org.agentos.assistant` and to no other app. It does so only when the link comes straight from one of Taku's own services (`https` on `taku.ai` or a subdomain: the page shown, or the redirect just before the link), so no other site can send the browser into Taku. Every other non-web link is ignored.

## Agent access & permissions

Surf exposes `content://org.taku.surf.open-access` with session management (`sessions/list`, `sessions/create`, `sessions/show`, `sessions/close`, `sessions/closeAll`, `sessions/navigate`, `sessions/back`, `sessions/forward`, `sessions/reload`, `sessions/stop`), settings (`settings/read`, `settings/set`), bookmarks and history (`bookmarks/list`, `bookmarks/add`, `bookmarks/remove`, `history/list`, `history/clear`), cache and cookies (`data/clear`), web apps (`webapps/inspect`, `webapps/install`, `webapps/open`, `webapps/remove`), capability discovery (`capabilities`), and `taku.surf.cdp/1` CDP commands (`cdp/send` supporting `Target.getTargets`, `Page.navigate`, `Page.reload`, `Page.getNavigationHistory`, `Runtime.evaluate`, `Page.addScriptToEvaluateOnNewDocument`, and `Page.removeScriptToEvaluateOnNewDocument`).

- Trusted callers (`UID 0 / 1000 / 2000`, platform-signed `org.agentos.assistant`, and platform-signed `org.agentos.agent` for `webapps/open` and `webapps/remove`) have direct access.
- `agent/execute` and `agent/revoke` require `UID 0` (Broker identity).
- Ordinary third-party apps (`UID >= 10000`) are governed by the central App Permission Center (`content://org.agentos.assistant.permissions`, default `deny`), requiring `taku.control` for read-only methods and `taku.root` for state-changing, script, and session operations. Bookmarks, history and `data/clear` are the owner's browsing data and are refused to these apps whatever they were granted.

`data/clear` (**Clear cache & cookies**) clears the HTTP cache, stored site icons, every cookie and the site storage of the JavaScript storage APIs (`localStorage`, IndexedDB, Web SQL and the other origin storage WebView's `WebStorage.deleteAllData` removes). An open page still holds what it already loaded and can write it back, so reload or close signed-in tabs after clearing. History, bookmarks, tabs and installed websites are kept.

Full on-device Agent commands and error codes are documented in the preinstalled [taku-open-access skill](../assistant/assets/skills/taku-open-access/SKILL.md#taku-surf).

## Standalone build

Requires Android SDK 37.0, JDK 17+, Kotlin toolchain, and pinned AndroidX WebKit/Core archives from `image/runtime-assets.lock.json` (fetched automatically by `build.sh` via `scripts/prepare-image-assets.py`):

```sh
bash system/taku-surf/build.sh
# Output: system/taku-surf/out/TakuSurf.apk
```

Installing websites onto Taku Home also requires a matching platform-signed `TakuAgent` APK on the target device.

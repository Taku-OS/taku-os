---
name: taku-app-development
description: Develop or modify applications on Taku Android, including an ordering app from a scanned or attached menu photo. Choose a route from the actual device tools and the requested app experience.
---

Use the current Taku conversation and existing execution tools. Inspect the Harness environment and actual paths before choosing a route. Do not start another model process.

Before starting app development, mark the current active turn as an app-build workflow using
`content://org.agentos.agent.home-assistant`. Read `assistant/get` for `threadId` and
`turn.turnId`, and confirm they are this conversation/turn; never label another conversation.
Call `assistant/app-build` with `{"threadId":"THREAD","turnId":"TURN","active":true}`.
Only this explicit app-development marker shows the **Building...** compact island. Ordinary
chat, speech recognition, searches, errors and approval waits never show that capsule.
In a final cleanup step call the same method with `active:false`. Turn completion, failure,
interruption, approval waiting and changing turns also suppress the capsule automatically.
The marker affects presentation only; it never starts a build or changes task execution.
If the current UI session is unavailable, continue the actual work without inventing a status.

Prefer an available lightweight Web or Mini-App shell for menus, forms and other small utilities.
A content update can appear in seconds without recompiling Java. For the React app-kit host,
check that the host, esbuild and API service are installed, then use the generation contract
and seed interfaces. Keep UI and Agent calls on the same business API.

For a scanned or manually attached menu photo, follow [the Menu Scan workflow](references/menu-scan.md).
A request such as "Build an app for me" qualifies when the turn includes a readable menu and
the user gives no other purpose. Use the photo and any OCR rows. Choose the fixed native
template when the requested experience needs a standalone APK or the native Chat launch action.
If no lightweight shell is available, use the native menu template when the user has not
ruled out a native app and on-device compilation and signing are ready. If either condition
fails, show the menu in Chat and update the total as the user chooses dishes.
Check `capabilities.nativeCompilerPrepared` and run the template's preflight in the build
shell before native source lookup or input preparation. The worker uses verified compiler jars and executes native tools from the ROM. Use the available shell or Chat route when native setup is unavailable.
After preflight succeeds, start source lookup once the branch and dishes are confirmed
and prepare dish details in parallel.

To turn a generated 3D model into its own viewer app, or to read, change or export an installed
figurine's settings, read [figurine.md](references/figurine.md).

For other native Android components and platform APIs, read [native.md](references/native.md).
Its first-use installer provisions the compiler. The system installer signs with the device key and presents an approval card.
Doric and HapJS are historical alternatives. Use them only when their host is installed
and suits the request.

Keep source, app data and build artifacts in the selected application's directory. Generate
project-specific business logic for general app development. Preserve existing application data
on requested updates. Distinguish build success, installation, UI interaction and actual
system/API results. A generated ordinary APK does not inherit Agent root permissions.

When tools or dependencies are absent, identify the missing component explicitly and use an available route that still meets the request, or explain the required setup. Do not copy account state or personal signing material. Do not claim every Android API or arbitrary Gradle project is supported.

For native plugin management, the device command `taku-plugin list` exposes the same workspace catalog, version and enabled state as the plugin screen. `taku-plugin status` shows MCP status. Use `taku-plugin install MARKETPLACE_PATH NAME`, `taku-plugin enable ID`, `taku-plugin disable ID`, or `taku-plugin uninstall ID`. Successful mutations reload MCP; exit 2 means the mutation succeeded but reload failed, so inspect state before retrying. Upgrade and rollback are not available. Third-party MCP currently runs with root runtime privileges; only use trusted sources.

# Confirm touch probe on an isolated emulator

This probe checks Confirm's 500 ms hold on a broker card (`useConfirmGuard` in
`src/chat/QuestionCards.tsx`) with real Android touch events reaching real React Native
components. It drives the `?confirm=bill|batch` shot (`src/gallery/ConfirmTouchShot.tsx`):
the chat's own cards, guard and row clock (`useRowsMoved`) at the end of a real `FlatList`,
the list following and browsing through the chat's reducer, the keyboard reaching the list
through `onImeInsets`, and a sidebar sliding on the native driver. Answers go to the shot's
counter. No gateway, account, broker or paid service is involved.

The shot exists only in development builds. A release bundle folds `__DEV__` to false and
drops it (`src/app/components.tsx`), so the probe needs the **debug** TakuAgent
(`assembleDebug`). It loads its JavaScript from Metro through React Native's own DevSupport.

## What it checks

For every timed touch the probe moves the rows, waits until `movedAt` holds still for
700 ms, and reads it at full precision from the shot's probe line. Then it lands one finger
at `T - 1` (must be refused) or `T` (must be taken), with `T = ceil(movedAt + 500)`. The
production rule `touchAt - movedAt >= 500` is unchanged. Injected event times only rise.
Each injection's result is checked. Each check reads the shot's numbered log of what JS
received:

- `touchStart` arrives at its injected event time.
- It is judged against the `movedAt` that was read; the gap between the touch time and
  `performance.now()` shows that both use one clock.
- The order is `touchStart`, `press`, `touchEnd`. `onPress` runs before `onTouchEnd`, so a
  refused touch never reaches a cleared verdict.

| Card | Scenario | Expected |
| --- | --- | --- |
| bill | `hold-edge` | T - 1 refused, T taken; confirm counted once |
| bill | `two-fingers` | first finger at T - 1, second at T, first up, then second (`ACTION_POINTER_DOWN`/`ACTION_POINTER_UP`): JS receives `touchStart`, `touchStart`, `touchEnd` (one finger left, refusal kept), `press` refused, `touchEnd` (no finger left, verdict cleared); confirm never counted. A one-finger tap at T right after is taken |
| bill | `cancel-right-after-a-move` | Cancel within the hold answers at once |
| bill | `drag-takes-the-touch` | a would-be-taken touch dragged by the list: `touchCancel`, no press |
| bill | `accessibility-click` | accessibility click path (`ACTION_CLICK`) within the hold: press goes through |
| bill | `details-fade` | Edit details answers at once. A Confirm touch while Details fade out (logged `details: fading`, down no earlier than the Details tap's mark and before the folded layout) is refused, judged against the Details tap. The folded layout after the 100 ms fade marks a move, and the hold restarts there (T - 1 refused, T taken) |
| bill | `sidebar-return` | a touch during the slide-out (down no earlier than JS began the close, up before the sidebar is gone) reaches nothing; the hold starts when the sidebar is gone (T - 1 refused, T taken) |
| bill | `keyboard` | the keyboard resizes the list and marks a move; T - 1 refused, T taken with the keyboard up |
| batch | `column-layout` | Confirm keeps the column's full width, stacked over Edit details and Not now |
| batch | `hold-edge`, `drag-takes-the-touch`, `accessibility-click` | as for the bill |
| batch | `edit-right-after-a-move`, `not-now-right-after-a-move` | answer at once |

The accessibility case uses the accessibility click path. It is **not** a TalkBack gesture
acceptance.

## Environment

- An AVD of its own, API 36 (Android 16) Google APIs, `arm64-v8a` on Apple silicon (set
  `TAKU_AGENT_ARCHITECTURES=x86_64` for an x86_64 image), with a hardware GPU. Name its adb
  serial explicitly and leave other emulators alone.
- **No Taku ROM.** A Taku ROM ships `org.agentos.agent` as a platform-signed system app, and
  a debug-keystore build cannot replace it. `run.sh` refuses such a device.
- A phone profile at least about 900 dp tall (for example Pixel 9: 1080 × 2424 at 420 dpi).
  The bill card with Details open must fit between the probe line and the composer.
- `system/agent-app/node_modules` installed with its install scripts (`npm ci`):
  `react-native-enriched-markdown` downloads its tree-sitter grammars at install, and the build
  stops without them. If they were skipped, run `npm rebuild react-native-enriched-markdown` in
  `system/agent-app`.
- Kotlin compiler, as `scripts/kotlin-env.sh` finds it: `TAKU_KOTLINC`, `kotlinc` on the
  path, or `kotlin-compiler-2.3.20.zip` extracted to `out/toolchains/kotlin-2.3.20/`.
- No network service. Metro runs on the host and reaches the emulator through `adb reverse`.

## Build and run

From the repository root:

```sh
bash system/agent-app/tests/confirm-touch-device/build.sh
SERIAL=emulator-5560 bash system/agent-app/tests/confirm-touch-device/run.sh
```

`build.sh` runs the release script's preparation and the Expo prebuild, then builds
`:app:assembleDebug` without Expo's dev client (`without-dev-client.init.gradle` excludes
`expo-dev-client`, `expo-dev-launcher`, `expo-dev-menu` and `expo-dev-menu-interface` from
autolinking). The dev client's launcher and dev menu read the app's ReactHost by reflection as
React Native's `ReactHostImpl`; the app's ReactHost is `TakuReactHost`, which wraps one, so the
dev menu throws as soon as `MainActivity` starts. The release build is not touched. Gradle signs
the APK with the Expo template's `android/app/debug.keystore`. `build.sh` then compiles the probe
and signs it with that same keystore, and fails if the two certificates differ, because Android
instruments an app only from an APK with the app's certificate. `build.sh app` and `build.sh probe` build one part.

`run.sh` installs both APKs on `$SERIAL`. It turns animations on and lets the soft keyboard
show beside a hardware one, restoring the previous values on exit. The Details fade needs
animations; with Remove animations on, the shot would have no fade. It starts Metro
(`expo start --localhost`) on a free port, or on `METRO_PORT` if set, and refuses
a port that something else already holds. Before the app loads anything it checks that the port's
only listener is the Metro it started and that `/status` names this worktree's
`system/agent-app` in `X-React-Native-Project-Root`, so another worktree's Metro never serves the
shot. It then reverses that port (on exit it removes only a reverse it made itself) and runs the
bill and batch cards (or the ones named: `run.sh bill`), each under a fresh run id:

```sh
adb -s $SERIAL shell am instrument -w -e variant bill -e metro http://127.0.0.1:$PORT \
  -e runId $RUN_ID org.agentos.agent.confirmtouch/.ConfirmTouchProbe
```

The probe writes the run id into its report and result bundle and names its files by it
(`files/confirm-touch/<card>-<runId>.json`, `<card>-<runId>-<scenario>.png`). `run.sh` reads a
card's report only if `am instrument` exited 0 and printed `INSTRUMENTATION_RESULT: runId=<runId>`
and an `INSTRUMENTATION_CODE`. The report's `runId` and card must match, and the code must agree
with the report (`-1` exactly when every check passed), so an earlier run's report never passes
for this one.

Before the app's own `onCreate`, the probe sets the app's `debug_http_host` preference to that
Metro (`127.0.0.1:$PORT`), where React Native's DevSupport looks for the bundle. It then opens
`taku-agent://components?confirm=bill`. The first load waits up to 240 s for Metro's first
bundle.

## Results

`run.sh` prints `PASS`/`FAIL` per scenario with each failed check, and exits non-zero if any
check failed. It copies these files into `out/confirm-touch/`:

- `bill.json` and `batch.json`: the full report of this run. This includes its `runId`, the environment, every check
  with its detail, and for each timed touch the `movedAt` read, `T`, the injected time and the
  shot's log entries.
- `<card>-<scenario>.png`: a screenshot after each scenario.
- `<card>.instrument.txt`: the instrumentation output, also carrying the report.
- `metro.log`: Metro's output.

Inspect the screenshots before quoting them. The report and the screenshots also remain in
the app's `files/confirm-touch/`, under their run id (`adb -s $SERIAL shell run-as org.agentos.agent ls files/confirm-touch`).

## Limits

- The shot is a development bundle from Metro on a stock emulator. It is neither the release
  APK nor a Pixel nor the Taku ROM. The card's data are fixtures in the broker's format
  (`src/model/serviceConfirmFixture.ts`), not a card the broker queued.
- Timing is exact at the edge only for the rule as written. A real finger's own timing on
  other hardware is not measured.

Afterwards: `adb -s $SERIAL uninstall org.agentos.agent.confirmtouch`, `adb -s $SERIAL uninstall
org.agentos.agent`, and remove `out/confirm-touch/` and the generated `system/agent-app/android/`.

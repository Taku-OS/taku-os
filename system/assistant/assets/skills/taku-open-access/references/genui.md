# On-device NSH GenUI (`genui/*`)

Use the [shell helpers and access rules](../SKILL.md) for these commands (`D=content://org.agentos.assistant.open-access`).

Taku OS compiles model-authored **NSH TSX projects** (`v0.10.1`, `taku-ui` `v1.0.0`) on the phone inside an isolated non-privileged compiler worker (`org.agentos.nshgenui:compiler`) and renders them natively through `NshView` (`org.agentos.nshgenui`, zero network permissions, inline `SurfaceControlViewHost` embedding for Chat, Panels, and Home Feed plus dedicated full-screen fallback).

## Commands (`content://org.agentos.assistant.open-access`)

```sh
D=content://org.agentos.assistant.open-access
taku_call "$D" genui/capabilities '{}'
taku_call "$D" genui/projects/find '{"presentationRef":"chat:t1:turn2","query":"scoreboard"}'
taku_call "$D" genui/projects/get '{"projectId":"proj-abc","projectRevision":1}'
taku_call "$D" genui/builds/submit '{"requestId":"req-1","presentationRef":"chat:t1:turn1","expectedProjectRevision":0,"project":{"purpose":"Live basketball scoreboard","entry":"App.tsx","files":{"App.tsx":"..."},"reusable":true,"sourceIndependentOfConversation":true},"params":{"gameId":"g1","homeTeam":"Lakers","awayTeam":"Warriors"}}'
taku_call "$D" genui/builds/submit '{"requestId":"req-2","presentationRef":"chat:t2:turn1","expectedProjectRevision":0,"project":{"projectId":"proj-abc","projectRevision":1},"params":{"gameId":"g2","homeTeam":"Warriors","awayTeam":"Celtics"}}'
taku_call "$D" genui/builds/list '{"presentationRef":"chat:t1:turn1"}'
taku_call "$D" genui/builds/get '{"buildId":"bld-123"}'
taku_call "$D" genui/builds/cancel '{"buildId":"bld-123","requestId":"cancel-1"}'
taku_call "$D" genui/builds/open '{"buildId":"bld-123"}'
taku_call "$D" genui/views/get '{"presentationRef":"chat:t1:turn1"}'
taku_call "$D" genui/views/pushData '{"presentationRef":"chat:t1:turn1","data":{"homeScore":102,"awayScore":98}}'
taku_call "$D" genui/views/dispatch '{"presentationRef":"chat:t1:turn1","projectRevision":1,"requestId":"op-1","operationId":"switchTab","args":{"tab":"box"}}'
taku_call "$D" genui/views/receipts/get '{"receiptId":"rcpt-123"}'
```

## Contract & Reuse Rules

- **Discover before authoring:** Call `genui/projects/find` first. Only revisions owned by the current Android user that are marked `reusable:true`, `sourceIndependentOfConversation:true`, and `mountVerified:true` (confirmed mounted with a rendered frame via `genui/views/get`) are returned.
- **Reuse without recompiling:** Submit `project: {"projectId":"...","projectRevision":N}` to bind an existing revision to a new `presentationRef` with new `params`. Compatible cached artifacts return `reused:true`.
- **Adapt / derive:** Call `genui/projects/get` to read authorized source, then submit modified source with `derivedFrom: {"projectId":"...","projectRevision":N}`. Prior revisions and existing presentation bindings remain untouched.
- **Data vs source revisions:** Business data updates use `genui/views/pushData` (`host.on("taku.data", ...)`), avoiding recompilation. Source or asset changes compile a new `projectRevision` while Chat turn, Panel, and Feed IDs stay stable.
- **`taku-ui` (`v1.0.0`):** Always available from the fixed on-device dependency set (`import { TakuSurface, TakuCard, TakuButton, TakuChip, TakuBadge, TakuInput, TakuTabs, TakuDialog, TakuKeyValue, TakuDivider, TakuSwitch, TakuSlider, TakuProgress, TakuTokens } from "taku-ui"`). Full docs, `.d.ts` declarations, and tokens are returned by `genui/capabilities`.
- **Home Feed publication (`taku-nsh-1`):** `feed/publish` and `feed/generate` require `ui.catalog:"taku-nsh-1"` with `ui.project: {presentationRef, projectId, projectRevision, artifactKey, params?}`. Legacy `taku-feed-1` publication is rejected with `LEGACY_FORMAT_RETIRED`; historical legacy records show their stored readable `summary`.

## Permissions & Errors

- Trusted callers (`UID 0 / 1000 / 2000` and platform-signed components) have direct access. Ordinary third-party apps are governed by `content://org.agentos.assistant.permissions` (default `deny`): `genui/capabilities` requires `taku.control`; all other `genui/*` methods require `taku.root`.
- Common errors: `INVALID_ARGUMENT`, `INVALID_PROJECT`, `INVALID_ASSET`, `REMOTE_IMPORT_FORBIDDEN`, `PROJECT_TOO_LARGE`, `ASSET_TOO_LARGE`, `OUTPUT_TOO_LARGE`, `COMPILE_FAILED`, `COMPILER_TIMEOUT`, `COMPILER_BUSY`, `VERSION_CONFLICT`, `DATA_REVISION_CONFLICT`, `IDEMPOTENCY_CONFLICT`, `PROJECT_NOT_FOUND`, `BUILD_NOT_FOUND`, `BUILD_NOT_COMPILED`, `VIEW_NOT_FOUND`, `VIEW_NOT_MOUNTED`, `RECEIPT_NOT_FOUND`, `RENDER_HOST_UNAVAILABLE`, `LEGACY_FORMAT_RETIRED`, `PERMISSION_DENIED`.

## Native Broker Tool (`taku_phone.genui`)

Actions: `capabilities`, `find_projects`, `get_project`, `submit_project`, `list_builds`, `get_build`, `cancel_build`, `open_build`, `get_view`, `push_data`, `dispatch_operation`, `get_receipt`. Interrupting a turn automatically cancels any pending build submitted during that turn.

## NSH v0.10.1 TSX Authoring Rules
- Import core primitives and host bridge from `"nsh"`: `import { host, mount, signal, Text, View, Scroll, Canvas, List } from "nsh";`.
- **Always call `mount(App);`** at the end of `App.tsx` (exporting default without `mount(App)` fails compilation / renders blank).
- **Signals:** read via `val()`, write via `val.set(next)` or `val.update(fn)` — never `.value` or React `useState`.
- **Charts (`nsh/base/plot`):** `<Plot data={rows} xScale={{ type: "band", paddingInner: 0.3, paddingOuter: 0.2 }} yScale={{ type: "linear", domain: [0, 100] }} style={{ height: 180 }}>` with `<Bar value="temp" cornerRadii={4} style={{ fill: "#FF5A1F" }} />`, `<Grid y={[...]} />`, `<PlotAxis placement="bottom" />`, `<PlotAxis placement="left" />`.
- **Virtualized lists:** `<List each={rows} estimatedItemSize={44}>{(item) => <Text>{item().label}</Text>}</List>` (`item` is an accessor `item()`).

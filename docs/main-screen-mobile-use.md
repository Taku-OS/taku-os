# Main-screen Mobile Use — implementation prerequisites

Status: **not available on-device**. This document and the host admission tests
are groundwork, not a new public interface. Existing background-screen
operations and Quickstep Recents are unchanged.

The existing `taku_phone` operations acquire an independent screen through
`DedicatedScreensOnDevice`. A `PhoneExecutionScreens.Screen` has a positive
display ID, a generation, and a verified virtual-display host connection. A
display-0 controller must not fabricate one of those screen handles.

## Required system-side guarantees before exposing an endpoint

- Use the system's current display, user, foreground window and protection
  state. Unknown state is a refusal, not a default unlocked/clear state.
  Reject off/locked displays, protected windows (including secure layers),
  credential entry and system permission surfaces; never return a partial
  or black screenshot in place of a refusal.
- The system input path needs an authoritative main-display ownership and
  interruption boundary. A user touch, hardware key, manual foreground
  transition, lock or explicit stop revokes the grant before further agent
  events are admitted. Cancel a pending agent gesture without swallowing
  the user's input. Checking foreground state or polling between shell
  commands cannot establish this property.
- The actual permission center and the conversation's existing authorization
  must be checked, including revocation and exact `ask` approval. No
  caller-supplied UID, approval boolean or window metadata is authoritative.
  Reuse existing irreversible-action confirmation. Use the existing app
  catalog and workspace policy for launches.
- Show the active grant using a user-visible system surface with Stop and
  release on cancellation, disconnect or turn end. BScreen allocations
  and their per-display input leases remain independent.
- Expose distinct main-screen tools with explicit user intent; do not change
  the meaning of `open_app`, `observe_background`, `tap`, `swipe` or
  `type_text`. Keep the default workflow on BScreen.

`MainScreenAdmission` models the fail-closed checks for a trusted snapshot
and single action grant. Its generation is supplied by the prospective
system controller; it is not itself a user input monitor or ownership
arbiter. Revalidation and dispatch must ultimately share a system-side
admission boundary. Do not wire the class directly to shell injection or
use it as proof that takeover works.

Host test: `bash system/assistant/test-main-screen-admission-host.sh`.
The tests exercise decisions with simulated states, not platform permissions,
secure capture, hardware input or runtime ownership.

## Remaining integration and acceptance

| Item | Verification required |
| --- | --- |
| System navigation | Existing Quickstep provider home/list/open and main-display Back; compare actual focused task |
| Launch and observations | Catalog/policy, display-0 launch, real screenshot metadata, protected-window refusal |
| Input and takeover | Real tap/swipe/text, human touch/key/focus interrupt, cancellation, visible Stop |
| Authorization | Real readOnly/ask/full, caller identity and permission-center default deny, lock and protected-window refusal |
| Regression | BScreen leases and gestures unchanged |

Do not advertise new open-access commands or native tool names in the
preinstalled skill until these operations are implemented and exercised
against the matching isolated Taku emulator image.

## Integration map (main `1b2fdbf0`)

These are implementation constraints from the existing source, not implemented
main-screen capabilities:

| Boundary | Existing authority and required integration |
| --- | --- |
| Conversation authorization | `NativeBridge.request` handles `readOnly`, action-specific `ask` approval and active turns. `executePhone` passes its `approved` fact only to Surf today. Main-screen dispatch must bind the exact approved request and recheck revocation/turn end; an argument supplied by a tool caller is not approval. |
| Android caller authorization | `AppPermissionProvider.enforceLocal` and the provider's `check` use the actual caller UID and the shared permission store. Capture the Binder caller before clearing identity. The Quickstep `TakuRecentsProvider` currently allows trusted callers only; it does not consult the permission center for ordinary apps. |
| Navigation and recent tasks | Quickstep's `list`, `home` and `open` already use ActivityTaskManager. Existing `open` has no explicit display option. Check the task's actual display and policy so resuming it cannot move an App held on a BScreen onto display 0. |
| App launch | `PhoneAppCatalog.requireLaunchable*` resolves the current-user launch target, and `WorkspacePolicy.requireAppAllowed` validates policy. `PhoneAppLaunch.open` currently also requires a live BScreen gesture lease. Reuse launch validation without constructing a fake display-0 `PhoneExecutionScreens.Screen`. |
| Pointer streams | `PhoneGestures.GestureGuard` validates the virtual-display host over `taku-mirror-*`; `PhoneExecutionScreensPointers` owns those per-screen pointers. Main-screen events need a separate system-owned revocation boundary, with serialized admission and cancellation, while sharing only the lower-level event implementation. |
| Unicode text | `PhoneTextInput.main` deliberately refuses `display <= 0`. Text uses accessibility `ACTION_SET_TEXT`, not InputManager injection, so protecting only injected pointer/key events cannot protect text actions. Keep the BScreen restriction until the authoritative main-screen grant also covers text dispatch. |
| Capture and protection | Memory's `ObservationService.takeScreenshotOfWindow` checks a single window and discards the pixels. It is not a whole-display protected-layer check. Main observation must refuse protected display content and revalidate capture metadata at the system boundary; neither an empty bitmap nor a foreground package name establishes safety. |
| Stop and cleanup | Bind main-screen grant release to native turn cancellation, permission changes, worker/process death, lock and visible Stop. A grant's generation in this host model is only an input; this class does not listen to any of those events. |

The host test also covers unknown/null platform metadata, revoked caller access,
expired ASK approval, user switching, rotation/size changes and portrait/landscape
coordinate edges. It does not test the real App Permission Center's default deny
or the classification and cancellation of human input; those remain device tests.

## Required isolated device environment

The main-branch emulator product is ARM64 Lineage 24 / Android 17. Its launcher
requires acceleration and verifies a receipt plus nine image hashes. A stock
API 36 AVD or an older release image is useful for limited exploration but is
not evidence that the candidate framework, Quickstep, Assistant and BScreen
work together. Use fresh userdata and an explicit adb serial. Never modify a
personal device or another task's AVD to fill this gap.

Before enabling a main-screen endpoint, obtain a buildable isolated platform
checkout at the pinned revisions, matching component inputs, and a bootable
candidate image with its source SHA and receipts. An x86_64 test image must
also provide the native components needed for the claimed acceptance flow;
the existence of an x86_64 product branch alone does not establish that.

# Taku OS engineering contract

Taku OS treats agents as users of the phone. Every setting, state, and user-visible data type
must be discoverable and readable by an Agent through standard on-device Android
interfaces (such as `settings`, `content`, or `cmd`); every operation the GUI
can perform must also be available to the Agent. Both paths must use the same
authoritative data and validation. Agent and ADB shell callers (`UID 0 / 1000 / 2000`
and platform-signed system components) receive direct access; ordinary third-party
Android applications (`UID >= 10000` without platform signature) are governed by the
central App Permission Center (`content://org.agentos.assistant.permissions`, default
mode `deny`). Document the actual commands,
parameters, errors, and any genuinely unavailable upstream data in the
preinstalled agent documentation. Verify reads and writes against the GUI's
source of truth on an isolated emulator for every new setting or feature.

Local app installation under `org.agentos.localapp.*` uses the same installer for root
(UID 0), the system Agent (UID 1000), ADB shell (UID 2000), and platform-signed components.
Each request still requires approval for the exact APK. Ordinary apps are denied with
`SecurityException: Untrusted installer caller`; `LocalAppCli` exits 1 on rejection.
Check access with `content call --uri content://org.agentos.localinstaller --method check`.
Submit an aligned unsigned APK with
`CLASSPATH=/system_ext/framework/agentos-task-broker.jar app_process /system/bin org.agentos.lab.LocalAppCli /data/local/tmp/app.apk`.
The framework rejects direct `pm install` for this namespace with exit 1 and
`INSTALL_FAILED_VERIFICATION_FAILURE: Local apps require the system local app installer`;
use the shared installer above to preserve signing, policy validation, and approval.

Existing component-specific AGENTS.md instructions continue to apply.

`npm run verify` runs every command of its check scripts as a separate process, side by side
and in no fixed order (`scripts/run-checks.py`; `--shuffle` randomizes it). Each check must
therefore stand alone: create what it needs in its own temporary directory, never rely on
another check having run first, and leave no files, processes or environment changes behind.
Add a new check as one more `&&` command in its script; record durations with `--record`.

Run `npm run hooks` once per clone. It enables `.githooks/pre-push`, which runs the
structure gate, a secret scan of the outgoing commits and ESLint on changed agent-app files
in a few seconds, before CI would report the same failures minutes later.

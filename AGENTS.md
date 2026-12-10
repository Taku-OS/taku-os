# Taku OS engineering contract

Taku OS treats agents as users of the phone. Every setting, state, and user-visible data type
must be discoverable and readable by an Agent through standard on-device Android
interfaces (such as `settings`, `content`, or `cmd`); every operation the GUI
can perform must also be available to the Agent. Both paths must use the same
authoritative data and validation. Agent and ADB shell callers (`UID 0 / 1000 / 2000`
and platform-signed system components) receive direct access except for the local app install boundary below; ordinary third-party
Android applications (`UID >= 10000` without platform signature) are governed by the
central App Permission Center (`content://org.agentos.assistant.permissions`, default
mode `deny`). Document the actual commands,
parameters, errors, and any genuinely unavailable upstream data in the
preinstalled agent documentation. Verify reads and writes against the GUI's
source of truth on an isolated emulator for every new setting or feature.

Local app installation under `org.agentos.localapp.*` is reserved for the system Agent
(`UID 1000`). Signing and updating these apps preserves private app data and requires
approval for the exact APK. Root (UID 0) and ADB shell (UID 2000) cannot submit installs.
`LocalAppCli` exits 1 with `INSTALL_STATUS=failed java.lang.SecurityException: Untrusted installer caller`.
The framework rejects `pm install` for this namespace with exit 1 and
`INSTALL_FAILED_VERIFICATION_FAILURE: Local apps require the system local app installer`.

Existing component-specific AGENTS.md instructions continue to apply.

`npm run verify` runs every command of its check scripts as a separate process, side by side
and in no fixed order (`scripts/run-checks.py`; `--shuffle` randomizes it). Each check must
therefore stand alone: create what it needs in its own temporary directory, never rely on
another check having run first, and leave no files, processes or environment changes behind.
Add a new check as one more `&&` command in its script; record durations with `--record`.

Run `npm run hooks` once per clone. It enables `.githooks/pre-push`, which runs the
structure gate, a secret scan of the outgoing commits and ESLint on changed agent-app files
in a few seconds, before CI would report the same failures minutes later.

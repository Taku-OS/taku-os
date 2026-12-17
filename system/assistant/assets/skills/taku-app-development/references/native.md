# On-device native Java development

Choose this path for native Android capabilities or a standalone APK. For lightweight
tools, including menus, use an available Web or Mini-App shell.

Check `capabilities.nativeCompilerPrepared` before preparing inputs. Native executables run from the ROM under enforcing SELinux. Use an available lightweight
shell when this capability is false, or report the missing native capability if the
request specifically requires an APK. For an explicitly requested development setup,
run preflight in the shell that will build the app:

```sh
kit=/system_ext/etc/taku/app-kit
sh "$kit/build-native.sh" --check-env
```

Run from the authorized system or development shell. The ARM64 toolchain installs at
`/data/local/agentos/toolchain/`. The installer downloads the versioned GitHub Release
archive named in `$kit/toolchain.device.lock`. Before publication (HTTP 404) or when
offline, use `--install --archive /absolute/path/to/toolchain.tar.gz`. Both paths check
the archive size and SHA-256 and verify each extracted file against the ROM's SHA-256 list.
Exit 69 lists missing compiler files. Exit 78 means the trusted installer is unavailable to this caller. The native executables and libraries come from
the ARM64 system image. The system Agent invokes the builder with the actual background display:

```sh
TAKU_APP_DISPLAY=<backgroundDisplayId> sh /system_ext/etc/taku/app-kit/build-native.sh <project>
```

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

Callers that drive `content://org.agentos.localinstaller` directly upload through
`begin`, `append`, `finish` and `status`, and may bind the request to one package with the
optional string extra `package` at `begin`. Without that key the request accepts any valid
local app package. A `package` key that is null, not a string or not a valid
`org.agentos.localapp.*` name fails `begin` with
`SecurityException: Package outside the local app namespace` and creates no request.
With a valid name, `finish` still returns at once; if the uploaded APK declares another
package, `status` later reports `state=failed` with
`error=SecurityException: APK is not the requested package`, before signing or approval.
`LocalAppCli` does not send `package`, so the binding is active only on the direct provider path.

Write `AndroidManifest.xml` and `src/` for a standalone Java app. Use a lowercase package
under `org.agentos.localapp.` and set the target SDK to the current device API or higher.
Only INTERNET and ACCESS_NETWORK_STATE are allowed. The builder compiles with ECJ and D8 and
links and aligns the APK. The system installer creates and reuses its own device signing key.

`INSTALL_STATUS=waiting_for_user` means the install request is pending. Ask the user to
review the Taku card displaying the exact package, version, permissions and SHA-256. Wait for
`INSTALL_STATUS=installed` before launching or reporting success. Cancellation returns exit 4.
A failed submission reports the reason and exits nonzero. Fix that specific error before retrying.
For updates keep the same package name and strictly increase `versionCode`. The card names the
existing app, shows the version change and warns before replacing an app from another session.
The CLI passes the Agent shell's `CODEX_THREAD_ID` as the owner. Older callers default to `legacy`.
Builder preflight reports `APP_KIT_STATUS=installer_unavailable` and exits 78 if the installer rejects the caller.
Verify the installed app opens on the chosen display and preserves its data.

For an Agent-callable business interface, keep UI and API on the same business implementation. Android ContentProvider is one tested option; expose it under an explicit permission appropriate to the caller. Validate parameters and real state, because the `content` CLI can print an application exception while returning exit code zero.

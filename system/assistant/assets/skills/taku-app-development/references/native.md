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

Write `AndroidManifest.xml` and `src/` for a standalone Java app. Use a lowercase package
under `org.agentos.localapp.` and set the target SDK to the current device API or higher.
Only INTERNET and ACCESS_NETWORK_STATE are allowed. The builder compiles with ECJ and D8 and
links and aligns the APK. The system installer creates and reuses its own device signing key.

`INSTALL_STATUS=waiting_for_user` means the install request is pending. Ask the user to
review the Taku card displaying the exact package, version, permissions and SHA-256. Wait for
`INSTALL_STATUS=installed` before launching or reporting success. Cancellation returns exit 4.
A failed submission reports the reason and exits nonzero. Fix that specific error before retrying.
For updates keep the same package name, increase the version and submit the new build for approval.
Verify the installed app opens on the chosen display and preserves its data.

For an Agent-callable business interface, keep UI and API on the same business implementation. Android ContentProvider is one tested option; expose it under an explicit permission appropriate to the caller. Validate parameters and real state, because the `content` CLI can print an application exception while returning exit code zero.

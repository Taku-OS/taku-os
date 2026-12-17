# Fixed-template Figurine App

Each generated 3D figurine becomes its own small app. The development ROM installs this
template under `/system_ext/etc/taku/app-kit`. Run the builder from an owner-user system Agent
after the figurine's GLB has been downloaded.

```sh
kit=/system_ext/etc/taku/app-kit
sh "$kit/figurine-app/build.sh" --check-env
sh "$kit/figurine-app/build.sh" --title 'Nailong' --model /data/local/agentos/work/3d/<task>/base_basic_pbr.glb \
  --reference /data/local/agentos/work/3d/input/<crop>.jpg
```

Preflight and its exit codes match the [menu builder](../menu-app/README.md): 0 prints
`APP_KIT_STATUS=ready`, 69 reports missing or invalid build files, 78 an unavailable installer,
77 denied execution, 70 a native tool failure and 75 a lock conflict. Exit 2 indicates invalid
arguments. Execution requires Android API 36+.

## Input

- `--title` names the launcher icon and the viewer: 1 to 40 visible characters.
- `--model` is a self-contained glTF 2 binary of at most 56 MiB: one embedded buffer, embedded
  textures, at least one mesh and no required extensions. The local app installer accepts APKs
  up to 64 MiB, and the viewer and reference use the rest.
- `--reference` is optional: the picture the figurine was made from, up to 24 MiB and 40
  megapixels. The builder re-encodes it for the compare card in the viewer.

The validator renders the launcher subject offline from the packaged GLB at its initial orientation.
It omits the print base and places the figure over the template saucer. Themed icons use the shared
monochrome layer. If a validated model cannot be drawn as opaque static triangles, rendering fails
or takes over three seconds, the builder logs `Figurine icon fallback` and keeps the blank figure.
Invalid GLB containers and external resources still fail input validation.

## Output

Each build gets a new package, `org.agentos.localapp.figurine.f` followed by 32 lowercase
hexadecimal digits. The builder packages the GLB, reference and viewer into an unsigned, aligned
APK and keeps it as `/data/local/agentos/light-app-lab/figurine/<package>.apk`, with the building
thread (`CODEX_THREAD_ID`) beside it as `<package>.owner` for the installer. It does not install
or open anything, so the user can keep using the current app.

On success, stdout contains one line `taku-figurine-app:<package>`. The Agent ends its reply with
it, and the chat shows the figurine card with the app's name, icon and **View**. Validation and
packaging failures exit nonzero with diagnostics on stderr and leave no package behind.

After printing the receipt, the builder asks the Assistant in the background
(`content://org.agentos.assistant.agent-gateway` method `nativeFigurineReady`, for at most 20
seconds) to remind the user on the island with **View** and **Dismiss**. The reminder is best
effort: the receipt never waits on it, and without `content` or `timeout` there is no reminder.
Dismiss only closes the reminder.

The first time the Assistant sees the package (the reminder or the chat card's first read), it
moves the APK and owner into its own storage, which no Agent worker can write, and records the
APK's SHA-256. Both Views reach the same Assistant path, one at a time per figurine: an installed
app opens; otherwise the kept APK, checked against that digest and the receipt's package, goes
to the system local app installer for exactly that package, the user confirms its approval card,
and the app opens once installed. The kept APK is removed once the app is installed. After a
declined or failed install it stays for another View for a day; a staged package nobody claimed
within a day is removed by the next build.

## Viewer

The app is a WebView over an offline Three.js page served from its own assets: 360° orbit,
quarter turns to set the front, a ceramic base that can be removed, height from 60 to 150 mm,
three finishes, print estimates, a simulated print and binary STL export to `Download/Taku3D`.
Three.js r180 modules are vendored under `template/vendor/three` and ship with
[their license](../licenses/three.txt). The font is the menu template's Hanken Grotesk.

## Host tests

From the repository root, `node --test tests/figurine-app-build.test.mjs` checks the builder's
arguments, package naming, icon choice, owner record and reminder. With Gradle 9.4.1, JDK 21 and Android SDK 36,
the input validator and AAPT2 link run with:

```sh
gradle -p tests/figurine-app-host --project-cache-dir "$PWD/out/figurine-app-gradle" testDebugUnitTest
```

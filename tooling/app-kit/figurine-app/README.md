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

The island's ready card is the only way to the app, so preflight also asks the Assistant
(`nativeFigurineDelivery`) whether the island can show it. If not, it exits 78 with
`APP_KIT_STATUS=delivery_unavailable` and, for a switch the user can turn on,
`FIGURINE_DELIVERY_OFF=notifications` (Assistant notifications) or `FIGURINE_DELIVERY_OFF=island`.

## Input

- `--title` names the launcher icon and the viewer: 1 to 40 visible characters.
- `--model` is a self-contained glTF 2 binary of at most 56 MiB: one embedded buffer, embedded
  textures, at least one mesh and no required extensions. The local app installer accepts APKs
  up to 64 MiB, and the viewer and reference use the rest.
- `--reference` is optional: the picture the figurine was made from, up to 24 MiB and 40
  megapixels. The builder re-encodes it for the viewer's compare card and draws it as the
  adaptive icon's foreground over a solid backdrop. Without it the app uses the template's
  fixed foreground. Both the backdrop and the fixed foreground are placeholders until the icon
  design is final.

## Output

Each build gets a new package, `org.agentos.localapp.figurine.f` followed by 32 lowercase
hexadecimal digits. The builder packages the GLB, reference and viewer into an unsigned, aligned
APK and keeps it as `/data/local/agentos/light-app-lab/figurine/<package>.apk`. It does not
install or open anything, so the user can keep using the current app.

The builder then hands the package to the Assistant through
`content://org.agentos.assistant.agent-gateway` method `nativeFigurineReady`. The Assistant
shows a ready card on the island with **View** and **Dismiss**. View submits the APK to the
system local app installer, whose approval card the user confirms, and opens the app once it is
installed. Dismiss deletes the APK. A package left alone for a day is removed by the next build.

The offer succeeds only once SystemUI holds the card as an active island activity; a plain
notification is withdrawn. On success, stdout contains one line `taku-figurine-app:<package>`.
Validation and packaging failures exit nonzero with diagnostics on stderr and leave no package
behind. When the island cannot show the card, stdout has `taku-figurine-app-held:<package>`, the
APK stays, and the exit code is 78 with `FIGURINE_DELIVERY_OFF` on stderr for a switched-off
setting, or 1 otherwise. Offer the kept package again, without building, with:

```sh
sh "$kit/figurine-app/build.sh" --offer <package>
```

## Viewer

The app is a WebView over an offline Three.js page served from its own assets: 360° orbit,
quarter turns to set the front, a ceramic base that can be removed, height from 60 to 150 mm,
three finishes, print estimates, a simulated print and binary STL export to `Download/Taku3D`.
Three.js r180 modules are vendored under `template/vendor/three` and ship with
[their license](../licenses/three.txt). The font is the menu template's Hanken Grotesk.

## Host tests

From the repository root, `node --test tests/figurine-app-build.test.mjs` checks the builder's
arguments, package naming, icon choice and offer. With Gradle 9.4.1, JDK 17+ and Android SDK 36,
the input validator and AAPT2 link run with:

```sh
gradle -p tests/figurine-app-host --project-cache-dir "$PWD/out/figurine-app-gradle" testDebugUnitTest
```

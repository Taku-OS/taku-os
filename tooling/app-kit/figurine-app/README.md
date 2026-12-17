# Fixed-template Figurine App

Each generated 3D figurine becomes its own small app. The development ROM installs this
template under `/system_ext/etc/taku/app-kit`. Run the builder from an owner-user system Agent
after the figurine's GLB has been downloaded.

```sh
kit=/system_ext/etc/taku/app-kit
sh "$kit/figurine-app/build.sh" --check-env
sh "$kit/figurine-app/build.sh" --title 'Nailong' --model '/data/local/agentos/work/3d/<task>/base_basic_pbr.glb' \
  --reference '/data/local/agentos/work/3d/input/<crop>.jpg'
```

Preflight and its exit codes match the [menu builder](../menu-app/README.md): 0 prints
`APP_KIT_STATUS=ready`, 69 reports missing or invalid build files, 78 an unavailable installer,
77 denied execution, 70 a native tool failure and 75 a lock conflict. Exit 2 indicates invalid
arguments. Execution requires Android API 36+.

## Input

- `--title` names the launcher icon and the viewer: 1 to 40 visible characters.
- `--model` is a self-contained glTF 2 binary of at most 56 MiB: one embedded buffer, embedded
  textures and no required extensions. The local app installer accepts APKs up to 64 MiB, and the
  viewer and reference use the rest. Its default scene must show a mesh, its nodes must form a tree
  that draws each mesh once, and every primitive must be a triangle surface with a float VEC3
  `POSITION`. This is stricter than glTF on purpose: the viewer only shows triangle surfaces, and a
  mesh drawn by several nodes would multiply what it draws. Every accessor the scenes use needs
  bytes of its own in the buffer (no sparse or view-less accessors), aligned and inside its buffer
  view; together they may decode to at most 56 MiB, so views that alias the same bytes cannot make
  the viewer hold more than the file. Each texture must be an image Android can read of at most
  4096×4096 pixels; only its header is read to check.
- `--reference` is optional: the picture the figurine was made from, up to 24 MiB and 40
  megapixels. The builder re-encodes it for the compare card in the viewer.

The launcher icon is the template's layered blank figure on its saucer. Themed icons use the
shared monochrome layer.

## Output

Each build gets a new package, `org.agentos.localapp.figurine.f` followed by 32 lowercase
hexadecimal digits. The builder packages the GLB, reference and viewer into an unsigned, aligned
APK and keeps it as `/data/local/agentos/light-app-lab/figurine/<package>.apk`. It does not install
or open anything, so the user can keep using the current app. A package nobody installed within a
day is removed by the next build.

On success, stdout contains one line `taku-figurine-app:<package>`. Validation and packaging
failures exit nonzero with diagnostics on stderr and leave no package behind.

## Viewer

The app is a WebView over an offline Three.js page served from its own assets: 360° orbit,
quarter turns to set the front, a ceramic base that can be removed, height from 60 to 150 mm,
three finishes, print estimates, a simulated print and binary STL export to `Download/Taku3D`.
Three.js r180 modules are vendored under `template/vendor/three` and ship with
[their license](../licenses/three.txt). The font is the menu template's Hanken Grotesk.

## Host tests

From the repository root, `node --test tests/figurine-app-build.test.mjs` checks the builder's
arguments, package naming and packaged files. With Gradle 9.4.1, JDK 21 and Android SDK 36,
the input validator and AAPT2 link run with:

```sh
gradle -p tests/figurine-app-host --project-cache-dir "$PWD/out/figurine-app-gradle" testDebugUnitTest
```

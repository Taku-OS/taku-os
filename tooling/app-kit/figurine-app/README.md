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
- `--model` is a self-contained glTF 2 binary of at most 56 MiB: one embedded buffer and embedded
  textures. The local app installer accepts APKs up to 64 MiB, and the viewer and reference use the
  rest. Only the form Hyper3D produces and the viewer shows is accepted, stricter than glTF on
  purpose; anything else is refused:
  - no extensions: no `extensionsUsed`, `extensionsRequired` or `extensions` on any object;
  - no `animations`, `skins`, morph `targets`, `sparse` or `normalized` accessors;
  - every count, offset, length, index and enumerated value a JSON integer, never a numeric string
    or a fraction;
  - one scene, whose nodes form a tree that reaches a mesh, with no `matrix`, `translation`,
    `rotation` or `scale` on any node;
  - every primitive a list of whole triangles (mode 4) over a float VEC3 `POSITION`: at least 3
    indices, or vertices without indices, in a multiple of 3, every index below the vertex count;
  - the shown vertices finite, spanning a box with size on every axis;
  - every accessor and image names a buffer view of its own, inside the buffer and without
    `byteStride`. Each accessor's and view's offset is a multiple of the component size, and the
    accessor's count times its element size fits its view. GLTFLoader copies each named view whole,
    so together they may hold at most 56 MiB;
  - every texture an image Android can read of at most 4096×4096 pixels, and all of them together
    at most 16 megapixels, the 64 MiB of RGBA one 4096×4096 texture decodes to. Hyper3D's three
    2048×2048 maps take 12.6 megapixels. Only each texture's header is read.
- `--reference` is optional: the picture the figurine was made from, up to 24 MiB and 40
  megapixels. The builder re-encodes it for the compare card in the viewer.

The launcher icon is the template's layered saucer with the figurine on it. The validator renders
the figure offline from the packaged GLB at its initial orientation, leaving out a print base node
or mesh named like `DishBase`. Rendering reads at most 600,000 vertices, 3,000,000 indices,
1,024 primitives and 4 megapixels of textures, each texture scaled to at most 1024 pixels on its
longer edge. If a validated model has no normals, a transparent material or more than that, or if
rendering fails or takes over five seconds, the builder logs `Figurine icon fallback` on stderr and
keeps the template's blank figure; the build goes on either way. Themed icons use the shared
monochrome layer.

## Output

Each build gets a new package, `org.agentos.localapp.figurine.f` followed by 32 lowercase
hexadecimal digits. The builder packages the GLB, reference and viewer into an unsigned, aligned
APK and keeps it as `/data/local/agentos/light-app-lab/figurine/<package>.apk`. It does not install
or open anything, so the user can keep using the current app. The next build removes a staged APK
over a day old whose package `pm list packages` does not list; an installed figurine keeps its
staged copy, and while the installed packages cannot be read no staged APK is removed.

On success, stdout contains one line `taku-figurine-app:<package>`. Validation and packaging
failures exit nonzero with diagnostics on stderr and leave no package behind.

## Viewer

The app is a WebView over an offline Three.js page served from its own assets: 360° orbit,
quarter turns to set the front, a ceramic base that can be removed, height from 60 to 150 mm,
three finishes, print estimates, a simulated print and binary STL export to `Download/Taku3D`.
The settings live in the app, not the page, and the Agent reads and changes the same copy and
exports through the same pipeline at `content://<package>.agent`; see the
[preinstalled guide](../../../system/assistant/assets/skills/taku-app-development/references/figurine.md).
Three.js r180 modules are vendored under `template/vendor/three` and ship with
[their license](../licenses/three.txt). The font is the menu template's Hanken Grotesk.

## Host tests

From the repository root, `node --test tests/figurine-app-build.test.mjs` checks the builder's
arguments, package naming and packaged files. With Gradle 9.4.1, JDK 21 and Android SDK 36,
the input validator and AAPT2 link run with:

```sh
gradle -p tests/figurine-app-host --project-cache-dir "$PWD/out/figurine-app-gradle" testDebugUnitTest
```

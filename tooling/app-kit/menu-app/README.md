# Fixed-template Menu App

The development ROM installs the manifest, Java sources, web template and build
scripts under `/system_ext/etc/taku/app-kit`. Run the menu builder from an
Android shell with permission to read the input and install for the active user.

For a lightweight ordering experience, prefer an available Web or Mini-App shell.
The fixed native template serves requests for a separately installed APK or
its Android launch action. Builds write temporary projects under `light-app-lab/generated/`.

```sh
kit=/system_ext/etc/taku/app-kit
sh "$kit/install-toolchain.sh" --install
sh "$kit/menu-app/build.sh" --check-env && sh "$kit/menu-app/build.sh" /path/to/menu.json
```

Preflight checks the ROM template, compiler files, native executables, library directory
and then the device's signing identity. It returns 0 with `APP_KIT_STATUS=files_present`
when these paths are present. Exit 69 identifies missing build files. Exit 78 identifies
missing signing files. Both stop before creating a project. Exit 2 indicates invalid
arguments or a relative override. See the [native toolchain instructions](../README.md#install-the-compiler-on-demand)
for offline prewarming, overrides and legacy paths. Execution requires Android API 36+.

On a successful build, stdout contains one line of the form
`taku-menu-app:org.agentos.generated.menu.m` followed by 32 lowercase hexadecimal
digits. The script checks that the package is installed and exposes the Chat
launch action before emitting this receipt. The app stays closed. Validation
and build failures exit nonzero and send diagnostics to stderr.

Build diagnostics include elapsed milliseconds for preparing the validator,
preparing assets, packaging and installing, and verifying installation. Asset
preparation reports post verification and dish artwork generation separately.
Build timing starts after the toolchain preflight. The Agent's search and reply
happen outside this interval.

## Input

The top-level JSON object contains `venue`, `currency` and `dishes`.

- Venue provides string fields `name`, `address` and `placeId`. Use an empty
  string for an unknown field. The launcher label uses the venue name when available.
- Currency uses a three-letter ISO 4217 code. Each dish has a unique string
  `id`, a nonempty `name`, a nonnegative integer `priceMinor` in that currency's
  minor units, and an `ingredients` array of strings. Each of `kcal`, `carbs`,
  `fat` and `protein` can be a nonnegative number or null.
- A dish may include an `image` and any recommendations. For images, pass
  `images/<filename>.jpg`, `.jpeg`, `.png`, or `.webp` relative to the JSON
  file. Filenames accept letters, numbers, underscores and hyphens. The builder
  decodes and re-encodes supplied images before packaging. When `image` is
  omitted or empty, the builder uses the phone's local image gateway to generate
  a transparent illustration from the dish name and ingredients. It generates
  up to four illustrations concurrently and waits up to 120 seconds for the
  batch. Failed or timed-out illustrations leave the dish using its placeholder
  and log a diagnostic to stderr. The Chat cover uses the first supplied dish
  image, or the first successfully illustrated dish in menu order.
- Each recommendation provides `url`, `platform`, `author`, `title`,
  `restaurantPlaceId`, `dishId` and `verified: true`, with optional `thumbnail`,
  `type` and `excerpt`. Verify the post, venue and dish before adding a
  recommendation. The builder checks the identifiers and the HTTPS path to the
  original post. The generated app shows only posts that its corresponding
  Android social app can handle. For a verified YouTube post without a local
  thumbnail, the builder can package the cover from the video's YouTube ID.
  Up to eight distinct covers share a two-second fetch budget. An unavailable
  cover leaves the original post link in the app.

Every build packages the same local HTML, CSS and JavaScript with the validated
menu data and selected images. Each package gets its own local order and meal
history.

## Host tests

From the repository root, run the builder preflight tests with
`node --test tests/menu-app-build.test.mjs`. With Gradle 9.4.1, JDK 17+ and
Android SDK 36, run the recommendation and cover tests using this command.

```sh
gradle -p tests/menu-app-host --project-cache-dir "$PWD/out/menu-app-gradle" testDebugUnitTest
```

The host suite supplies YouTube responses, runs the menu validator and checks
the menu data and local JPEG inside an AAPT2-linked resource APK.

# Pixel 9 development-host compatibility target

For SystemUI v2, pair Pixel observer 41 with Proactivity 11. The settings page registers with `subscribe=false`. The active observer owns callbacks. The host sends the standard choice and the observer posts its own ongoing progress without a lease. Reapprove the update and check notification permissions for both apps.

This target also supports Proactivity 8, the standard explicit-choice protocol on Proactivity 9, and the legacy island restoration build. Presentation leases and
existing permission checks still apply to the flows that use them.

`generate.py` derives the two instrumented wire clients from current source. Every
replacement must match exactly once; unknown source fails before compilation.
Only fixed diagnostic stage names are logged. No key, image, prompt or room text
is included. Native/current-platform builds continue using `../build.sh`.

```sh
bash system/shopping-observer/pixel-compat/test-host.sh
bash system/shopping-observer/pixel-compat/build.sh
```

The offline bridge checks compile the actual progress host and legacy receipt adapter.
They cover one-use received leases, stale/disabled controls, fixed diagnostic fields,
and preservation of the modern explicit-choice authorization boundary. The test-only
JSON dependency is pinned by SHA-256 and placed in the check's temporary directory.
Set `TAKU_TEST_JSON_JAR` to a verified local copy for offline runs. These checks do not bind a
device service, read a credential, capture an image, or start a model.

The output is `out/shopping-observer-pixel-compat/TakuShoppingObserver.apk`.
The default is the public AOSP development platform signer. Updating an existing
development installation requires its original signer; supply an existing
`TAKU_OBSERVER_KEYSTORE`, `TAKU_OBSERVER_KEY_ALIAS`, `TAKU_OBSERVER_STORE_PASS`
and optionally `TAKU_OBSERVER_KEY_PASS`. No signing key belongs in the delivery.

The current build recognizes the legacy, 47.9.3, 48.0.4 and 48.2.4 TikTok LIVE layouts.
The newer pinned card can expose its bounds without an accessible product title.
In that case reminders use the existing opted-in image recognition path.

With Proactivity version code 8 and Surfaces version code 4, the observer
registers the standard View hint supported by both components. Viewing it opens
the observer's existing explicit Try on confirmation. The recorded Proactivity
8 and Surfaces 15 combination uses the legacy action-based prompt. Proactivity
9 uses the expanded standard Try on choice with Surfaces 4 and returns an
explicit acceptance receipt. The observer uses its notification progress path
when the receipt has no presentation lease.

Proactivity 10 with the exact `0.5.1-legacy-island-restore` version name uses
the legacy island action and preserves the verified presentation lease. This
combination requires the restored Surfaces and island host components.
Full-ROM acceptance requires a separate run. See the observer
[test instructions](../TESTING.md) and [historical PR #36](https://github.com/Taku-OS/taku-os/pull/36)
for the recorded development-host configuration.

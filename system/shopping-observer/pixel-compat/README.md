# Pixel development target

This target uses the same `ReminderConnection`, event-bus grant, Island v2 invitation and notification progress as the ROM app. It requires a matching mainline Assistant, Taku Agent and SystemUI v2. Old Proactivity 8–11 hosts and their presentation-lease adapters are no longer supported. Existing legacy approvals do not transfer: grant LIVE try-on explicitly at `taku-agent://proactive-events?source=live_tryon`.

`generate.py` changes only manifest version metadata. Both variants compile the same observer, capture, admission and reference security boundaries. The host checks verify those boundaries and reject legacy client dependencies or authorization overlays.

```sh
bash system/shopping-observer/pixel-compat/test-host.sh
bash system/shopping-observer/pixel-compat/build.sh
```

The output is `out/shopping-observer-pixel-compat/TakuShoppingObserver.apk`. The default is the public AOSP development platform signer. Updating an installation requires its original signer; supply `TAKU_OBSERVER_KEYSTORE`, `TAKU_OBSERVER_KEY_ALIAS`, `TAKU_OBSERVER_STORE_PASS` and optionally `TAKU_OBSERVER_KEY_PASS`. The installed observer must share the Assistant/platform signer for the event-source provider to accept it. No signing key belongs in the delivery.

The TikTok recognition and separate image-recognition consent remain shared with the main build. See the [test instructions](../TESTING.md). Pixel and full-ROM device acceptance must run separately.

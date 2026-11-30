# Release signing

Preview ROMs and OTAs are `userdebug` builds signed with the public AOSP development keys (`test-keys`). On those builds, any APK signed with the same public keys counts as a platform component. It can pass every "platform-signed" check, hold signature permissions, and install as an update over Taku system apps such as the assistant, which runs as the system user. The App Permission Center can't protect a user's keys and secrets against an app built that way.

Releases are therefore signed with private Taku keys. This page covers creating those keys, signing a build, and publishing it. The keys themselves are never committed, never placed in CI logs and never handled by an agent.

## 1. Create the keys (once)

On a trusted machine, outside this repository:

```sh
python3 scripts/make-release-keys.py /secure/taku-release-keys \
  --target-files /path/to/lineage_tokay-target_files.zip
```

Passing a recent build's target-files makes the key set match exactly what that build needs:
- every APK key named in `META/apkcerts.txt`
- a payload key and a container key for every APEX in `META/apexkeys.txt`
- the AVB key

Without `--target-files`, the script creates the standard AOSP set (`releasekey`, `platform`, `shared`, `media`, `networkstack`, `sdk_sandbox`, `bluetooth`, `nfc`) and the AVB key.

The script refuses to write inside the repository or into a non-empty directory. Private keys are written unencrypted with mode 0600 in a 0700 directory, which is what the AOSP signing tools read. Keep them like this:
- On encrypted, access-controlled storage, or imported into an HSM.
- With an offline backup. Losing the keys means installed devices can never receive another update.
- Only the people who sign releases have access. Leaking them is equivalent to shipping test keys.

`public-certificates.json` lists the public certificate SHA-256s and is safe to publish.

## 2. Sign a build

After `m target-files-package bacon`, build the host tools once (`m otatools apksigner`). Then run the signing step in the builder container, with the keys mounted read-only:

```sh
docker run --rm --network=none \
  --mount type=volume,source=taku-pixel9-lineage23-source,target=/src \
  --mount type=bind,source="$PWD",target=/taku,readonly \
  --mount type=bind,source=/secure/taku-release-keys,target=/keys,readonly \
  --mount type=bind,source="$PWD/out/release-signed",target=/signed \
  "$TAKU_BUILDER_IMAGE" \
  python3 /taku/image/sign-release.py \
    --target-files /src/out/target/product/tokay/obj/PACKAGING/target_files_intermediates/lineage_tokay-target_files.zip \
    --keys /keys --source-root /src --output /signed
```

Add `--check` first to confirm the key directory covers the build without signing anything.

`image/sign-release.py` takes these steps:

1. It refuses key directories inside the repository, the source tree or the output directory. It also refuses directories or private keys readable by group or others, and any certificate equal to the source tree's public development key.
2. It checks key coverage against the build's own signing metadata. An app signed with an in-tree key outside the default key directory stops the run until a release mapping is added.
3. It re-signs TakuAgent with the release platform key. The build imports TakuAgent presigned with the development platform key, and its trust (`AGENT_CLIENT`, the Permission Center, the gateway) is a signature match with the platform. AOSP leaves presigned APKs alone unless told otherwise.
4. It runs `sign_target_files_apks -o -d /keys` with the APEX and AVB keys, then `ota_from_target_files -k /keys/releasekey` and `img_from_target_files`.
5. It verifies the result:
   - the system reports `release-keys`
   - no APK is signed with any development certificate
   - `framework-res` and TakuAgent carry the release platform certificate
   - the system trusts only the release key for OTAs
   - the OTA is signed with it and reports `release-keys`
6. It writes `release-signing.json`, which holds public certificate digests and file hashes only.

Outputs: `signed-target_files.zip`, `signed-full-ota.zip` and `signed-img.zip`. Upload `signed-full-ota.zip` in place of the unsigned full OTA.

## 3. Publish

`scripts/publish-rom-release.py` reads the OTA's `post-build` fingerprint and refuses anything not signed with `release-keys`. A development preview can still be published deliberately:
- on the command line, with `--allow-test-keys`
- in the `taku-cloud-control` workflow, with the `allow_test_keys` input

The release manifest then records `"signingKeys": "test-keys"`, and the notes carry a warning.

## 4. Moving devices from test keys to release keys

Changing the platform key changes the signature of every system app. Android refuses such updates over existing data, and `scripts/ota_release.py` already refuses OTA plans whose AVB or signing configuration changed. Devices on a test-key build therefore move to the first release-key build by flashing the full image and recovery stack, with a data wipe. Say so in that release's notes. Later release-key builds update normally over the air.

The bootloader can stay unlocked. Relock only after installing the AVB key as the custom root of trust, otherwise the phone won't boot:

```sh
avbtool extract_public_key --key /secure/taku-release-keys/avb.pem --output avb_pkmd.bin
fastboot flash avb_custom_key avb_pkmd.bin
```

## Scope

- Developer and emulator builds, including each component's own `build.sh` and the test fixtures, stay on the development keys.
- `scripts/pixel9-image.py` does not run the signing step yet. Wiring it into the cloud builder is the next step, and the publish guard keeps unsigned builds from being released by default in the meantime.

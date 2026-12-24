# Upgrade from a separate Notebook installation

Fresh images install one application, Taku Memory. The collection library keeps its original provider authority. An existing Notebook installation owns that authority until it is updated. Never uninstall the original application to resolve the conflict. Doing so can remove the saved catalog and images.

For an existing split installation, update the old package first with the matching platform-signed transfer APK. This temporary component has no launcher or background jobs. It exposes only the read-only collection transfer to signed Taku Memory and records completion. It keeps the original data intact. Build both APKs with the same signing identity as the installed packages. The following commands use the project's development identity on a disposable AVD. Use a transfer version higher than the installed Notebook version.

```sh
: "${ANDROID_SERIAL:?Select the isolated emulator}"
bash system/notebook/transfer/build.sh
bash system/memory/build.sh
adb -s "$ANDROID_SERIAL" install -r system/notebook/out/transfer/TakuNotebookTransfer.apk
adb -s "$ANDROID_SERIAL" install -r system/memory/out/TakuMemory.apk
adb -s "$ANDROID_SERIAL" shell content call --uri content://org.agentos.notebook --method list
```

Use `bash system/notebook/build.sh --legacy-fixture` only when preparing the old app on an isolated emulator. Both normal build commands produce the merged Memory APK. For custom signing, use absolute paths in `TAKU_NOTEBOOK_SIGNING_DIR` for the transfer and `TAKU_MEMORY_SIGNING_DIR` for the new application.

The first catalog read copies the database, its journal if present, images and legacy metadata into a staging directory. An interrupted stream leaves the original intact. The next read retries the transfer. The receiver installs the completed directory atomically and acknowledges only after opening the catalog. It never overwrites an existing collection. `NOTEBOOK_TARGET_ALREADY_EXISTS` requires reconciling the two libraries before proceeding.

Update the Assistant and Task Broker alongside Memory for the new tools and Notebook AI routing. Re-enable screenshot accessibility and location reminders as needed. Notification grants, cached locations, old jobs and per-app preferences are not copied. On deployed devices complete the transition for every user before retiring the old package from the system image. A clean single-APK image is not a migration for an existing device.

## Device checks

After installing the merged APK on a disposable AVD, run the following from the repository root. Use an isolated library without other shared hotel preferences. The first script exercises both providers, the bundled on-device retrieval model, linked-note corrections and revocation of a synthetic private entry. It leaves that private entry in the local editor. The second uses the built production Broker in a temporary process. It creates, retrieves and deletes synthetic items without contacting an online model or a chat account.

```bash
python3 system/memory/tests/test-personal-library.py --serial "$ANDROID_SERIAL"
bash system/memory/tests/personal-library/run.sh "$ANDROID_SERIAL"
```

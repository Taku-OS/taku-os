# Upgrade from a separate Notebook installation

The system image keeps the platform-signed `TakuNotebook` package as a transfer provider without a launcher. Taku Memory owns the original collection authority. Android preserves each user's old storage, including profiles that stay locked throughout the OTA. Each user migrates separately once Memory runs after unlock. Keep the bridge installed until every user has successfully migrated. Never uninstall the old package to resolve an authority conflict.

For a standalone upgrade, install the signed bridge first for all users. Both Memory and Notebook push aliases check for a usable transfer package before replacing Memory. A disabled or old package blocks the push. Use a bridge version at least 55 and higher than the installed Notebook. On a disposable AVD with the project development identity, run

```sh
: "${ANDROID_SERIAL:?Select the isolated emulator}"
bash system/notebook/transfer/build.sh
bash system/memory/build.sh
adb -s "$ANDROID_SERIAL" install -r system/notebook/out/transfer/TakuNotebookTransfer.apk
adb -s "$ANDROID_SERIAL" install -r system/memory/out/TakuMemory.apk
adb -s "$ANDROID_SERIAL" shell content call --uri content://org.agentos.notebook --method transferStatus
```

Use `bash system/notebook/build.sh --legacy-fixture` only when preparing the old app on an isolated emulator. It builds the team's last release with the plain version 8 library from a fixed commit, so that commit has to be in the local history. Both normal build commands produce the merged Memory APK. For custom signing, use absolute paths in `TAKU_NOTEBOOK_SIGNING_DIR` for the transfer and `TAKU_MEMORY_SIGNING_DIR` for the new application.

The importer waits for the first unlock, because the imported library is encrypted, and runs on one background worker. Reads while copying return `NOTEBOOK_TRANSFER_PENDING`. A restart resumes unfinished files from the immutable source. Before issuing a receipt, the importer opens and upgrades the staged SQLite database, checks the existence, byte count and SHA-256 digest of each referenced image, installs the directory atomically and opens it at the final path. Missing journals are optional. The staged library is encrypted and compared with the source before it is installed.

There are two receipts. `complete` says that the copy is installed and removes nothing. After that Memory opens the encrypted library it will actually use and reads back every image in it, entries still in their undo period included, comparing size and SHA-256. Only then it sends `sealed`, and the old package deletes this user's plain library. If anything cannot be read back, or the phone is locked, the old library stays and the next start checks again. Users who moved with an older version take the same second step. Other users' files are not touched. A crash after the rename can rebuild only the unacknowledged, never-writable copy. An unrelated existing target returns `NOTEBOOK_TARGET_ALREADY_EXISTS` and requires manual reconciliation.

Check `transferStatus` for `pending`, `failed` or `complete`. On `NOTEBOOK_ORIGINAL_INCOMPLETE`, restore the missing, truncated or damaged original in the old library before choosing Retry transfer in Saved or calling `content call --uri content://org.agentos.notebook --method retryTransfer`. The old package keeps the source until the `sealed` receipt. Its `status` reports `protocol`, `done`, `sealed` and `plainCopy`. Verify the entries with `--method list` after completion for each user.

Update the Assistant and Task Broker alongside Memory for the new tools and Notebook AI routing. Re-enable screenshot accessibility and location reminders as needed. Notification grants, cached locations, old jobs and per-app preferences are not copied. On deployed devices complete the transition for every user before retiring the old package from the system image.

## Device checks

Run `python3 system/notebook/transfer/test-upgrade.py` with `ANDROID_SERIAL` set to a fresh rooted AVD after building the legacy fixture, bridge and Memory APKs. The test installs the separate Notebook, mixes a note with an image, exercises missing, truncated and same-size corrupted originals, pauses the source during concurrent calls and restarts with a broken pending database. It checks that the fixture starts as version 8 and that afterwards the old library and every plain image are gone, the stored image differs from the original and the one read through the provider equals it. The stopped secondary user is covered separately in `tests/push-l3-apk.test.py`.

After installing the merged APK on a disposable AVD, run the following from the repository root. Use an isolated library without other shared hotel preferences. The first script exercises both providers, the bundled on-device retrieval model, linked-note corrections and revocation of a synthetic private entry. It leaves that private entry in the local editor. The second uses the built production Broker in a temporary process. It creates, retrieves and deletes synthetic items without contacting an online model or a chat account.


```bash
python3 system/memory/tests/test-personal-library.py --serial "$ANDROID_SERIAL"
bash system/memory/tests/personal-library/run.sh "$ANDROID_SERIAL"
# With the matching development Memory APK installed and its classes still in out/
bash system/memory/tests/personal-library/test-pages.sh "$ANDROID_SERIAL"
```

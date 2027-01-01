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

The importer waits for the first unlock, because the imported library is encrypted, and runs on one background worker. Reads while copying return `NOTEBOOK_TRANSFER_PENDING`. Before it copies anything, the importer checks that this phone can issue or unwrap the hardware-backed library key; otherwise the state is `failed` with `LIBRARY_HARDWARE_KEY_REQUIRED` and nothing is copied. The copy in `no_backup/notebook-transfer` is plain text until it is encrypted, so any failure or lock deletes it and the move starts over from the immutable source. Only a killed process can leave it; the next start resumes its unfinished files or deletes it. If the bridge can no longer be asked whether the source is whole, a leftover copy is kept, because it may be the only one. Before issuing a receipt, the importer opens and upgrades the staged SQLite database, checks the existence, byte count and SHA-256 digest of each referenced image, installs the directory atomically and opens it at the final path. Missing journals are optional. The staged library is encrypted and compared with the source before it is installed.

There are two receipts. `complete` says that the copy is installed. It removes only the places and arrival times the old app had derived in plain text, which Memory computes again. The old library stays. Memory then reads the bridge's `/manifest`: the ID and image digest of every old entry and the ID of every old list, or an error if any of it cannot be read. It unwraps the library key from disk again, opens every encrypted column of every entry and list, and checks every image by size and SHA-256, entries still in their undo period included. Every item in the manifest must be in the library, or in its record of deletions made there. Only then it sends `sealed` with the SHA-256 of that manifest. The bridge computes the manifest again and deletes this user's plain library only if the digest matches.

If the check fails, the old library stays and `transferStatus` gives the reason in `oldCopy`. A locked phone or a change during the check only postpones it to the next unlock. Anything else is checked again at the next start. Users who deleted items before the record of deletions existed keep the old library, with `NOTEBOOK_ENTRY_NOT_TRANSFERRED` as the reason. The bridge finishes an interrupted deletion on its next call. Other users' files are not touched.

If the installed library has disappeared before the second receipt, or its `catalog.db` is empty, not a database or has no version, the move starts over from the old one. Images left without a catalog are set aside in `notebook-without-catalog-<time>`. Once the old library is gone too, the state is `failed` with `NOTEBOOK_LIBRARY_MISSING` or `NOTEBOOK_LIBRARY_DAMAGED`; an empty library is never started in its place. A crash after the rename can rebuild only the unacknowledged, never-writable copy. An unrelated existing target returns `NOTEBOOK_TARGET_ALREADY_EXISTS` and requires manual reconciliation.

Check `transferStatus` for `pending`, `failed` or `complete`. On `NOTEBOOK_ORIGINAL_INCOMPLETE`, restore the missing, truncated or damaged original in the old library before choosing Retry transfer in Saved or calling `content call --uri content://org.agentos.notebook --method retryTransfer`. The old package keeps the source until the `sealed` receipt. Its `status` reports `protocol` (4), `done`, `sealed` and `plainCopy`. Verify the entries with `--method list` after completion for each user.

Update the Assistant and Task Broker alongside Memory for the new tools and Notebook AI routing. Re-enable screenshot accessibility and location reminders as needed. Notification grants, cached locations, old jobs and per-app preferences are not copied. On deployed devices complete the transition for every user before retiring the old package from the system image.

## Device checks

Run `python3 system/notebook/transfer/test-upgrade.py` with `ANDROID_SERIAL` set to a fresh rooted AVD after building the legacy fixture, bridge and Memory APKs. The test installs the separate Notebook, mixes a note with an image, exercises missing, truncated and same-size corrupted originals, pauses the source during concurrent calls and restarts with a broken pending database. It checks that the fixture starts as version 8 and that afterwards the old library, its derived plain text and every plain image are gone, the stored image differs from the original and the one read through the provider equals it. The stopped secondary user is covered separately in `tests/push-l3-apk.test.py`.

After installing the merged APK on a disposable AVD, run the following from the repository root. Use an isolated library without other shared hotel preferences. The first script exercises both providers, the bundled on-device retrieval model, linked-note corrections and revocation of a synthetic private entry. It leaves that private entry in the local editor. The second uses the built production Broker in a temporary process. It creates, retrieves and deletes synthetic items without contacting an online model or a chat account.


```bash
python3 system/memory/tests/test-personal-library.py --serial "$ANDROID_SERIAL"
bash system/memory/tests/personal-library/run.sh "$ANDROID_SERIAL"
# With the matching development Memory APK installed and its classes still in out/
bash system/memory/tests/personal-library/test-pages.sh "$ANDROID_SERIAL"
```

# Taku Notebook

[中文](README.md)

Notebook stores user-saved screenshots, verified source links, and notes in one on-device collection. Users can organize items in the app, and the Taku Agent can search saved items and open the original post through the same store.

## Usage

On first install, both **Screenshot actions** and **Remind me on arrival** are off by default in Notebook settings and can be enabled independently.

1. In Notebook settings, enable **Screenshot actions**, photo access, and the **Taku Notebook screenshots** accessibility service.
2. In a supported social app (X, Instagram, YouTube, TikTok, Facebook, Discord, or Xiaohongshu), press Power + Volume Down. **Reading image** appears near the front camera, followed by **Save**, **Send to…**, and **Edit**. Saving completes without waiting for a model call.
3. Tap **Save** to store the original image and access **Go to Notebook**, **Change List**, and **Add note**. Filing, summarization, and source-post lookup run in the background while preserving any manual list or note edits.
4. Tap **View source** from an item detail screen to open the verified original post (X links open in the X app when installed, or fall back to the browser).

## Build and system integration

- [Android.bp](Android.bp) defines the platform-signed `system_ext` app `TakuNotebook` (`/system_ext/app/TakuNotebook`), preinstalled via [image/taku-core.mk](../../image/taku-core.mk).
- [default-permissions.xml](default-permissions.xml) grants revocable photo and notification permissions; location permissions are owned by [TakuArrival](../environment-signals/arrival/README.md).
- The interface uses [system/design-system](../design-system/README.md) directly; Notebook keeps no copy. The WebView page loads `tokens.css` and the shared fonts from the APK, and the source sheet, screenshot overlay and captured-frame preview use the shared Kotlin components. [Android.bp](Android.bp) and [build.sh](build.sh) package the same files, with license texts in `assets/licenses/`. Styles the design system does not have stay in `library.css`, each with its reason.
- `NotebookAppearance` decides the appearance: the page follows it through `data-taku-theme`, and native windows are built with the context from `NotebookAppearance.themed()`. The screenshot overlay is always dark, like the Dynamic Island.
- Build with Android SDK 36, Build Tools 36.0.0, JDK 17+, and the Kotlin compiler ([kotlin-env.sh](../../scripts/kotlin-env.sh) finds it, or set `TAKU_KOTLINC`): `bash system/notebook/build.sh`. `bash system/notebook/test-host.sh` runs the host tests. For platform-signed updates, set `TAKU_NOTEBOOK_SIGNING_DIR` and pass the base APK path.
- Source link recovery and agent tools also require current builds of `TakuAssistant` and `TaskBroker` (`bash system/assistant/build.sh`).

## Agent and ContentProvider interface

The UI and agent share the same local store. Agents use `taku_phone.notebook_recall` and `taku_phone.notebook_query` to retrieve `id`, `sourceUrl`, and `sourceResolution` (`pending`, `linked`, `not_found`, `unavailable`), and `taku_phone.notebook_open` (`destination=source` or `detail`).

System integrations call `content://org.agentos.notebook` (direct access for Agent, ADB shell, and platform-signed components; `taku.control` App Permission Center grant required for ordinary apps):

| Purpose | Methods |
| --- | --- |
| Read entries and lists | `get`, `recall`, `queryEntries`, `lists` |
| Save text/link notes | `saveNote` (title required, optional summary, sourceUrl and kind=knowledge) |
| Manage entries and lists | `editEntry`, `batchEntries`, `createList`, `updateList` |
| Open and retry source links | `open`, `openSource`, `retrySource`, `copySource` |
| Pose reference | `recall` with `purpose=pose_reference`, `openPose` |
| Arrival reminders | `placeReminderStatus`, `setPlaceRemindersEnabled`, `placeReminderIntent` |

## Short reproduction

1. Open a public X post with author and body text, take a system screenshot, and tap **Save -> Go to Notebook**.
2. Open the saved entry and verify the image, title, and list. Once **View source** appears, tap it to confirm it opens the same X post.
3. Ask the Taku Agent to look up the saved item and verify it returns the same record and verified source URL.
4. Enable arrival reminders and save a post mentioning a specific place. Verify location resolution via `placeReminderIntent`, inject locations on an isolated emulator moving from outside the geofence to inside it, wait for the arrival notification, and verify **View post** and **Go there** (authenticating first if a secure lock screen is enabled).

For full arrival geofence radii, fallback statuses, and camera pose-reference details, see [README.md](README.md) (Chinese).

Text/link notes share the catalog and list/editor UI with screenshot entries.
They have `hasImage:false`, `imageUri:null`, `mimeType:text/plain` and a persisted
kind. Their `sourceResolution` is an empty string, and `sourceUrl` holds any
supplied link. They never run screenshot filing or fabricate pose references. The phone
`notebook_save_note` tool always requests native confirmation; provider access
continues to use the central permission policy above. See the preinstalled
[TikTok skill](../assistant/assets/skills/taku-tiktok/SKILL.md#save-a-knowledge-note)
for exact fields, limits, list defaults, commands and errors.

Run the host checks with `bash system/notebook/test-host.sh`.

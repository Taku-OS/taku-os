# Real-device cases

These are the real-device cases published so far. Each video was recorded on a Pixel 9 running Taku OS. Published cuts are edited for length; wait times are shortened and some segments play faster than real time, as marked on screen.

Background music in edited cuts comes from Pixabay under the Pixabay Content License. App names and logos shown in the videos belong to their owners.

Each section below maps the video to the code on `main`. Three of the four cases are fully on `main`; the Figma desktop bridge for the fourth case remains in review.

| Case | Video | Code on `main` |
| --- | --- | --- |
| [Group dinner](#group-dinner) | [group-dinner.mp4](media/cases/group-dinner.mp4) | Yes |
| [Save a post, get reminded nearby](#save-a-post-get-reminded-nearby) | [notebook-recall.mp4](media/cases/notebook-recall.mp4) | Yes |
| [Menu scan to ordering app](#menu-scan-to-ordering-app) | [menu-scan.mp4](media/cases/menu-scan.mp4) | Yes (merged via [#58](https://github.com/Taku-OS/taku-os/pull/58)) |
| [Saved post to Figma prototype](#saved-post-to-figma-prototype) | [figma-prototype.mp4](media/cases/figma-prototype.mp4) | Notebook & motion skill on `main` ([#82](https://github.com/Taku-OS/taku-os/pull/82)); desktop bridge in review: [#75](https://github.com/Taku-OS/taku-os/pull/75) |

## Group dinner

*One chat. Dinner sorted.*

The agent reads a WhatsApp group thread about dinner, finds restaurants, sends a poll to the group, books the winner, adds the event to the calendar, and prepares a ride. The app work runs on a background workspace while you keep using the phone.

| Step | What happens | Code |
| --- | --- | --- |
| Plan dinner | WhatsApp context -> restaurant search | [`SystemAssistantSession`](agent-module.md), [audio engine](audio-engine-spec.md) |
| Review and vote | Create a poll, choose the group, send | [`MatterStore`](../system/assistant/src/org/agentos/assistant/MatterStore.kt), [`GenUiCard`](../system/agent-app/src/components/GenUiCard.tsx) |
| Book and share | Confirm, then share to WhatsApp | `confirm_action` in [`BackgroundScreenTasks`](../system/assistant/src/org/agentos/assistant/BackgroundScreenTasks.kt) |
| Add to calendar | Save the event and a reminder | Phone tools, Android calendar provider |
| Prepare a ride | Show the fare. The ride is not booked | `confirm_action` |
| Dinner panel | Reservation, calendar, and ride preview in one panel | [`PanelRegistry`](../system/assistant/src/org/agentos/assistant/PanelRegistry.kt) |

Background workspaces are described in [background-workspaces.en.md](background-workspaces.en.md). Booking and sending run only after you confirm. Restaurant photos are missing from the result cards because the recording did not use a paid listings API.

## Save a post, get reminded nearby

*Save it once. Taku brings it back when you're there.*

Screenshot a post in X (or another supported social app) and save it to Taku Notebook. Notebook files it into a list, finds the original post, and resolves the place it mentions. When you later walk near that place, a notification offers **View post** and **Go there**.

Code: [`system/notebook`](../system/notebook/README.en.md) (`SystemScreenshots`, `NotebookStore`, `NotebookArrivals`) and [TakuArrival](../system/environment-signals/arrival/README.md). The Notebook README has a [short reproduction](../system/notebook/README.en.md#short-reproduction) covering saving, source-post matching, agent recall, and the arrival notification on an emulator with injected locations.

The agent reads the same saved items through `taku_phone.notebook_recall` and `taku_phone.notebook_query`. System integrations can use `content://org.agentos.notebook`.

## Menu scan to ordering app

*A menu is just the start.*

Take a photo of a menu with the system camera. Taku labels the dish names and prices on the photo. Hold the voice button and ask for an ordering app, and the agent writes, builds, and opens one. The app shows dish photos, nutrition estimates, and verified posts about the same dish, and keeps a meal history.

| Step | Code |
| --- | --- |
| Scan the menu | Aperture camera patch, `MenuCaptureProvider`, `MenuScan` (ML Kit OCR) — merged via [#58](https://github.com/Taku-OS/taku-os/pull/58) |
| Turn it into an app | [`taku-app-development` skill](../system/assistant/assets/skills/taku-app-development/SKILL.md), menu app kit — merged via [#58](https://github.com/Taku-OS/taku-os/pull/58) |
| Explore, order, track | Generated app (`menu.js`, `MainActivity`) |

Both the camera/menu kit and app generation are on `main`. See [`examples/capabilities/apps.generate.sh`](../examples/capabilities/apps.generate.sh).

## Saved post to Figma prototype

*Save a post you love. Turn it into a Figma prototype.*

Save a post with a motion design you like. Ask Taku for a file-upload animation. The agent recalls the saved reference from Notebook, builds the prototype in Figma on a background screen that you can watch, and sends you a link to try it.

| Step | Code |
| --- | --- |
| Save the post | [`SystemScreenshots`, `NotebookStore`](../system/notebook/README.en.md) |
| Find the saved reference | `NotebookProvider` / `NotebookStore.recall()` |
| Watch Taku build | [`VirtualDisplayHost`](../system/display/src/org/agentos/lab/VirtualDisplayHost.java), [`MirrorActivity`](../system/assistant/src/org/agentos/assistant/MirrorActivity.kt) |
| Notebook video reading & Figma motion skill | Merged via [#82](https://github.com/Taku-OS/taku-os/pull/82) (see [docs/notebook-reference.md](notebook-reference.md)) |
| Figma desktop bridge | In review (draft): [#75](https://github.com/Taku-OS/taku-os/pull/75) |

Notebook, background screens, mirroring, Notebook video reading, and the Figma motion skill are on `main`. Only the configurable Figma desktop bridge ([#75](https://github.com/Taku-OS/taku-os/pull/75)) remains in review.

## What Taku OS can do (web demo recordings)

Five additional clips come from the interactive web demo (the playground), labelled "Web demo · sample data". Each recording runs one scripted scene from start to finish:

| Scene | Recording |
| --- | --- |
| I need a change of mood | [playground-mood.mp4](media/cases/playground-mood.mp4) |
| Find a table for 4 that works for everyone | [playground-dinner.mp4](media/cases/playground-dinner.mp4) |
| Screenshot a post about Kyoto | [playground-kyoto.mp4](media/cases/playground-kyoto.mp4) |
| Make me a plant diary to track watering | [playground-plant.mp4](media/cases/playground-plant.mp4) |
| Less Instagram, more about my Kyoto trip | [playground-less.mp4](media/cases/playground-less.mp4) |

The playground is a scripted web demo with sample data, not Taku OS running in the browser. The recordings play at real speed, and the white dot marks visitor taps.

The README embeds curated real-device clips via GitHub-hosted video attachments so players load on demand. Original 1280×720 MP4s stay in `docs/media/cases/` and are linked above. The vertical Notebook recording is centered on a dark 16:9 canvas.

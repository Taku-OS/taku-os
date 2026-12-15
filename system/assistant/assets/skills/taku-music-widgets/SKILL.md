---
name: taku-music-widgets
description: Add and manage Record shelf, Glass Vinyl, and Video Window on Taku Home. Use for requests to pin Spotify or YouTube Music tracks, change music sources, or play a music video on Home.
---

# Music widgets on Taku Home

Check which widgets are already on Home. Reuse existing widgets and preserve unrelated apps and folders.

| Widget | Provider | Default size | Music sources |
| --- | --- | --- | --- |
| Record shelf | `org.taku.widgets/org.taku.widgets.MusicShelfWidget` | 4×4, resizable to 4×3 on grids with at least 250×250 dp available | Nine slots shared by Spotify and YouTube Music |
| Glass Vinyl | `org.taku.musicwidgets/org.taku.musicwidgets.Vinyl` | 4×2 | Spotify or YouTube Music |
| Video Window | `org.taku.musicwidgets/org.taku.musicwidgets.Video` | 4×3 | YouTube Music, with an inline video player |

The original 2×2 **Now playing** widget (`org.taku.widgets/.MusicWidget`) controls the active media session. Keep it in place when adding a shelf.

Glass Vinyl and Video Window each need their own source. To use both, assign Spotify to Glass Vinyl and YouTube Music to Video Window. The shelf can use both sources independently. If setup shows **Allow playback access**, ask the user whether to grant notification access. To switch the source app to video mode after a widget tap, the user must manually enable the **Taku Music video mode** (`VideoMode`) accessibility service in Android Settings.

## Inspect Home and the shelf

Run these commands in the device shell. Check `ok` before reading `result`.

```sh
L=content://org.agentos.agent.home-layout
W=content://org.taku.widgets.data
taku_call() {
    if [ "$#" -eq 3 ]; then content call --uri "$1" --method "$2" --arg "$3"
    else content call --uri "$1" --method "$2"; fi
}
taku_call "$L" widgets/list '{}'    # Placed widgets and pending requests
taku_call "$L" widgets/providers    # Available providers and minimum sizes
taku_call "$L" layout/get '{}'      # Page items and grid positions
taku_call "$W" music/get            # slots, currents, queue, known
taku_call "$W" music/help           # Methods, parameters, and errors
```

Only active media sessions can contribute current tracks and queue entries. An installed app can have an empty queue.

## Place or configure a widget

Pages and indices start at zero. Omit `index` to append to a page, or use the page count as `page` to start a new one. Choose the command for the requested widget. Replace example IDs with values returned by Home.

```sh
taku_call "$L" widgets/add '{"provider":"org.taku.widgets/org.taku.widgets.MusicShelfWidget","page":0,"spanX":4,"spanY":4}'
taku_call "$L" widgets/add '{"provider":"org.taku.musicwidgets/org.taku.musicwidgets.Vinyl","page":1,"source":"spotify"}'
taku_call "$L" widgets/add '{"provider":"org.taku.musicwidgets/org.taku.musicwidgets.Video","page":1,"source":"youtube_music"}'
taku_call "$L" widgets/move '{"appWidgetId":123,"page":0,"index":0}'
taku_call "$L" widgets/resize '{"appWidgetId":123,"spanX":4,"spanY":3}'
taku_call "$L" widgets/configure '{"appWidgetId":124,"source":"spotify"}'
```

Trusted Agent placement for Glass Vinyl and Video Window returns `status:"added"`, `appWidgetId`, and `source` directly. A Home queue timeout (`TIMEOUT`) means placement never started and the request can be retried. Once Home starts it, the caller receives the actual result. The Android picker shows interactive setup. Glass Vinyl defaults to Spotify when available, then YouTube Music. Video Window always uses YouTube Music. Calling `widgets/configure` with just the ID returns the existing binding or assigns the default.

For `SOURCE_IN_USE`, check which widget owns the source before changing it. `UNSUPPORTED_SOURCE` means the style cannot use that source. `BIND_PERMISSION_REQUIRED` means Home lacks widget binding permission. Check `widgets/providers` and `layout/get` after size or placement errors. Use `layout/editing/set` with `{"editing":true}` or `{"editing":false}` to enter or leave Home editing. Use `widgets/remove` with the widget ID only when removal is requested.

## Pin or play tracks

Look up a requested title and artist in `music/get` first. Pin a known or queued track by its ID. You can also add a Spotify track URL or URI, a YouTube or YouTube Music watch URL, or a youtu.be link. Otherwise, find and play the track in its source app and pin the current track.

```sh
taku_call "$W" music/pin '{"slot":-1,"id":"RECORD_ID"}'
taku_call "$W" music/add-link '{"slot":-1,"link":"https://music.youtube.com/watch?v=VIDEO_ID"}'
taku_call "$W" music/pin-current '{"slot":-1,"sourcePackage":"com.spotify.music"}'
taku_call "$W" music/remove '{"slot":2,"expectedId":"RECORD_ID"}'
taku_call "$W" music/play '{"id":"RECORD_ID"}'
taku_call "$W" music/toggle '{"id":"RECORD_ID"}'
taku_call "$W" music/open '{"slot":0}'
```

Slots run from 0 to 8. Use `-1` for the first empty slot. An already pinned track stays in its original slot. When replacing or removing a track, pass its last observed `expectedId`. An empty string requires an empty slot. Omitting the field or passing null makes the write unconditional. On `SHELF_CHANGED`, read the shelf again. On `SHELF_FULL`, ask which track to replace. On `NO_MEDIA_SESSION`, ask the user to play a track in the source app.

Open, play, and toggle return an `agentCommand`. Execute it to perform the foreground action. The shelf uses widget dialogs, so `music/ui` returns `supported:false`.

## Play or link a music video

Use `widgets/list` to find the Video Window page and ID. While that page is visible, read the widget and use the returned `inlineTransport.path` to toggle playback.

```sh
taku_call "$L" widgets/content '{"appWidgetId":125}'
taku_call "$L" widgets/action '{"appWidgetId":125,"path":"inline/toggle"}'
```

On `NOT_FOUND`, check the placed widgets again. If the widget is present but has no inline control, ask the user to show its page and read it again. Confirm moving video by observing changing frames or asking the user.

Shelf access requires a trusted caller (shell, system, the widget app or a platform-signed app). Each caller can attempt 30 pin or add-link operations per minute; excess requests return `RATE_LIMITED`. The shelf keeps up to 256 records, including pinned slots and live queues. Missing titles and covers on the shelf retry automatically after 15 minutes.

When a session supplies a title and artist without a video ID, Video Window searches YouTube Music for an official match. It caches the match once YouTube provides an embed URL. After a failed lookup, Video Window retries after 15 minutes if the active track still needs a match. To correct a match, pass an 11-character video ID or an HTTPS watch or youtu.be URL. A manual link takes precedence.

```sh
taku_call "$L" widgets/link-mv '{"videoId":"Zi_XLOBDo_Y","title":"Billie Jean","artist":"Michael Jackson"}'
taku_call "$L" widgets/link-mv '{"url":"https://youtu.be/Zi_XLOBDo_Y"}'
```

Omit title and artist to link the current YouTube Music track. Without an active session, supply both. A missing target returns `NO_MEDIA_SESSION`. Partial track details that conflict with the active track return `TRACK_CHANGED`. Users can also share a video via **Link MV to Taku**.

After a change, report the widget, its Home page and size, its music source, and any tracks added or removed.

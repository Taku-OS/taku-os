---
name: taku-spotify
description: Read Spotify playback state and progress, resume or pause an active session, or search for music and playlists on the phone.
---

# Spotify playback

For “what song is playing around me?” or a local recording, use [song identification](../taku-open-access/references/song-recognition.md). Each time, the user confirms on the phone before Taku sends a short audio clip to Shazam Core through RapidAPI for 3 credits. No Spotify login is required for identification. Never retry or save automatically. Label a search link as search.

## Read the current session

Use `taku_phone.media_playback({"packageName":"com.spotify.music"})`.
Check `hasSession` and `sessions`. A missing session or a session without
`state` does not establish that playback is paused. Android state 2 means paused
and 3 means playing. `positionMs` is the last reported offset, possibly stale
or unknown. Check `speed`, `updatedElapsedMs` and `observedElapsedMs`.
Do not infer the track, artist, audible output or listening history from a state.

## Control and search

Each action below requires its own user confirmation, even in full mode.
Read-only conversations cannot run these actions. Never supply an approval
flag or retry an uncertain action automatically.

- `taku_phone.spotify({"action":"local_control","command":"play"})` resumes the
  active Spotify session. Use `"pause"` for pause. Check the returned
  `session.state` or read the session again before reporting a state change.
  On `SPOTIFY_NO_ACTIVE_SESSION`, tell the user there is no active session.
- `taku_phone.spotify({"action":"local_play_search","query":"Lo-fi Beats","focus":"playlist"})`
  opens a playlist search on the main display. Use `"any"` or omit `focus` for
  a general search. Supply a nonblank query up to 200 characters. Spotify may
  start playback. `launched:true` confirms dispatch only. Do not claim that a
  result loaded or a particular song played without separate evidence.

Stop on app-policy, sign-in or permission restrictions. On `ANDROID_USER_CHANGED`
discard the result. On `MEDIA_SESSION_UNAVAILABLE` or `SPOTIFY_LOCAL_LAUNCH_FAILED`
report the failed read or launch. `SPOTIFY_TIMEOUT` means the helper timed out.
Check playback before offering a retry. If the result includes `handedOver`, it
records app control returned to the user while the confirmation was open.
Do not change permissions or account settings.

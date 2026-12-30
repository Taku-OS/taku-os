# Location arrival events

A caller can monitor one visit to a saved place. The host requests signals from
Android's GPS provider and saves one arrival event when the device travels
from outside to inside. Notebook can associate a place ID with saved items.
An itinerary app can use the same API to show its plans for that stop.

## Opt-in location history

The **Location history** launcher and the provider below share the same per-user
SQLite database. Recording and area lookup start disabled. A user may pause
recording, adjust retention, pick a local date, name a place, or remove a visit,
a day or all history. The UI hides records when precise background access or
system location is unavailable. Deletion remains available while paused.

The following methods on the same authority are restricted to the local host,
system, shell, root and the platform Assistant. Ordinary arrival clients cannot
read history even with location and Taku control. Check the foreground user.
See the [agent reference](../../assistant/assets/skills/taku-open-access/references/activity-history.md#location-history)
for arguments, time windows and error handling.

| Method | Result |
| --- | --- |
| `visits/status` | enabled, available, lookup, days, current signal and opaque revision |
| `visits/configure` | Set enabled, lookup or days. Shortening retention takes effect immediately. |
| `visits/list` | Newest stops, place IDs, labels, duration, counts and paging |
| `visits/rename` | Rename a place across its visits |
| `visits/delete` | Delete selected whole visits and discard an unconfirmed stop overlapping the specified range. The count covers saved visits only. |
| `visits/events` | Local pull interface for memory or reminders. Filter by event time in [from,to). Page by limit and offset and deduplicate by eventId. Re-read a lookback window to include late confirmations. No notification or upload is triggered. |

History requests GPS, balanced fused and low-power network updates when
available. The latter two never trigger one-shot arrival watches. Fresh GPS
takes priority for 135 seconds, and fused takes priority over network for
75 seconds. No cached location is queried to reconstruct a visit. The
`signal` field reports `off`, `unavailable`, `waiting`, `gps`, `fused` or
`network`. Without a usable fix in the last three minutes, current list
and event queries ending within those three minutes report `partial: true`.
The `approximateSignal` flag indicates a recent coarse cluster. Recent queries
are also partial for that cluster. These flags do not establish coverage
for a past date. A timeline containing an interrupted or approximate visit
also reports partial results.

A normal stop needs three fixes within 100 m spanning five minutes, each
with reported accuracy of 65 m or better. Ignore fixes older than two minutes,
out-of-order timestamps and accuracy worse than 100 m. Only fused and
network providers may supply coarser observations (over 65 m through 100 m).
These require five readings within 50 m of the anchor spanning at least
eight minutes. The resulting visit carries `approximate: true` and no
automatic street label. Coarse observations alone cannot establish a
departure. A location just outside the normal radius has 25 m of extra
margin once stationary. Departure needs two fixes beyond
150 m plus the reported uncertainty at least two minutes apart. For a direct
jump to a stable cluster within 400 m of the anchor, wait for three outside
samples spanning seven minutes instead. A return during this delay cancels
that candidate. A real brief stop nearby can therefore be missed. The first
outside fix is the estimated departure, and the next arrival only when the
outside points cluster. A gap over ten minutes interrupts the visit without
a departure event.

The detector retains one cluster and a possible first outside fix, no route.
Place coordinates are rounded to a coarse grid. With area lookup enabled,
the tracking worker may ask the system geocoder for a nearby street and area
on a location update. Reading history or polling the activity timeline never
starts a geocoder request. The returned names are estimates,
not evidence of a visit to a business. A user label always wins. Existing
area labels remain visible while an opted-in device refreshes them.

An active GPS watch keeps its sampling cadence. Visit requests use 60 seconds,
120 while stationary. Background delivery depends on the image location policy.
If no provider registration succeeds, the maintenance alarm schedules a retry
after 30 seconds, doubling the delay up to five minutes. Android may defer
delivery. Each attempt checks the foreground user, permission and system
location setting again. Successful registration or pausing cancels the retry.
Pausing removes all history-only requests. Queries and location updates prune
by age, with a non-wakeup alarm for idle periods. A sleeping device can defer
physical cleanup.

## Access

Use `content://org.agentos.environment.arrival` with `ContentResolver.call` or the
Agent shell. Arguments are a JSON object in the string argument. The returned
Bundle contains a JSON string under `result`, with either `{ok:true,result:{…}}`
or `{ok:false,code,message}`.

The host takes the caller's Android UID from Binder. Each app's watches and
events belong to its UID, signed package and installation. Shell, root,
system and individually identified platform-signed packages have direct
access. Other apps need precise and background Android location grants plus
`taku.control` in Taku's App Permission Center. The host checks access before
accepting a call, evaluating a fix or dispatching the event. A denied watch is
removed when the host observes the revocation. A temporarily unreachable
permission center pauses that app's watches.

The development ROM installs `TakuArrival` with revocable Android location
grants. Users can turn off its location access in Android Settings. The
package-specific background sampling policy keeps the platform's ordinary
background interval from overriding the host's ten-second request. Android
still controls location availability and delivery. Revoking the host grant
clears its watches when the host observes the revocation. A revoke and regrant
between checks can leave an earlier watch active.

## Register and receive

| Method | Argument | Result |
| --- | --- | --- |
| `register` | `id`, `placeId`, numeric `latitude`, `longitude`, `radiusMeters`, `expiresAtMs`, and `receiverClass` for Android apps | Watch details |
| `list` | `{}` | `watches` for the caller, including completed watches until expiry |
| `pending` | `{}` | Unacknowledged `events` for the caller, each with `eventId`, `id`, `placeId`, and `arrivedAtMs` |
| `ack` | `eventId` | `acknowledged` until the watch is cancelled or expires |
| `cancel` | `id` | `cancelled`. Also removes any pending event for that watch. |

IDs are caller-chosen strings of 1–128 characters. Radii are 100–5000 meters.
Expiry is a Unix timestamp in milliseconds, in the next 24 hours. An app can
keep up to 16 watches. The host holds up to 128. Repeat a registration with the
same ID and arguments to retry it safely. To change the arguments, cancel
that watch and register again.

A watch needs a confirmed outside fix followed by two consecutive confirmed
inside fixes within 90 seconds of each other. An inside fix's accuracy radius
must fit within the watch. The outside fix's accuracy radius must clear an
additional 25 meters. Uncertain fixes break the inside streak. The host drops
stale and out-of-order fixes and stores no location history. One watch
produces at most one arrival event. Watches and pending events survive process
death. Monitoring resumes after the first unlock after reboot.

Android app clients declare the authority and their receiver in the manifest.
Use the fully qualified receiver class in `register`. The protected, explicit
broadcast carries the action only. Use it as a signal to read `pending`.

```xml
<queries>
    <provider android:authorities="org.agentos.environment.arrival"/>
</queries>
<!-- Inside application -->
<receiver android:name=".ArrivalReceiver" android:exported="true"
    android:permission="org.agentos.permission.SEND_LOCATION_ARRIVAL">
    <intent-filter>
        <action android:name="org.agentos.environment.arrival.AVAILABLE"/>
    </intent-filter>
</receiver>
```

Watches the on-device Agent registers itself (root, system or shell, which
pass no `receiverClass`) have no broadcast target. Their arrival is published to
the Taku proactive event bus as a `location_arrival` event (`matchKey` is the
`placeId`, the event ID deduplicates), retried every 30 seconds until the task
service accepts it, and stays readable through `pending` until acknowledged.
Other apps' arrivals never reach the event bus. See `docs/proactive-event-bus.md`.

Use the stable `eventId` for idempotent handling, then acknowledge the event.
For an Android notification, use `eventId` as the notification tag to update
the same notification on a retry. The host retries the wakeup while the event
is pending and the watch is valid. Android can defer the wakeup in idle mode.
Apps can also read pending events at startup. The app controls notification
text, lock-screen visibility and click behavior.

Errors include `INVALID_ARGUMENT`, `PERMISSION_DENIED`, `UNAVAILABLE`,
`LOCATION_PERMISSION_REQUIRED`, and `LOCATION_UNAVAILABLE` when there is no
GPS provider. Android's location toggle can pause fixes. Detection depends
on a usable satellite fix and Android scheduling.

## Development build

Build the independent APK with SDK 36, Build Tools 36 and JDK 17 or newer.

```sh
bash system/environment-signals/arrival/build.sh
```

The output is `out/TakuArrival.apk` under this directory. On an isolated AOSP
emulator, grant location to the host after installing the APK. The development
ROM applies the package's default permissions and location sampling policy
during image integration.

```sh
adb -s "$SERIAL" shell pm grant org.agentos.environment.arrival android.permission.ACCESS_COARSE_LOCATION
adb -s "$SERIAL" shell pm grant org.agentos.environment.arrival android.permission.ACCESS_FINE_LOCATION
adb -s "$SERIAL" shell pm grant org.agentos.environment.arrival android.permission.ACCESS_BACKGROUND_LOCATION
```

See the [emulator verification guide](tests/README.md) for the two authorized apps
and the restart, boundary, and permission checks.

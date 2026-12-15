---
name: taku-google-maps
description: Read the current Android location and estimate departure time for a known journey from an observed route and an event time.
---

# Google Maps on Taku

## Current device location

Use `taku_phone.location({"action":"current"})` when the user needs their current
location. This reads Android's freshest enabled provider fix for the primary user
and tries a bounded fresh reading if the cached fix is unusable. Check latitude,
longitude, `accuracyMeters`, `provider`, `observedAt`, `ageMs`, `cached` and `mock`.
A reported fix must have accuracy and be at most 120 seconds old. Do not treat a
mock fix, the map center or an IP estimate as evidence of a real device location.

Report `LOCATION_DISABLED`, `LOCATION_PERMISSION_REQUIRED`, `LOCATION_FIX_UNAVAILABLE`,
`LOCATION_FIX_STALE`, `LOCATION_USER_UNSUPPORTED` or `LOCATION_UNAVAILABLE` honestly.
`LOCATION_UNAVAILABLE` also covers a timed-out or unreadable Android probe.
Do not change settings or permissions or share coordinates without consent.

## Departure time for an observed route

Use `taku_phone.travel_plan` with `action:"plan"`, an `event` snapshot
`{id,start,location}` (epoch ms, optional allDay/cancelled/declined), and
`route` `{origin,destination,mode,durationSeconds,observedAt,source}`.
The observed destination must exactly match the event's physical location.
Use a verified route preview and its observation time in epoch milliseconds.
Add `trafficDurationSeconds` only for an explicitly observed traffic-inclusive
total. Do not add the base duration again. `bufferMinutes` defaults to 10 (0–180).

Read `leaveAt`, `arrivalIfLeavingNow`, `lateBySeconds` and `trafficIncluded`.
For example, a 09:00 arrival with a 40-minute drive and 10-minute buffer requires
an 08:10 departure. State the travel time source and uncertainty. The calculation
does not query a calendar, routes or live traffic, create a reminder, book a ride
or start navigation. `refreshAt` and `waitSeconds` are timing estimates only.

Recheck a future or more than five-minute-old route (`TRAVEL_ROUTE_STALE`) or
a destination mismatch (`TRAVEL_DESTINATION_MISMATCH`). Do not plan for a virtual
location, an all-day, cancelled or declined event, or an event outside the next
seven days. Report unavailable inputs instead of estimating with invented data.

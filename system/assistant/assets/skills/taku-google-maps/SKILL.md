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

## Automatic calendar departure service

For automatic reminders, use the Assistant's `departure_status`, `departure_list`,
`departure_scan`, `departure_config`, and `departure_dismiss` calendar methods:

```sh
content call --uri content://org.agentos.assistant.calendar --method departure_list
content call --uri content://org.agentos.assistant.calendar --method departure_scan
content call --uri content://org.agentos.assistant.calendar --method departure_config --arg '{"bufferMinutes":10}'
```

These are separate from the calculation-only `taku_phone.travel_plan`. Calendar
changes and alarms run automatically without a chat prompt. See taku-calendar for
full commands, permissions, lifecycle, timestamps, fields and errors.

The default `RouteEstimateProvider` sends the physical event location to Nominatim
(`https://nominatim.openstreetmap.org/search`) and the real Android origin plus resolved
destination to OpenStreetMap.de OSRM driving
(`https://routing.openstreetmap.de/routed-car/route/v1/driving/…`). It uses no API key.
These public OSM services provide a road-network estimate, not Google Maps traffic
or an Uber fare/availability estimate. Every route carries attribution, observation
time and `trafficIncluded:false`. Coverage, geocoding and server availability may
be incomplete; ambiguous place names should be made specific in the actual calendar.
The resolved address and coordinates are exposed for verification. Production scale
requires a provisioned replacement provider; do not treat a public demo as an SLA.
Geocoding is cached in-process and rate limited to at most one request per 1.1 seconds.

Only non-mock Android fixes with accuracy ≤5 km and monotonic age ≤120 seconds are
accepted. A live fix is requested for at most 8 seconds when no eligible cached fix
exists. No mock GPS or IP-derived coordinates are substituted. Virtual-only locations,
all-day/declined/cancelled events, unresolved addresses, invalid or stale routes, and
routes snapping more than 1.5 km from an endpoint are refused. No straight-line ETA
fallback is used. A stale card retracts if a refresh fails beyond the 5-minute route age.

Maps opens a driving preview with the exact resolved destination coordinates. Uber
opens `uber://?action=setPickup&pickup=my_location&dropoff[latitude]=…&dropoff[longitude]=…`
plus encoded destination name/address. It never books a ride. App availability,
account login, regional Uber coverage and Google Maps routing are independent of
OSRM; an unavailable target-app preview must be reported honestly.

#!/bin/bash
set -euo pipefail
work=$1
scenarios=(
    privacy-pulse settings-unavailable proximity
    late-release voip-ring interrupt-notice invisible second-tick periodic-off wake-opening
    mount bouncer occluded shade clipped transparent hidden-lock
    pipeline-remove pipeline-user pipeline-replay
    decor-full decor-top decor-accessible decor-touch decor-foreign decor-type decor-flags
    covered-start covered-wake covered screenshot biometric power-menu mounted-start lost-covered
    false-tap icons policy-retry policy-expired
    screen settings gate ring call voip silenced compete other-app pause stop dismiss
    before-open before-start policy restart lock hidden consent delete-io delete-ui release
    cancel-early first-block delayed timeout silent stale-callback
    wake wake-stuck wake-interrupt wake-paused wake-stop wake-no-input wake-held wake-cancel
    app-stop notification-title revoke confirm-locked
    agent agent-confirm no-bypass user stale-active call-priority muted removed no-indicator
    timeline silence-gap no-frames route stop-recovery weak order blocked-read
    wrong-user wrong-uid unsigned delegated forged-ack stale-stop lost-chip sensor live engine
)
for scenario in "${scenarios[@]}"; do
    data=$(mktemp -d "$work/$scenario.XXXXXX")
    java -Djava.io.tmpdir="$data" -cp "$work:$(cat "$work/classpath")" org.agentos.recording.AndroidTest "$scenario"
done

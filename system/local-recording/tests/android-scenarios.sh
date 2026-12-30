#!/bin/bash
set -euo pipefail
work=$1
scenarios=(
    screen settings gate ring call voip silenced compete other-app pause stop dismiss
    before-open before-start policy restart lock hidden consent delete-io delete-ui release
    cancel-early first-block delayed timeout silent stale-callback
    wake wake-stuck wake-interrupt wake-paused wake-stop wake-no-input wake-held wake-cancel
    app-stop notification-title revoke confirm-locked
    agent agent-confirm
)
for scenario in "${scenarios[@]}"; do
    data=$(mktemp -d "$work/$scenario.XXXXXX")
    java -Djava.io.tmpdir="$data" -cp "$work:$(cat "$work/classpath")" org.agentos.recording.AndroidTest "$scenario"
done

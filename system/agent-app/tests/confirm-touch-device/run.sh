#!/bin/bash
# Runs the Confirm touch probe on one isolated emulator, both cards unless named:
#   SERIAL=emulator-5560 bash system/agent-app/tests/confirm-touch-device/run.sh [bill] [batch]
# Needs out/confirm-touch/ from build.sh. Serves the development bundle from Metro for this run
# only, through `adb reverse`; turns animations on and lets the soft keyboard show beside a
# hardware one, restoring both on exit; copies each card's report and screenshots back to
# out/confirm-touch/ and exits non-zero if any check failed.
set -euo pipefail
: "${SERIAL:?Set SERIAL to the adb serial of the isolated emulator}"
cd "$(dirname "$0")/../../../.."
source scripts/android-env.sh
APP=system/agent-app
OUT=out/confirm-touch
PORT=${METRO_PORT:-8081}
PACKAGE=org.agentos.agent
variants=("$@")
[ ${#variants[@]} -gt 0 ] || variants=(bill batch)
device() { "$ADB" -s "$SERIAL" "$@"; }

[ -f "$OUT/TakuAgent-debug.apk" ] && [ -f "$OUT/ConfirmTouchProbe.apk" ] || { echo "Run build.sh first." >&2; exit 1; }
# A Taku ROM carries TakuAgent as a platform-signed system app, which a debug build cannot replace.
if device shell pm list packages -s | tr -d '\r' | grep -qx "package:$PACKAGE"; then
  echo "$PACKAGE is a system app on $SERIAL: use an emulator without the Taku ROM." >&2
  exit 1
fi
device install -r -t "$OUT/TakuAgent-debug.apk"
device install -r -t "$OUT/ConfirmTouchProbe.apk"

settings=(global:animator_duration_scale global:transition_animation_scale secure:show_ime_with_hard_keyboard)
previous=()
for entry in "${settings[@]}"; do previous+=("$(device shell settings get "${entry%%:*}" "${entry#*:}" | tr -d '\r')"); done
METRO=
restore() {
  for i in "${!settings[@]}"; do
    entry=${settings[$i]}
    if [ "${previous[$i]}" = null ]; then device shell settings delete "${entry%%:*}" "${entry#*:}" >/dev/null
    else device shell settings put "${entry%%:*}" "${entry#*:}" "${previous[$i]}"; fi
  done
  device reverse --remove "tcp:$PORT" 2>/dev/null || true
  [ -z "$METRO" ] || kill "$METRO" 2>/dev/null || true
}
trap restore EXIT
for entry in "${settings[@]}"; do device shell settings put "${entry%%:*}" "${entry#*:}" 1; done

device reverse "tcp:$PORT" "tcp:$PORT"
(cd "$APP" && CI=1 EXPO_NO_TELEMETRY=1 exec node node_modules/expo/bin/cli start --dev-client --localhost --port "$PORT") > "$OUT/metro.log" 2>&1 &
METRO=$!
for _ in $(seq 120); do
  curl -fsS "http://127.0.0.1:$PORT/status" 2>/dev/null | grep -q packager-status:running && break
  sleep 1
done
curl -fsS "http://127.0.0.1:$PORT/status" | grep -q packager-status:running || { echo "Metro did not start; see $OUT/metro.log" >&2; exit 1; }

failed=0
for variant in "${variants[@]}"; do
  device shell am instrument -w -e variant "$variant" -e metro "http://127.0.0.1:$PORT" "$PACKAGE.confirmtouch/.ConfirmTouchProbe" \
    > "$OUT/$variant.instrument.txt"
  device exec-out run-as "$PACKAGE" cat "files/confirm-touch/$variant.json" > "$OUT/$variant.json"
  for png in $(device shell run-as "$PACKAGE" ls files/confirm-touch | tr -d '\r' | grep "^$variant-.*\.png$"); do
    device exec-out run-as "$PACKAGE" cat "files/confirm-touch/$png" > "$OUT/$png"
  done
  python3 - "$OUT/$variant.json" <<'PY' || failed=1
import json, sys
report = json.load(open(sys.argv[1]))
for scenario in report["scenarios"]:
    print(("PASS " if scenario["passed"] else "FAIL ") + report["variant"] + " " + scenario["name"])
    for check in scenario["checks"]:
        if not check["ok"]:
            print("     - " + check["check"] + ": " + str(check["detail"]))
if "error" in report:
    print("ERROR " + report["error"])
sys.exit(0 if report["passed"] else 1)
PY
done
exit $failed

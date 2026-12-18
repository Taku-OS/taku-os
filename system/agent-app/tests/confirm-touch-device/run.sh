#!/bin/bash
# Runs the Confirm touch probe on one isolated emulator, both cards unless named:
#   SERIAL=emulator-5560 bash system/agent-app/tests/confirm-touch-device/run.sh [bill] [batch]
# Needs out/confirm-touch/ from build.sh. Serves the development bundle from a Metro of this
# worktree's agent-app, started for this run only on a free port (or METRO_PORT) and reached
# through `adb reverse`; refuses a port another Metro holds. Turns animations on and lets the soft
# keyboard show beside a hardware one, restoring both on exit. Each card runs under a fresh run id:
# the instrumentation must finish and name it, and only the report carrying it is read. Copies each
# card's report and screenshots back to out/confirm-touch/ and exits non-zero if any check failed.
set -euo pipefail
: "${SERIAL:?Set SERIAL to the adb serial of the isolated emulator}"
cd "$(dirname "$0")/../../../.."
source scripts/android-env.sh
APP=system/agent-app
OUT=out/confirm-touch
APP_ROOT=$(cd "$APP" && pwd -P)
PORT=${METRO_PORT:-$(python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')}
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
# Only what this run set up is undone: a refused port leaves another run's reverse in place.
METRO=
REVERSED=
restore() {
  for i in "${!settings[@]}"; do
    entry=${settings[$i]}
    if [ "${previous[$i]}" = null ]; then device shell settings delete "${entry%%:*}" "${entry#*:}" >/dev/null
    else device shell settings put "${entry%%:*}" "${entry#*:}" "${previous[$i]}"; fi
  done
  [ -z "$REVERSED" ] || device reverse --remove "tcp:$PORT" 2>/dev/null || true
  [ -z "$METRO" ] || kill "$METRO" 2>/dev/null || true
}
trap restore EXIT
for entry in "${settings[@]}"; do device shell settings put "${entry%%:*}" "${entry#*:}" 1; done

# Only this run's Metro may serve the shot: another worktree's on the same port would hand the
# app that worktree's code.
listening() { { lsof -nP -iTCP:"$PORT" -sTCP:LISTEN -t 2>/dev/null || true; } | sort -u | tr '\n' ' ' | sed 's/ $//'; }
holder=$(listening)
[ -z "$holder" ] || { echo "Port $PORT is held by PID $holder: free it or set METRO_PORT to a free port." >&2; exit 1; }
(cd "$APP" && CI=1 EXPO_NO_TELEMETRY=1 exec node node_modules/expo/bin/cli start --localhost --port "$PORT") > "$OUT/metro.log" 2>&1 &
METRO=$!
ready=
for _ in $(seq 120); do
  kill -0 "$METRO" 2>/dev/null || { echo "Metro exited; see $OUT/metro.log" >&2; exit 1; }
  if curl -fsS "http://127.0.0.1:$PORT/status" 2>/dev/null | grep -q packager-status:running; then ready=1; break; fi
  sleep 1
done
[ -n "$ready" ] || { echo "Metro did not start; see $OUT/metro.log" >&2; exit 1; }
holder=$(listening)
[ "$holder" = "$METRO" ] || { echo "Port $PORT is served by PID ${holder:-none}, not this run's Metro ($METRO)." >&2; exit 1; }
root=$(curl -fsS -D - -o /dev/null "http://127.0.0.1:$PORT/status" | tr -d '\r' \
  | awk 'tolower($1) == "x-react-native-project-root:" { sub(/^[^:]*: */, ""); print }')
root=$(python3 -c 'import os, sys, urllib.parse; print(os.path.realpath(urllib.parse.unquote(sys.argv[1])) if sys.argv[1] else "")' "$root")
[ "$root" = "$APP_ROOT" ] || { echo "Metro on port $PORT serves '${root:-unknown}', not $APP_ROOT." >&2; exit 1; }
device reverse "tcp:$PORT" "tcp:$PORT"
REVERSED=1

failed=0
for variant in "${variants[@]}"; do
  run_id="$(date +%Y%m%d-%H%M%S)-$$-$RANDOM"
  instrument="$OUT/$variant.instrument.txt"
  rm -f "$OUT/$variant.json" "$OUT/$variant"-*.png
  if ! device shell am instrument -w -e variant "$variant" -e metro "http://127.0.0.1:$PORT" -e runId "$run_id" \
    "$PACKAGE.confirmtouch/.ConfirmTouchProbe" > "$instrument"; then
    echo "FAIL $variant: am instrument exited non-zero; see $instrument" >&2
    failed=1
    continue
  fi
  # A probe that finished prints its run id and code; a crash or a refused start prints neither.
  results=$(tr -d '\r' < "$instrument")
  code=$(sed -n 's/^INSTRUMENTATION_CODE: //p' <<< "$results")
  if ! grep -qxF "INSTRUMENTATION_RESULT: runId=$run_id" <<< "$results" || [ -z "$code" ]; then
    echo "FAIL $variant: the probe did not finish run $run_id; see $instrument" >&2
    failed=1
    continue
  fi
  device exec-out run-as "$PACKAGE" cat "files/confirm-touch/$variant-$run_id.json" > "$OUT/$variant.json"
  for png in $(device shell run-as "$PACKAGE" ls files/confirm-touch | tr -d '\r' | grep "^$variant-$run_id-.*\.png$"); do
    device exec-out run-as "$PACKAGE" cat "files/confirm-touch/$png" > "$OUT/$variant-${png#"$variant-$run_id-"}"
  done
  # Activity.RESULT_OK is -1: the probe's own verdict, which the report must agree with.
  python3 - "$OUT/$variant.json" "$variant" "$run_id" "$code" <<'PY' || failed=1
import json, sys
path, variant, run_id, code = sys.argv[1:]
report = json.load(open(path))
if report.get("runId") != run_id or report.get("variant") != variant:
    print(f"FAIL {variant}: the report is run {report.get('runId')} of {report.get('variant')}, not {run_id}")
    sys.exit(1)
for scenario in report["scenarios"]:
    print(("PASS " if scenario["passed"] else "FAIL ") + variant + " " + scenario["name"])
    for check in scenario["checks"]:
        if not check["ok"]:
            print("     - " + check["check"] + ": " + str(check["detail"]))
if "error" in report:
    print("ERROR " + report["error"])
if (code == "-1") != bool(report["passed"]):
    print(f"FAIL {variant}: instrumentation code {code} disagrees with the report")
    sys.exit(1)
sys.exit(0 if report["passed"] else 1)
PY
done
exit $failed

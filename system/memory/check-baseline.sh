#!/bin/bash
# Build a matched Memory stack. Optionally run the SQLite switch test in a fresh test UID.
# No system app, Broker, ROM or user settings are installed or replaced.
set -euo pipefail
cd "$(dirname "$0")/../.."
if [[ $# != 0 && ! ( $# == 2 && ( $1 == --serial || $1 == --test-only ) && $2 =~ ^emulator-[0-9]+$ ) ]]; then
  echo "Usage: bash $0 [--serial emulator-PORT | --test-only emulator-PORT]" >&2
  exit 2
fi
source scripts/android-env.sh
commit=$(git rev-parse HEAD)
check_source() {
  if [[ $(git rev-parse HEAD) != "$commit" || -n $(git status --porcelain) ]]; then
    echo "Use a clean checkout at a single commit for the baseline." >&2
    exit 1
  fi
}
check_source
report=out/memory-baseline/$commit
if [[ ${1:-} == --test-only ]]; then
  [[ $(cat "$report/commit.txt") == "$commit" ]]
  sha256sum -c "$report/SHA256SUMS"
else
  run=$(mktemp -d "${TMPDIR:-/tmp}/taku-memory.XXXXXXXX")
  trap 'rm -rf "$run"' EXIT
  export TAKU_DEBUG_HOOKS=0 TAKU_DEV_NO_MODEL=0
  # Rebuild the shared client even if a previous checkout left a jar behind.
  bash system/assistant/build-audio-client.sh
  bash system/assistant/build.sh
  bash system/memory/build.sh
  bash system/memory/build-tests.sh
  check_source
  artifacts=(
    system/memory/out/TakuMemory.apk
    system/assistant/out/task-broker.jar
    system/assistant/out/AgentOSAssistant.apk
    system/memory/out/tests/TakuMemoryTests.apk
  )
  for file in "${artifacts[@]}"; do
    unzip -tq "$file" classes.dex >/dev/null
    if [[ $file == *.apk ]]; then "$TOOLS/apksigner" verify "$file"; fi
  done
  mkdir -p "$report"
  echo "Baseline evidence: $report"
  printf '%s\n' "$commit" >"$report/commit.txt"
  sha256sum "${artifacts[@]}" | tee "$report/SHA256SUMS"
fi
if [[ $# == 2 ]]; then
  serial=$2
  device() { "$ADB" -s "$serial" "$@"; }
  [[ $(device shell getprop ro.kernel.qemu) == 1 && $(device shell getprop sys.boot_completed) == 1 ]] || {
    echo "Expected a booted emulator." >&2
    exit 1
  }
  if device shell pm path org.agentos.memorytests | grep -q '^package:'; then
    echo "Use a fresh emulator without the test package. StoreTests resets its own test data." >&2
    exit 1
  fi
  {
    echo "$serial"
    for key in ro.build.version.release ro.build.version.sdk ro.product.model ro.build.fingerprint; do
      echo "$key=$(device shell getprop "$key")"
    done
  } | tee "$report/emulator.txt"
  device install --no-incremental system/memory/out/tests/TakuMemoryTests.apk
  device shell am instrument -w -e suite chatSwitches org.agentos.memorytests/org.agentos.memory.StoreTests |
    tee "$report/switches.txt"
  grep -Fq '"suite":"chatSwitches"' "$report/switches.txt"
  grep -Fq '"passed":true' "$report/switches.txt"
fi
if [[ ${1:-} != --test-only ]]; then
  python3 scripts/fetch-host-json.py "$run/json.jar"
  TAKU_TEST_JSON_JAR="$run/json.jar" bash system/assistant/test-main-reply-host.sh
  bash system/memory/test-host.sh
fi

#!/bin/bash
# Builds the eval harness jar for one prompt variant: the engine's real sources, with variants/<name>.patch
# applied to a copy of them (baseline: no patch), plus the phone-hardware fakes.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"; repo="$(cd "$here/../.." && pwd)"
variant="${1:-baseline}"
engine="$repo/system/audio-engine"
net="$engine/out/network"
work="$here/out/build/$variant"; rm -rf "$work"; mkdir -p "$work/src"
files=(MossWireProtocol MossLiveDriver LiveStandbyPolicy LiveLink LiveConnectTiming AudioParameters LiveConnectCuePolicy
  RobotProtocol RobotSettings RobotWire LiveRobotBridge RobotLink RobotStallGuard RobotOwnership RobotFastPath RobotControlBridge
  LiveAudioIo LiveCaptureClock LiveAudioRoute)
mkdir -p "$work/src/system/audio-engine/src/org/agentos/audio"
for f in "${files[@]}"; do cp "$engine/src/org/agentos/audio/$f.kt" "$work/src/system/audio-engine/src/org/agentos/audio/"; done
if [ -f "$here/variants/$variant.patch" ]; then (cd "$work/src" && patch -p1 --forward --batch -s < "$here/variants/$variant.patch"); fi  # patch, not git apply: inside the repo git apply skips paths outside the cwd
KOTLINC="${KOTLINC:-$repo/out/toolchains/kotlin-2.3.20/kotlinc/bin/kotlinc}"
export JAVA_HOME="${JAVA_HOME:-/opt/homebrew/opt/openjdk@21/libexec/openjdk.jdk/Contents/Home}"
cp_="$net/json-20240303.jar:$net/okhttp-4.12.0.jar:$net/okio-jvm-3.6.0.jar"
"$KOTLINC" "$engine"/contract/org/agentos/audio/*.kt "$work"/src/system/audio-engine/src/org/agentos/audio/*.kt "$here"/kt/fakes/*.kt "$here"/kt/harness/*.kt \
  -classpath "$cp_" -include-runtime -jvm-target 17 -nowarn -d "$work/harness.jar"
echo "$work/harness.jar"

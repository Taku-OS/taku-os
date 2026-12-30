#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Run the update store and DNS suites under ART without loading the installed broker.
set -euo pipefail
cd "$(dirname "$0")"
source ../../scripts/android-env.sh
source ../../scripts/compile-jvm.sh

serial=$("$ADB" -d get-serialno)
[[ -n "$serial" && "$serial" != unknown ]]
device() { "$ADB" -s "$serial" "$@"; }
check_device() {
    [[ "$(device shell -T 'id -u; getprop ro.kernel.qemu 0; getenforce')" == $'2000\n0\nEnforcing' ]] ||
        { echo 'Requires one physical USB device with non-root ADB and enforcing SELinux.' >&2; return 1; }
}
check_device
work=$(mktemp -d "${TMPDIR:-/tmp}/runtime-test.XXXXXXXX")
stage=
cleanup() {
    rm -rf "$work"
    if [[ "$stage" =~ ^/data/local/tmp/runtime-test\.[A-Za-z0-9]{8}$ ]]; then
        check_device && device shell -T "test ! -L '$stage' && test \"\$(stat -c %u:%a '$stage')\" = 2000:700 &&
            rm -r '$stage' && test ! -e '$stage'" ||
            { echo "Verify cleanup of $stage on the original device." >&2; exit 1; }
    fi
}
trap cleanup EXIT
cat > "$work/CheckRuntime.kt" <<'KOTLIN'
package org.agentos.lab

fun main() {
    RuntimeDnsTest.run()
    RuntimeUpdatesTest.run()
    println("ART update checks passed")
}
KOTLIN
compile_jvm "$work/classes" "$ANDROID_JAR" ../../adapters/multi-runtime/updates/*.kt \
    broker/org/agentos/lab/RuntimeUpdates.kt tests/multi-runtime/{AgyArchiveFixture,RuntimeDnsTest,RuntimeUpdatesTest}.kt \
    "$work/CheckRuntime.kt"
"$JDK/bin/jar" cf "$work/test.jar" -C "$work/classes" .
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --output "$work" "$work/test.jar" "$KOTLIN_LIB/kotlin-stdlib.jar"

check_device
stage=$(device shell -T 'umask 077 && mktemp -d /data/local/tmp/runtime-test.XXXXXXXX')
[[ "$stage" =~ ^/data/local/tmp/runtime-test\.[A-Za-z0-9]{8}$ ]]
device push "$work/classes.dex" "$stage/test.dex"
device shell -T "cd '$stage' && chmod 400 test.dex && export CLASSPATH='$stage/test.dex' &&
    app_process -Djava.io.tmpdir='$stage' /system/bin org.agentos.lab.CheckRuntimeKt" | tee "$work/result"
grep -Fxq 'ART update checks passed' "$work/result"

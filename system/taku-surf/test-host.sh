#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Surf host checks: Vault fill taint across history navigation, the generated fill script and the
# passkey-hiding script run in Node, and the Android-free browser and tab rules.
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
source scripts/compile-jvm.sh

task_out="$(mktemp -d "${TMPDIR:-/tmp}/taku-surf-host.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
task_json="$task_out/json.jar"
python3 scripts/fetch-host-json.py "$task_json"

compile_jvm "$task_out/classes" "$task_json" \
  system/taku-surf/src/org/taku/surf/SurfSecretTaint.kt \
  system/taku-surf/src/org/taku/surf/SurfPageScripts.kt \
  system/taku-surf/tests/org/taku/surf/SurfErrorHostAdapter.kt \
  system/taku-surf/tests/org/taku/surf/SurfHostTest.kt

"$JDK/bin/java" -Djava.io.tmpdir="$task_out" -cp "$task_out/classes:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar" \
  org.taku.surf.SurfHostTest "$task_out/fill-script.js" "$task_out/no-webauthn.js" "$task_out/bootstrap.js"
node system/taku-surf/tests/selection-harness.mjs "$task_out/bootstrap.js"
node system/taku-surf/tests/fill-script-harness.mjs "$task_out/fill-script.js"
node system/taku-surf/tests/no-webauthn-harness.mjs "$task_out/no-webauthn.js"

# Browser session isolation, navigation and tab rules (groups, cleanup, quotas, list pages,
# hibernation snapshots, grid previews, passkeys). The JSON jar comes before android.jar's stubs.
compile_jvm "$task_out/rules" "$task_json:$ANDROID_JAR" \
 system/taku-surf/src/org/taku/surf/SurfState.kt \
 system/taku-surf/src/org/taku/surf/SurfAccess.kt \
 system/taku-surf/src/org/taku/surf/SurfTabs.kt \
 system/taku-surf/tests/org/taku/surf/SurfRulesTest.kt \
 system/taku-surf/tests/org/taku/surf/SurfTabsTest.kt
"$JDK/bin/java" -Djava.io.tmpdir="$task_out" -cp "$task_out/rules:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar:$ANDROID_JAR" org.taku.surf.SurfRulesTest
"$JDK/bin/java" -Djava.io.tmpdir="$task_out" -cp "$task_out/rules:$task_json:$KOTLIN_LIB/kotlin-stdlib.jar:$ANDROID_JAR" org.taku.surf.SurfTabsTest

#!/usr/bin/env bash
# Host-only onboarding regression; requires JDK 17+, Kotlin and cached JUnit 4.13.2.
set -euo pipefail
MODULE=$(cd "$(dirname "$0")/.." && pwd)
ROOT=$(cd "$MODULE/../../../.." && pwd)
source "$ROOT/scripts/android-env.sh"
source "$ROOT/scripts/compile-jvm.sh"
CP=$(python3 - <<'PYTHON'
import os
from pathlib import Path
cache = Path(os.environ.get('GRADLE_USER_HOME', str(Path.home() / '.gradle'))) / 'caches/modules-2/files-2.1'
jars = []
for module in ['junit/junit/4.13.2', 'org.hamcrest/hamcrest-core/1.3']:
    matches = list((cache / module).glob('*/*.jar'))
    if not matches:
        raise SystemExit('Missing cached dependency: ' + module + '; run the Android build first.')
    jars.append(str(matches[0]))
print(':'.join(jars))
PYTHON
)
CLASSES=$(mktemp -d "${TMPDIR:-/tmp}/taku-onboarding-tests.XXXXXX")
trap 'rm -rf "$CLASSES"' EXIT
compile_jvm "$CLASSES" "$CP" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/onboarding/OnboardingRules.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/onboarding/OnboardingDelivery.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/onboarding/OnboardingCompletion.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/onboarding/OnboardingLogin.kt" \
  "$MODULE/android/src/test/java/org/agentos/agent/home/OnboardingRulesTest.kt" \
  "$MODULE/android/src/test/java/org/agentos/agent/home/OnboardingLoginTest.kt" \
  "$MODULE/android/src/test/java/org/agentos/agent/home/OnboardingCompletionTest.kt" \
  "$MODULE/android/src/test/java/org/agentos/agent/home/OnboardingDeliveryTest.kt"
"$JDK/bin/java" -cp "$CLASSES:$CP:$KOTLIN_LIB/kotlin-stdlib.jar" \
  org.junit.runner.JUnitCore org.agentos.agent.home.OnboardingRulesTest org.agentos.agent.home.OnboardingDeliveryTest \
  org.agentos.agent.home.OnboardingLoginTest org.agentos.agent.home.OnboardingCompletionTest

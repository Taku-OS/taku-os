#!/usr/bin/env bash
# Host-only onboarding and setup-gate regression; requires JDK 17+ and Kotlin. JUnit 4.13.2 comes
# from the Gradle cache, or is fetched once into out/host-test-jars and checked against its
# pinned SHA-256 (CI has no Gradle cache).
set -euo pipefail
MODULE=$(cd "$(dirname "$0")/.." && pwd)
ROOT=$(cd "$MODULE/../../../.." && pwd)
source "$ROOT/scripts/android-env.sh"
source "$ROOT/scripts/compile-jvm.sh"
CP=$(python3 - "$ROOT" <<'PYTHON'
import hashlib
import os
import sys
from pathlib import Path
root = Path(sys.argv[1])
sys.path.insert(0, str(root / 'scripts'))
from download_retry import download
cache = Path(os.environ.get('GRADLE_USER_HOME', str(Path.home() / '.gradle'))) / 'caches/modules-2/files-2.1'
pinned = [
    ('junit/junit/4.13.2', 'junit/junit/4.13.2/junit-4.13.2.jar',
     '8e495b634469d64fb8acfa3495a065cbacc8a0fff55ce1e31007be4c16dc57d3'),
    ('org.hamcrest/hamcrest-core/1.3', 'org/hamcrest/hamcrest-core/1.3/hamcrest-core-1.3.jar',
     '66fdef91e9739348df7a096aa384a5685f4e875584cce89386a7a47251c4d8e9'),
]
jars = []
for module, path, digest in pinned:
    cached = [p for p in (cache / module).glob('*/*.jar') if hashlib.sha256(p.read_bytes()).hexdigest() == digest]
    if cached:
        jars.append(str(cached[0]))
        continue
    jar = root / 'out/host-test-jars' / Path(path).name
    if not jar.exists() or hashlib.sha256(jar.read_bytes()).hexdigest() != digest:
        data = download('https://repo.maven.apache.org/maven2/' + path)
        if hashlib.sha256(data).hexdigest() != digest:
            sys.exit(path + ' does not match its pinned SHA-256')
        jar.parent.mkdir(parents=True, exist_ok=True)
        part = jar.with_suffix('.part')
        part.write_bytes(data)
        part.replace(jar)
    jars.append(str(jar))
print(':'.join(jars))
PYTHON
)
CP="$CP:$(python3 "$ROOT/scripts/pinned_json_jar.py")"
CLASSES=$(mktemp -d "${TMPDIR:-/tmp}/taku-onboarding-tests.XXXXXX")
trap 'rm -rf "$CLASSES"' EXIT
compile_jvm "$CLASSES" "$CP" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/onboarding/OnboardingRules.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/onboarding/OnboardingDelivery.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/onboarding/OnboardingCompletion.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/onboarding/OnboardingLogin.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/assistant/HomeAssistantAccess.kt" \
  "$MODULE/android/src/test/java/org/agentos/agent/home/OnboardingRulesTest.kt" \
  "$MODULE/android/src/test/java/org/agentos/agent/home/OnboardingLoginTest.kt" \
  "$MODULE/android/src/test/java/org/agentos/agent/home/OnboardingCompletionTest.kt" \
  "$MODULE/android/src/test/java/org/agentos/agent/home/OnboardingDeliveryTest.kt" \
  "$MODULE/android/src/test/java/org/agentos/agent/home/HomeAssistantSetupTest.kt"
"$JDK/bin/java" -cp "$CLASSES:$CP:$KOTLIN_LIB/kotlin-stdlib.jar" \
  org.junit.runner.JUnitCore org.agentos.agent.home.OnboardingRulesTest org.agentos.agent.home.OnboardingDeliveryTest \
  org.agentos.agent.home.OnboardingLoginTest org.agentos.agent.home.OnboardingCompletionTest \
  org.agentos.agent.home.HomeAssistantSetupTest

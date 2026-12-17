#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")"
scratch="$(mktemp -d "${TMPDIR:-/tmp}/claw-app.XXXXXXXX")"
trap 'rm -rf "$scratch"' EXIT
mkdir -p "$scratch/stubs" "$scratch/test"
json="${TAKU_TEST_JSON_JAR:-$scratch/json.jar}"
if [[ ! -f "$json" ]]; then
    curl -fsSL --retry 2 --max-time 30 -o "$scratch/json.jar" \
        https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar
    json="$scratch/json.jar"
fi
echo "3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed  $json" | shasum -a 256 -c -
android="${ANDROID_HOME:-$HOME/Library/Android/sdk}/platforms/android-36/android.jar"
javac --release 17 -encoding UTF-8 -cp "$android" -d "$scratch/stubs" src/*.java
javac --release 17 -encoding UTF-8 -cp "$json" -d "$scratch/test" \
    src/Works.java src/WebBundle.java src/Publication.java src/GuestPage.java tests/*.java
java -ea -cp "$scratch/test:$json" ai.taku.lab.claw.PublishTest "$scratch"
mkdir "$scratch/share"
java -ea -cp "$scratch/test:$json" ai.taku.lab.claw.DirectShareTest "$scratch/share"
if [[ -n "${CLAW_WEB_FIXTURE:-}" ]]; then
    java -ea -cp "$scratch/test:$json" ai.taku.lab.claw.WebBundleTest "$scratch" "$CLAW_WEB_FIXTURE" ${CLAW_WEB_REPORT:+"$CLAW_WEB_REPORT"}
fi
skill="${TAKU_SITES_SKILL:-}"
if [[ -n "$skill" ]]; then
    python3 -B bundle-sites.py "$skill" "$scratch/skill.zip"
    unzip -q "$scratch/skill.zip" -d "$scratch/skill"
    sites="$scratch/skill/node_modules/@taku/publisher-runtime/dist/sites"
    node --check "$sites/publish.js"
    node tests/upload-test.mjs "$sites"
else
    echo "SKIP transport tests (set TAKU_SITES_SKILL to the standard 0.4.2 skill directory)"
fi

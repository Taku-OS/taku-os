#!/bin/bash
set -euo pipefail
umask 077
cd "$(dirname "$0")"
sdk="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
android="$sdk/platforms/android-36/android.jar"
temp=$(mktemp -d)
trap 'rm -rf "$temp"' EXIT
mkdir -p "$temp/classes" "$temp/media" "$temp/tests"
json="${TAKU_TEST_JSON_JAR:-$temp/json.jar}"
if [ ! -f "$json" ]; then
    curl -fsSL https://repo.maven.apache.org/maven2/org/json/json/20240303/json-20240303.jar -o "$temp/json.jar"
    json="$temp/json.jar"
fi
[ "$(shasum -a 256 "$json" | cut -c1-64)" = 3cf6cd6892e32e2b4c1c39e0f52f5248a2f5b37646fdfbb79a66b46b618414ed ]
javac --release 17 -cp "$json:$android" -d "$temp/classes" ../../../system/assistant/src/org/agentos/assistant/{StickerGrid,StickerMatch,StickerRecents,StickerScreen}.java media/src/ai/taku/lab/stickermedia/*.java tests/*.java \
    ../../../system/assistant/src/org/agentos/assistant/StickerMediaScope.java
java -cp "$temp/classes" org.agentos.assistant.MediaBrokerTest
java -Djava.awt.headless=true -cp "$temp/classes:$json:$android" org.agentos.assistant.RecentsTest
java -cp "$temp/classes:$json:$android" ai.taku.lab.stickermedia.ScopeTest
java -cp "$temp/classes:$json:$android" ai.taku.lab.stickermedia.MediaJobsTest
cp -R media/webview "$temp/media/"
cp tests/*.mjs "$temp/tests/"
cp media/webview/package*.json "$temp"
(cd "$temp" && npm ci --ignore-scripts --no-audit --no-fund && ln -s "$temp/node_modules" media/webview/node_modules && node --test tests/*.test.mjs)
bash build.sh "$temp"

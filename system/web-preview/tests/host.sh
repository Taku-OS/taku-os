#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../../.."
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
scratch=$(cd "$scratch" && pwd -P)
module=system/web-preview
python3 scripts/fetch-host-json.py "$scratch/json.jar"
javac -cp "$scratch/json.jar" --release 17 -Xlint:all -Werror -d "$scratch/classes" \
    "$module/src/org/agentos/webpreview/"{ProjectStore,ProjectUpload,ClawAssets,PreviewAccess}.java \
    "$module/tests/"{ProjectStoreTest,ClawAssetsTest,PreviewAccessTest}.java
java -cp "$scratch/classes:$scratch/json.jar" org.agentos.webpreview.ProjectStoreTest "$scratch/store"
java -Xmx32m -cp "$scratch/classes:$scratch/json.jar" org.agentos.webpreview.ClawAssetsTest "$scratch/claw" "$@"
java -cp "$scratch/classes:$scratch/json.jar" org.agentos.webpreview.PreviewAccessTest "$scratch/access"

# Exercise Assistant's real draft, compaction, receipt and archive paths without private files.
java -Djava.awt.headless=true -Xmx64m -cp "$scratch/classes:$scratch/json.jar" \
    org.agentos.webpreview.ClawAssetsTest --fixtures "$scratch/fixtures"
mkdir "$scratch/code"
cat >"$scratch/code/index.html" <<'HTML'
<!doctype html>
<script type="module">
import * as THREE from '/vendor/three.module.min.js';
import {loadToys} from '/vendor/claw.js';
await loadToys();
</script>
HTML
TAKU_TEST_JSON_JAR="$scratch/json.jar" bash system/assistant/test-claw-web-host.sh \
    "$scratch/fixtures" "$scratch/code" "$scratch/handoff.zip" "$(printf '%064d' 1)"

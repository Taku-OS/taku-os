#!/bin/bash
# Host integration only. Supply a private test set, a diagnostic source folder, and a new local ZIP path.
set -euo pipefail
cd "$(dirname "$0")/../.."
: "${TAKU_TEST_JSON_JAR:?set a local org.json jar}"
[[ $# = 4 && "$4" =~ ^[0-9a-f]{64}$ && ! -e "$3" ]] || { echo 'ASSETS CODE NEW_ZIP MOCK_OWNER_SHA256'; exit 1; }
temp=$(mktemp -d)
trap 'rm -rf "$temp"' EXIT
p=system/assistant/tests/claw-web
javac --release 17 -cp "$TAKU_TEST_JSON_JAR" -d "$temp" "$p"/*.java "$p"/android/graphics/*.java \
  system/assistant/src/org/agentos/assistant/Claw{Web,PreviewShare,Handoff,Document,Identity,Jobs,Compact}.java \
  system/web-preview/src/org/agentos/webpreview/{ClawAssets,ProjectStore,ProjectUpload}.java
claw_web_test() {
  java -ea -Djava.awt.headless=true -Xmx384m -cp "$temp:$TAKU_TEST_JSON_JAR" org.agentos.assistant.ClawWebTest "$temp" "$@"
}
draft_cli() { claw_web_test --draft "$@"; }
reject_draft() {
  local expected=$1
  shift
  if draft_cli "$@" 2>"$temp/error"; then echo "expected $expected"; exit 1; fi
  grep -Fxq "$expected" "$temp/error" || { cat "$temp/error"; exit 1; }
}
ws="$(cd "$temp" && pwd -P)/claw.Test0000"
job=$(draft_cli seed)
reject_draft BAD_WORKSPACE prepare claw.Test0000 "$job" mobile-test
prepare_source() {
  draft_cli prepare "$ws" "$job" mobile-test | python3 -c 'import json,sys; print(json.load(sys.stdin)["source"])'
}
code=$(prepare_source)
[[ -d "$code" && ! -e "$code/index.html" ]]
reject_draft MISSING_ENTRY check-source "$code"
reject_draft INCOMPLETE_SOURCE write "$code" index.html <<'CLAW_EOF'
<script
CLAW_EOF
[[ ! -e "$code/index.html" ]]
draft_cli write "$code" index.html <<'CLAW_EOF'
<!doctype html><meta name="viewport" content="width=device-width">
<script type="module" src="/game.js"></script>
CLAW_END
CLAW_EOF
reject_draft GAME_JS_REQUIRED check-source "$code"
cp "$code/index.html" "$temp/good"
reject_draft INCOMPLETE_SOURCE write "$code" index.html <<'CLAW_EOF'
partial replacement
CLAW_EOF
[[ "$code" = "$(prepare_source)" ]]
cmp "$code/index.html" "$temp/good"
draft_cli write "$code" game.js <<'CLAW_EOF'
import * as THREE from '/vendor/three.module.min.js';
import {loadToys} from '/vendor/claw.js';
const loaded=await loadToys(); // literal $HOME $(false) `false`
CLAW_END
CLAW_EOF
grep -Fq 'literal $HOME $(false) `false`' "$code/game.js"
draft_cli check-source "$code" | grep -q '"sourceReady":true'
[[ ! -e "$ws/tasks.tsv" && ! -e "$ws/models" ]]
echo 'PASS separate commands, empty source, interrupted first write and replacement, resume before models'
claw_web_test "$@"

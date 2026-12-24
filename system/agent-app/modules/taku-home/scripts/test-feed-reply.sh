#!/usr/bin/env bash
# Host-only: the Home's reply-email intent against the automatic reminders card fixture, the reply
# sheet's decisions (ReplyOutcome) and the revision in the Home's action frames. JDK 17+ and Kotlin.
set -euo pipefail
MODULE=$(cd "$(dirname "$0")/.." && pwd)
ROOT=$(cd "$MODULE/../../../.." && pwd)
source "$ROOT/scripts/android-env.sh"
source "$ROOT/scripts/compile-jvm.sh"
OUT="$(mktemp -d "${TMPDIR:-/tmp}/feed-reply.XXXXXX")"
trap 'rm -rf "$OUT"' EXIT
python3 "$ROOT/scripts/fetch-host-json.py" "$OUT/json.jar"
compile_jvm "$OUT/classes" "$OUT/json.jar" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/feed/FeedCard.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/feed/FeedEvents.kt" \
  "$MODULE/android/src/main/java/org/agentos/agent/home/feed/ReplyOutcome.kt" \
  "$MODULE/android/src/test/java/org/agentos/agent/home/feed/FeedReplyIntentTest.kt" \
  "$MODULE/android/src/test/java/org/agentos/agent/home/feed/ReplyOutcomeTest.kt"
FIXTURE="$ROOT/system/agent-app/src/feed/fixtures/connectorFeedCards.json"
for test in FeedReplyIntentTest ReplyOutcomeTest; do
  "$JDK/bin/java" -cp "$OUT/classes:$OUT/json.jar:$KOTLIN_LIB/kotlin-stdlib.jar" "org.agentos.agent.home.feed.$test" "$FIXTURE"
done

#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
task_json="$(python3 scripts/pinned_json_jar.py)"
task_out="$(mktemp -d "${TMPDIR:-/tmp}/taku-yelp-host.XXXXXX")"
trap 'rm -rf "$task_out"' EXIT
mkdir -p "$task_out/classes"
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" --release 17 -cp "$task_json" -d "$task_out/classes" \
 system/assistant/broker/org/agentos/lab/YelpBusinessResults.java \
 system/assistant/broker/org/agentos/lab/TakuBusinessProxy.java \
 system/assistant/broker/org/agentos/lab/PhoneNetwork.java \
 system/assistant/broker/org/agentos/lab/CardMediaPolicy.java \
 system/assistant/broker/org/agentos/lab/PinnedHttpsConnection.java \
 system/assistant/tests/song-gateway/libcore/net/http/*.java \
 system/assistant/broker/org/agentos/lab/RestaurantMetadataResolver.java \
 system/assistant/broker/org/agentos/lab/YelpNearbyLookup.java \
 system/assistant/tests/business-proxy/org/agentos/lab/TakuProxyRelay.java \
 system/assistant/tests/yelp/org/agentos/lab/YelpLookupTest.java
"${JAVA_HOME:+$JAVA_HOME/bin/}java" -ea -cp "$task_out/classes:$task_json" org.agentos.lab.YelpLookupTest

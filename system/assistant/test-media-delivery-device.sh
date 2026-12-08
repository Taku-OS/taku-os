#!/bin/bash
# Run on an explicitly authorized Android device. Does not replace or restart the resident broker.
# The input file contains url/stableId/maxBytes. It stays private and is removed from the device on exit.
# The resulting gallery item/notification remain for inspection; remove only these test outputs afterwards.
set -euo pipefail
cd "$(dirname "$0")/../.."
: "${TAKU_SERIAL:?Set TAKU_SERIAL to the authorized device serial}"
: "${1:?Pass a private JSON file containing the authorized test video URL and stableId}"
source scripts/android-env.sh
task_out="$PWD/out/media-delivery-device"
mkdir -p "$task_out/classes" "$task_out/dex"
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR:system/assistant/out/broker-classes.jar" -d "$task_out/classes" \
 system/assistant/tests/media-delivery/org/agentos/lab/MediaDeliveryDeviceTest.java
"$JDK/bin/jar" --create --file "$task_out/classes.jar" -C "$task_out/classes" .
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --classpath system/assistant/out/broker-classes.jar --output "$task_out/dex" "$task_out/classes.jar"
"$JDK/bin/jar" --create --file "$task_out/test.jar" -C "$task_out/dex" classes.dex
# Refuse to overwrite a previous run's artifacts.
for name in test.jar broker.jar args.json; do
  if "$ADB" -s "$TAKU_SERIAL" shell test -e "/data/local/tmp/taku-media-delivery-$name"; then
    echo "Previous media delivery test artifacts exist; inspect them before retrying." >&2; exit 1
  fi
done
trap '"$ADB" -s "$TAKU_SERIAL" shell rm -f /data/local/tmp/taku-media-delivery-test.jar /data/local/tmp/taku-media-delivery-broker.jar /data/local/tmp/taku-media-delivery-args.json' EXIT
"$ADB" -s "$TAKU_SERIAL" push "$task_out/test.jar" /data/local/tmp/taku-media-delivery-test.jar >/dev/null
"$ADB" -s "$TAKU_SERIAL" push system/assistant/out/task-broker.jar /data/local/tmp/taku-media-delivery-broker.jar >/dev/null
"$ADB" -s "$TAKU_SERIAL" shell 'umask 077; cat > /data/local/tmp/taku-media-delivery-args.json' < "$1"
"$ADB" -s "$TAKU_SERIAL" shell 'CLASSPATH=/data/local/tmp/taku-media-delivery-test.jar:/data/local/tmp/taku-media-delivery-broker.jar app_process /system/bin org.agentos.lab.MediaDeliveryDeviceTest /data/local/tmp/taku-media-delivery-args.json'

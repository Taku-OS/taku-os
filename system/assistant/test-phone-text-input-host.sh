#!/bin/bash
set -euo pipefail
cd "$(dirname "$0")/../.."
source scripts/android-env.sh
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR" -d "$work" \
 system/assistant/tests/phone-input-host/android/view/accessibility/*.java \
 system/assistant/broker/org/agentos/lab/PhoneTextInput.java \
 system/assistant/tests/phone-input-host/org/agentos/lab/PhoneTextInputSelectionTest.java
"$JDK/bin/java" -cp "$work:$ANDROID_JAR" org.agentos.lab.PhoneTextInputSelectionTest
"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR" -d "$work" \
 system/assistant/src/org/agentos/assistant/PhotoLibraryQuery.java \
 system/assistant/src/org/agentos/assistant/PhotosLogic.java \
 system/assistant/src/org/agentos/assistant/PhotosSource.java \
 system/assistant/src/org/agentos/assistant/PhotosStore.java \
 system/assistant/src/org/agentos/assistant/NativeProviderJobs.java \
 system/assistant/src/org/agentos/assistant/NativeAppAccess.java \
 system/assistant/tests/calls/org/agentos/assistant/NativeAppTestDoubles.java \
 system/assistant/src/org/agentos/assistant/PhotoLibraryProvider.java \
 system/assistant/tests/photo-library/PhotoLibraryQueryTest.java \
 system/assistant/tests/photo-library/PhotoLibraryReadWorkersTest.java
"$JDK/bin/java" -cp "$work" org.agentos.assistant.PhotoLibraryQueryTest
"$JDK/bin/java" -cp "$work:$ANDROID_JAR" org.agentos.assistant.PhotoLibraryReadWorkersTest

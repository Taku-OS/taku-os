#!/bin/bash
# Compile small Android stand-ins once. Production Java is compiled unmodified against these.
set -euo pipefail
work="$1"
source ../../scripts/android-env.sh
source ../../scripts/kotlin-env.sh
json=$(python3 -B ../../scripts/pinned_json_jar.py)
python3 - "$work/R.kt" <<'PY'
import sys
from pathlib import Path
from xml.etree import ElementTree
strings = ElementTree.parse('res/values/strings.xml').findall('string')
fields = [f"const val {s.get('name')} = {i}" for i, s in enumerate(strings, 1)]
Path(sys.argv[1]).write_text('package org.agentos.recording\nobject R { object drawable { const val microphone = 90 }\n'
                             'object string {\n' + '\n'.join(fields) + '\n} }\n')
PY
"$KOTLINC" tests/fakes/*.kt \
    ../island/src/com/android/systemui/taku/island/RecordingIndicator.kt \
    ../audio-engine/src/org/agentos/audio/WakePolicy.kt "$work/R.kt" -nowarn -classpath "$json" -jvm-target 17 -include-runtime -d "$work/fakes.jar"
printf '%s' "$work/fakes.jar:$json" > "$work/classpath"

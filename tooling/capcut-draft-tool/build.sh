#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail

tool_dir=$(cd -- "$(dirname -- "$0")" && pwd)
repo_dir=$(cd -- "$tool_dir/../.." && pwd)
source "$repo_dir/scripts/android-env.sh"

out="$tool_dir/out"
mkdir -p "$out"
work_dir=$(mktemp -d "$out/build.XXXXXXXX")
trap 'rm -rf -- "$work_dir"' EXIT
mkdir "$work_dir/classes" "$work_dir/dex"

"$JDK/bin/javac" --release 17 -cp "$ANDROID_JAR" -d "$work_dir/classes" \
  "$tool_dir/src/org/agentos/tools/capcut/CapCutDraftTool.java"
"$JDK/bin/jar" --create --file "$work_dir/classes.jar" -C "$work_dir/classes" .
python3 "$repo_dir/system/assistant/scripts/check-android-api.py" "$ANDROID_JAR" "$work_dir/classes.jar"
"$TOOLS/d8" --min-api 36 --lib "$ANDROID_JAR" --output "$work_dir/dex" "$work_dir/classes.jar"
"$JDK/bin/jar" --create --file "$work_dir/capcut-draft-tool.jar" \
  -C "$work_dir/dex" classes.dex -C "$tool_dir/src" capcut-20.5.0-templates.json
mv -- "$work_dir/capcut-draft-tool.jar" "$out/capcut-draft-tool.jar"
printf '%s\n' "$out/capcut-draft-tool.jar"

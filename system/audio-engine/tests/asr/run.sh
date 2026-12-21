#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
set -eu
: "${ANDROID_SERIAL:?select the test device}"
D=/data/local/tmp/taku-asr-0f8d
sample() {
  date +%s
  adb shell 'dumpsys battery | grep -E "powered:|temperature:|level:|Charge counter:"; dumpsys thermalservice | grep "Thermal Status:"'
}
for kind in "$@"; do
  case "$kind" in
    base|para|sense|aed|ctc|qwen|x|hot) ;;
    *) exit 2 ;;
  esac
  dir=$kind
  if [[ $kind == hot ]]; then dir=x; fi
  sample > "$kind.cost"
  adb shell "cd $D && LD_LIBRARY_PATH=$D CLASSPATH=$D/cli.zip app_process /system/bin org.agentos.audio.BenchKt $kind $dir data" > "$kind.tsv" 2>"$kind.err" &
  job=$!
  while kill -0 "$job" 2>/dev/null; do
    sleep 10
    sample >> "$kind.cost"
  done
  wait "$job"
  python3 ../../tests/asr/score.py "$kind"
done

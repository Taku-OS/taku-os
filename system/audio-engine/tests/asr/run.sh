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
  # Run the guard on-device. A disconnected host must not leave a hot benchmark running.
  adb shell "cd $D || exit 1; LD_LIBRARY_PATH=$D CLASSPATH=$D/cli.zip app_process /system/bin org.agentos.audio.BenchKt $kind $dir data &
    job=\$!
    echo 900 > /proc/\$job/oom_score_adj
    while kill -0 \$job 2>/dev/null; do
      temp=\$(dumpsys battery | awk '/temperature:/ {print \$2}')
      thermal=\$(dumpsys thermalservice | awk '/Thermal Status:/ {print \$3}')
      if [ \"\$temp\" -ge 400 ] || [ \"\$thermal\" -ge 3 ]; then
        echo Thermal stop: \$temp \$thermal >&2
        kill -TERM \$job
        break
      fi
      sleep 10
    done
    wait \$job" > "$kind.tsv" 2>"$kind.err" &
  job=$!
  while kill -0 "$job" 2>/dev/null; do
    sleep 10
    sample >> "$kind.cost"
  done
  wait "$job"
  python3 ../../tests/asr/score.py "$kind"
  grep -q '^VmHWM:' "$kind.tsv"
done

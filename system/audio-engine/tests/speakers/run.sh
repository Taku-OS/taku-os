#!/bin/bash
set -eu
: "${ANDROID_SERIAL:?select test device}"
D=/data/local/tmp/taku-speaker-7
sample() {
  date +%s
  adb shell 'dumpsys battery | grep -E "powered:|temperature:|level:|Charge counter:"; dumpsys thermalservice | grep "Thermal Status:"'
}
for model in "$@"; do
  case $model in cam|base|we|v2) ;; *) exit 2;; esac
  for mode in ${MODES:-0.7 verify}; do
    case $mode in 0.5|0.7|0.8|s0.5|s0.7|verify|cuts) ;; *) exit 2;; esac
    name=${PREFIX:-}$model-$mode
    adb shell dumpsys trust | grep -q 'deviceLocked=0' || { echo LOCKED; exit 1; }
    sample >"$name.cost"
    adb shell "cd $D || exit 1; LD_LIBRARY_PATH=$D CLASSPATH=$D/${DEX:-voice.zip} app_process /system/bin org.agentos.audio.VoiceBenchKt $model.onnx $mode ${FIXTURES:-fixtures} &
    job=\$!
    echo 900 > /proc/\$job/oom_score_adj
    while kill -0 \$job 2>/dev/null; do
      temp=\$(dumpsys battery | awk '/temperature:/ {print \$2}')
      thermal=\$(dumpsys thermalservice | awk '/Thermal Status:/ {print \$3}')
      if [ \"\$temp\" -ge 400 ] || [ \"\$thermal\" -ge 3 ] || ! dumpsys trust | grep -q deviceLocked=0; then
        echo guard-stop >&2
        kill -TERM \$job
        break
      fi
      sleep 8
    done
    wait \$job" >"$name.tsv" 2>"$name.err" &
    job=$!
    while kill -0 "$job" 2>/dev/null; do
        sleep 8
        sample >>"$name.cost"
    done
    wait "$job"
    grep '^VmHWM:' "$name.tsv"
  done
done

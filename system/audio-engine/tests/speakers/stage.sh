#!/bin/bash
# After fetch.sh, from out/bench/speaker on a rooted test device
set -eu
: "${ANDROID_SERIAL:?select test device}"
D=/data/local/tmp/taku-speaker-7
shasum -a 256 -c ../../../tests/speakers/fixtures.sha256
shasum -a 256 -c ../../../tests/speakers/models.sha256
adb shell dumpsys trust | grep -q deviceLocked=0
adb shell 'df -h /data'
adb shell "mkdir -m 700 $D && mkdir $D/fixtures $D/extra $D/models"
adb push voice.zip ../../sdk/lib/arm64-v8a/*.so "$D/"
adb shell "chmod 444 $D/voice.zip"
adb push ../../model-pack/vad "$D/models/"
adb push sherpa-onnx-pyannote-segmentation-3-0/model.onnx "$D/seg.onnx"
adb push 3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx "$D/cam.onnx"
adb push 3dspeaker_speech_eres2net_base_sv_zh-cn_3dspeaker_16k.onnx "$D/base.onnx"
adb push 3dspeaker_speech_eres2netv2_sv_zh-cn_16k-common.onnx "$D/v2.onnx"
adb push wespeaker_zh_cnceleb_resnet34_LM.onnx "$D/we.onnx"
while read -r hash file; do
  case "$file" in
    fixtures/near*) target=extra;;
    *) target=fixtures;;
  esac
  adb push "$file" "$D/$target/"
done < ../../../tests/speakers/fixtures.sha256

#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# Run from out/bench. Keep public data, weights and reports out of git.
set -eu
fetch() {
  if ! test -e "$1"; then
    curl -fLsS --retry 3 "$2" -o "$1.partial"
    mv "$1.partial" "$1"
  fi
  echo "$3  $1" | shasum -a 256 -c -
}
base=https://huggingface.co/datasets/AISHELL/AISHELL-4/resolve/aada72727856313b19d4a030383c426364931dbf/test
fetch L_R003S01C02.flac "$base/wav/L_R003S01C02.flac" 93125b2c8f9f73c042ccd63178d1fec6db2d3047af4078834da7c6c1aa118e72
fetch L_R004S01C01.flac "$base/wav/L_R004S01C01.flac" 3c41b70079fb3220e3e8de4bb5dd1c1c54c33978a7d40d58a00332285dbef613
fetch L_R003S01C02.TextGrid "$base/TextGrid/L_R003S01C02.TextGrid" a7e060c87f76f6ad51ca1bcd6ae7243942757f25bdcbfc9a628c552d03dcbc4c
fetch L_R004S01C01.TextGrid "$base/TextGrid/L_R004S01C01.TextGrid" af20b27dedd78eeb1bd8c0f5ca9219216d6a2a1655a6b3ad5f0ad6a283ae380d
fetch test.parquet https://huggingface.co/datasets/CAiRE/ASCEND/resolve/737e9800ae31be9932ba8464c80366559bd28424/main/test-00000-of-00001.parquet a4c81d2b5ed6124f052089a695972808c16e0ce0c365ec9773c5d1a8fcf043a7
python3 ../../tests/asr/data.py
echo 'd79a20f64662217abac66a103199fb2ef63f26aa8ec95336a7c7b63dd43e6bc3  refs.json' | shasum -a 256 -c -
while read -r hash name; do
  fetch "$name" "https://github.com/k2-fsa/sherpa-onnx/releases/download/asr-models/$name" "$hash"
  tar xf "$name"
done < ../../tests/asr/models.sha256
python3 ../../tests/asr/hotwords.py

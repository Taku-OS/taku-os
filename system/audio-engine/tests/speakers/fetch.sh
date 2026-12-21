#!/bin/bash
# Run from system/audio-engine/out/bench/speaker
set -eu
T=../../../tests/speakers
fetch() {
  if ! test -s "$2"; then
    curl -fsSL --retry 3 "$1" -o "$2.tmp"
    mv "$2.tmp" "$2"
  fi
}
base=https://github.com/k2-fsa/sherpa-onnx/releases/download
while read -r hash file; do
  case "$file" in
    *.onnx) fetch "$base/speaker-recongition-models/$file" "$file";;
    *) fetch "$base/speaker-segmentation-models/sherpa-onnx-pyannote-segmentation-3-0.tar.bz2" "$file";;
  esac
done < "$T/models.sha256"
shasum -a 256 -c "$T/models.sha256"
tar xf seg.tar.bz2
hf=https://huggingface.co/datasets
fetch "$hf/argmaxinc/ali-meetings/resolve/67b7506f0db35d211aca5d0fae7ff946439f1bea/data/test-00000-of-00020.parquet" ali.parquet
echo '6568e322bd58cbe7148f9b43e0c94ea23c91f0c65ae101cfbb5ed65ff5516af3  ali.parquet' | shasum -a 256 -c -
for s in S0002 S0003; do
  fetch "$hf/AISHELL/AISHELL-1/resolve/bbe295d530192a4cd41644b711c9aecd087df653/data_aishell/wav/$s.tar.gz" "$s.tgz"
done
# Reuse the first four downloads from the ASR harness.
(cd ..; sed '/^fetch test.parquet/,$d' ../../tests/asr/fixtures.sh | bash -e)
python3 "$T/data.py"
shasum -a 256 -c "$T/fixtures.sha256"

Sherpa-ONNX bilingual Zipformer keyword spotter (KWS), zh-en-3M-2025-12-20, trained by pkufool (icefall).
Used on the device only, for "Hey Taku" / "嘿 Taku"; nothing is sent anywhere before a keyword hit.
Distributed archive: https://github.com/k2-fsa/sherpa-onnx/releases/tag/kws-models
(sherpa-onnx-kws-zipformer-zh-en-3M-2025-12-20.tar.bz2).

License: Apache License 2.0 (full text: kws-zipformer-APACHE-2.0).
- The ModelScope repository pkufool/icefall-kws-zipformer-zh-en-3M-2025-12-20 declares
  "Apache License 2.0" in its model metadata:
  https://modelscope.cn/models/pkufool/icefall-kws-zipformer-zh-en-3M-2025-12-20
  (ModelScope API: https://modelscope.cn/api/v1/models/pkufool/icefall-kws-zipformer-zh-en-3M-2025-12-20)
- The sherpa-onnx maintainers confirmed that this license covers the whole model directory:
  https://github.com/k2-fsa/sherpa-onnx/issues/3802

The distribution ships only the int8 encoder and joiner, the decoder and tokens.txt
(as kws/encoder.onnx, kws/joiner.onnx, kws/decoder.onnx and kws/tokens.txt).

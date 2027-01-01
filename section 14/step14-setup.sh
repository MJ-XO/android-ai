#!/bin/sh
# Run from the android/ folder. Downloads the library and models for Step 14.
set -eu
S=https://github.com/k2-fsa/sherpa-onnx/releases/download
W=https://github.com/dscripka/openWakeWord/releases/download/v0.5.1
A=app/src/main/assets/models
mkdir -p app/libs "$A"
get() { curl -fL --retry 3 -o "$1" "$2"; echo "$3  $1" | sha256sum -c -; }

get app/libs/sherpa-onnx.aar "$S/v2.0.4/sherpa-onnx-static-link-onnxruntime-2.0.4.aar" 0a8a733aeec4da28f0a22375606ee1c7d8b9c7125babd707a9a0d4e3a3975087
get "$A/melspectrogram.onnx" "$W/melspectrogram.onnx" ba2b0e0f8b7b875369a2c89cb13360ff53bac436f2895cced9f479fa65eb176f
get "$A/embedding_model.onnx" "$W/embedding_model.onnx" 70d164290c1d095d1d4ee149bc5e00543250a7316b59f31d056cff7bd3075c1f
get "$A/wakeword.onnx" "$W/hey_jarvis_v0.1.onnx" 94a13cfe60075b132f6a472e7e462e8123ee70861bc3fb58434a73712ee0d2cb
get "$A/speaker.onnx" "$S/speaker-recongition-models/3dspeaker_speech_eres2netv2_sv_zh-cn_16k-common.onnx" eda0bf86422a9725a3523d5a1d3d75dedf340664e0ba65cfc1c7b2a78b6cf0b5

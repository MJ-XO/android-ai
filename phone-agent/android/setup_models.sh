#!/usr/bin/env bash
# Run from the android/ folder.
# Downloads the sherpa-onnx static-linked AAR (prevents libonnxruntime.so clashes)
# and the required on-device wake-word + speaker-verification models.
set -euo pipefail

S="https://github.com/k2-fsa/sherpa-onnx/releases/download"
W="https://github.com/dscripka/openWakeWord/releases/download/v0.5.1"
A="app/src/main/assets/models"

mkdir -p app/libs "$A"

get() {
    local dest="$1" url="$2" sha="$3"
    echo "==> Downloading $(basename "$dest")"
    curl -fL --retry 3 -o "$dest" "$url"
    echo "$sha  $dest" | sha256sum -c -
}

get app/libs/sherpa-onnx.aar     "$S/v2.0.4/sherpa-onnx-static-link-onnxruntime-2.0.4.aar"     "0a8a733aeec4da28f0a22375606ee1c7d8b9c7125babd707a9a0d4e3a3975087"

get "$A/melspectrogram.onnx"     "$W/melspectrogram.onnx"     "ba2b0e0f8b7b875369a2c89cb13360ff53bac436f2895cced9f479fa65eb176f"

get "$A/embedding_model.onnx"     "$W/embedding_model.onnx"     "70d164290c1d095d1d4ee149bc5e00543250a7316b59f31d056cff7bd3075c1f"

get "$A/wakeword.onnx"     "$W/hey_jarvis_v0.1.onnx"     "94a13cfe60075b132f6a472e7e462e8123ee70861bc3fb58434a73712ee0d2cb"

get "$A/speaker.onnx"     "$S/speaker-recongition-models/3dspeaker_speech_eres2netv2_sv_zh-cn_16k-common.onnx"     "eda0bf86422a9725a3523d5a1d3d75dedf340664e0ba65cfc1c7b2a78b6cf0b5"

cat <<'EOF'

Core models downloaded into android/app/libs and android/app/src/main/assets/models.

Optional on-device external models (push via adb after installing the APK):
  1. Custom AI Voice Cloning (ZipVoice via sherpa-onnx):
     Push encoder.onnx, decoder.onnx, vocoder.onnx, tokens.txt, and espeak-ng-data/ into:
       /sdcard/Android/data/com.user.agent/files/models/tts/zipvoice/
     Then record or import a 5-10s voice sample inside the Phone Agent app!

  2. Offline Neural TTS fallback (Kokoro-82M or Piper):
     Push *.onnx, tokens.txt, espeak-ng-data/ (and voices.bin for Kokoro) into:
       /sdcard/Android/data/com.user.agent/files/models/tts/

  3. Offline Whisper STT fallback (for Hindi/Hinglish or OEMs without on-device STT):
     Push *encoder*.onnx, *decoder*.onnx, *tokens*.txt into:
       /sdcard/Android/data/com.user.agent/files/models/stt/

  4. Optional Tier 3 On-Device LLM (Gemma 4 E2B LiteRT-LM, >= 8 GB RAM):
     Push gemma-4-E2B-it.litertlm into:
       /sdcard/Android/data/com.user.agent/files/
EOF

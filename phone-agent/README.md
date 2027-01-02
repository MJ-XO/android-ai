# Phone Agent (Compiled & Unified Build)

A privacy-first, self-learning Android assistant backed by a lightweight Linux FastAPI gateway over Tailscale Serve.

## Repository Layout
- `android/` — Kotlin Android app (`minSdk = 30`, `targetSdk = 35`, package `com.user.agent`)
- `server/` — Lightweight Python 3.11+ FastAPI gateway (`< 2 GB`, zero local LLMs, SQLite + `sqlite-vec`)

## Quick Start

### 1. Linux Gateway (`server/`)
```bash
cd server
bash deploy/setup_linux.sh
# Add GEMINI_API_KEY to server/.env, then:
sudo systemctl restart phone-agent
tailscale serve status
```

### 2. Android Models & Build (`android/`)
```bash
cd android
bash setup_models.sh
```
Create `android/local.properties` (never commit it):
```properties
sdk.dir=/path/to/Android/Sdk
agent.baseUrl=https://<pc>.<tailnet>.ts.net
agent.sharedSecret=<AGENT_SHARED_SECRET from server/.env>
```
Build and install:
```bash
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### 3. On-Phone Setup & Post-Install Voice Training
1. Open **Settings -> Apps -> Phone Agent -> ⋮ -> Allow restricted settings**, then enable **Accessibility**, **Draw over other apps**, **Notification access**, **Shizuku**, and set **Phone Agent** as your **Default Digital Assistant**.
2. **Owner Voice Recognition (Speaker ID):** Tap **Enroll Owner Voice (3 phrases)** or **Enroll Owner from WAV** in the app so only your voice triggers wake-word commands.
3. **Custom AI Speaking Voice (Zero-Shot Cloning):**
   - Push the optional `sherpa-onnx` ZipVoice ONNX files (`encoder.onnx`, `decoder.onnx`, `vocoder.onnx`, `tokens.txt`, `espeak-ng-data/`) into `/sdcard/Android/data/com.user.agent/files/models/tts/zipvoice/`.
   - In the app, tap **Record Custom AI Voice (6s)** (read the prompt aloud) or **Import Custom AI Voice (.wav)**. The app validates, trims silence, normalizes to 24 kHz mono PCM-16 WAV, and activates the cloned voice immediately.

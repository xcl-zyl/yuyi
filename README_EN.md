# Yuyi (语忆)

<p align="center">
  <strong>Turn your existing Wear OS / Android smartwatch into a privacy-first, all-day AI voice memory assistant</strong><br/>
  Zero Extra Hardware · Zero Self-Hosted Backend · No GMS Required · 100% On-Device Offline ASR & Speaker Voiceprint
</p>

<p align="center">
  <a href="./README.md">简体中文</a> | <b>English</b> | <a href="./PROTOCOL.md">Sync Protocol</a> | <a href="./THIRD_PARTY_NOTICES.md">Third-Party Notices</a>
</p>

<p align="center">
  <img src="./docs/images/hero-banner.png" alt="Yuyi Watch & Phone Showcase" width="100%" />
</p>

> *Note: All preview screens below use fictional sample data for demonstration only.*

---

## Why Yuyi?

Commercial AI wearables (Plaud, Limitless, Omi, etc.) typically require buying dedicated pendant hardware, paying recurring subscriptions, and uploading raw daily audio to third-party servers.

**Yuyi** is a standalone **Watch + Phone** native open-source solution:
- **Zero extra hardware, zero server deployment**: Runs directly on your existing Wear OS / Android watch and Android phone.
- **No Google Play Services (GMS) dependency**: Uses standard **Bluetooth Classic RFCOMM (bidirectional push/pull) + optional LAN TCP turbo**, working across global and Chinese Wear OS / Android watches (tested extensively on Xiaomi Watch 5 eSIM + Xiaomi 14 Pro).
- **Real-device deep sleep battery tuning**: Engineered for dual-chip Wear OS watches (e.g., Snapdragon W5 + low-power MCU). After quiet periods, Yuyi releases both `AudioRecord` and `PARTIAL_WAKE_LOCK` so the watch AP enters true deep sleep—achieving **~2-day battery life with 14 hours/day scheduled recording**.
- **Privacy-first (raw audio stays on your phone)**: Built-in **Silero VAD + SenseVoice multilingual offline ASR + 3D-Speaker Cam++ offline voiceprint** runs 100% on-device via `Sherpa-ONNX`. Only distilled transcripts are sent to your own BYOK LLM (OpenAI, DeepSeek, Gemini, Claude, or local Ollama).
- **Zero-Gradle ultra-fast build**: Pure Java + Android SDK CLI (`aapt2` / `d8` / `apksigner`). Builds both APKs in seconds (`Watch < 1 MB`, `Phone ~11 MB`).

---

## Visual Preview

### Phone Companion App (Timeline · Streaming Memory Chat · Offline Models & Power Settings)
<p align="center">
  <img src="./docs/images/phone-showcase.png" alt="Yuyi Phone App Screens" width="100%" />
</p>

### Watch Standalone App (12 o'clock Status Icon · Deep Sleep Recorder · 7-Day Cache & Sync)
<p align="center">
  <img src="./docs/images/watch-showcase.png" alt="Yuyi Watch App Screens" width="100%" />
</p>

---

## Architecture

```mermaid
flowchart LR
    subgraph W["⌚ Watch App (YuyiWatch)"]
        W1["Manual & Multi-Window Scheduled Recording\n16kHz 24kbps AAC (~10MB/h)"]
        W2["3-Tier Power Modes\nAnti-Noise VAD + True AP Deep Sleep"]
        W3["Local SQLite + 7-Day Safe Retention\n(Deletes only after SHA-256 ACK & expiry)"]
        W1 --> W2 --> W3
    end

    subgraph SYNC["📡 GMS-Free Hybrid Sync"]
        S1["Bluetooth RFCOMM Push/Pull\nChunk Resume + SHA-256 Verification"]
        S2["Same-Wi-Fi LAN TCP Turbo\n30-min Fail Cooldown"]
    end

    subgraph P["📱 Phone App (YuyiPhone)"]
        P1["100% Offline Speech Pipeline (Sherpa-ONNX)\nSilero VAD → SenseVoice ASR → 3D-Speaker Voiceprint"]
        P2["Low-Content Filtering & Auto-Collapse\nSkips <8 meaningful chars · Collapses noise entries"]
        P3["BYOK LLM Analyzer\nOpenAI / DeepSeek / Gemini / Claude / Ollama"]
        P4["Daily Timeline + 24h Rhythm Chart\nSeekable Audio Player + Voiceprint Calibration + RAG Chat"]
        P1 --> P2 --> P3 --> P4
    end

    W3 <--> S1
    W3 <--> S2
    S1 <--> P1
    S2 <--> P1
```

---

## Key Features

### Watch (`watch-app`)
- **Manual & Scheduled Auto Recording**: Flexible daily/weekday time windows (`AlarmManager`), automatically stopping the foreground service outside windows for zero idle drain.
- **3-Tier Power Modes (synced with phone)**:
  - **Deep Sleep (Default)**: Releases `AudioRecord` and `PARTIAL_WAKE_LOCK` after 45s of silence so the watch AP sleeps; wakes briefly every 10s (1.8s sniff) and resumes continuous recording immediately when speech is detected.
  - **Smart VAD**: Zero-clip 2s pre-roll ring buffer + anti-false-trigger ZCR VAD + batched 20-minute sync.
  - **Continuous**: Uninterrupted recording.
- **7-Day Verified Retention**: Compresses to 16kHz 24kbps AAC and only deletes local segments once confirmed by the phone's `SHA-256` ACK and past the retention window.

### Phone (`phone-app`)
- **Offline ASR & Speaker Identification**: One-tap in-app download for `SenseVoice-Small int8` (~226 MB) and `3D-Speaker Cam++` (~27 MB) with dual mirrors. Tap any sentence in a watch recording to enroll/calibrate your own watch-mic voiceprint and relabel historical segments with live progress tracking.
- **Timeline, 24h Rhythm Chart & Auto-Collapse**: Visualizes daily busyness across 24 hours, switches dates automatically at midnight, and automatically collapses low-content/silent segments with one-tap expand/collapse.
- **Streaming Memory Chat (RAG)**: Ask natural-language questions across your multi-day voice timeline and raw transcripts with SSE streaming.
- **Multi-Protocol BYOK**: Supports both `Offline/Cloud ASR + Text LLM` and `Direct Multimodal Audio LLM` across OpenAI, DeepSeek, Gemini, Anthropic Claude, Volcengine Ark, SiliconFlow, OpenRouter, and local Ollama.

---

## Real-Device Battery Benchmark

Tested on **Xiaomi Watch 5 eSIM (930 mAh, Snapdragon W5 dual-chip)** with `08:00–22:00` (14h/day) scheduled recording over **22h 44m** off-charger:

| Metric (22.7h off-charger) | Always-On Listening | Yuyi `v2.2.0` Deep Sleep | Improvement |
| :--- | :---: | :---: | :---: |
| **Total Battery Drain** | 75% (~693 mAh) | **42% (~386 mAh, 58% left)** | **-44% drain (~2 days/charge)** |
| **System Deep Doze** | Minimal during daytime | **20h 09m (88.7%)** | **True AP deep sleep** |
| **App WakeLock / Mic Active** | 13h 36m / 13h 40m | **4h 16m / 4h 32m** | **-68%** |
| **Watch Wi-Fi Active** | 7h 25m (33%) | **1h 37m (7.1%)** | **-78% radio overhead** |

---

## Build From Source (Zero Gradle)

### Prerequisites
- **JDK 11+** (OpenJDK 17 recommended)
- **Android SDK** with `build-tools;34.0.0` and `platforms;android-34`
- `zip` and `keytool`

### Build Both APKs
```bash
git clone https://github.com/xcl-zyl/yuyi.git yuyi
cd yuyi

# Optional if SDK is in a custom path:
# export ANDROID_HOME=/path/to/android-sdk

bash build-all.sh
```
Outputs:
- `watch-app/YuyiWatch.apk`
- `phone-app/YuyiPhone.apk`

Install via ADB:
```bash
adb -s <PHONE_SERIAL> install -r phone-app/YuyiPhone.apk
adb -s <WATCH_SERIAL> install -r watch-app/YuyiWatch.apk
```

> Local debug keystores (`debug-watch.keystore` / `debug-phone.keystore`) are auto-generated and git-ignored. For release signing, export `YUYI_KEYSTORE`, `YUYI_STORE_PASS`, `YUYI_KEY_PASS`, and `YUYI_KEY_ALIAS`.

---

## License

Released under the [MIT License](./LICENSE). See [THIRD_PARTY_NOTICES.md](./THIRD_PARTY_NOTICES.md) for bundled open-source libraries and model attributions.

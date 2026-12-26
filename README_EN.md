# Yuyi (语忆)

[简体中文](./README.md) | [English](./README_EN.md) | [Sync Protocol](./PROTOCOL.md) | [Third-Party Notices](./THIRD_PARTY_NOTICES.md)

A standalone **Wear OS / Android Smartwatch + Android Phone** voice logger and personal memory assistant.

I built Yuyi because I already wear a smartwatch every day and didn't want to carry an extra AI pendant (like Plaud or Omi), pay monthly transcription subscriptions, or upload raw daily audio to third-party servers. The watch handles low-power recording and 7-day local buffering; the phone syncs audio over standard Bluetooth/LAN, runs offline speech-to-text and speaker identification locally, and sends only distilled transcripts to your own LLM to build a searchable daily timeline.

Current versions: Watch `v2.2.0` / Phone `v2.4.0`

---

## Screenshots

> *All preview screens use fictional sample conversations. Layout and color tokens match the actual source code.*

### Phone Companion App (`YuyiPhone`)
![YuyiPhone Preview](./docs/images/phone-showcase.png)

### Watch Standalone App (`YuyiWatch`, 3 swipeable pages)
![YuyiWatch Preview](./docs/images/watch-showcase.png)

---

## What It Does

### Watch (`watch-app`)
- **Manual + Scheduled Auto Recording**: Configure daily or weekday recording windows (e.g., `08:00–22:00`) via `AlarmManager`. When scheduled auto-recording is enabled, outside active windows (once pending files finish syncing) it keeps an idle foreground service shell (so Android 14 does not silence next-day scheduled mic capture) while completely releasing `AudioRecord`, sniff alarms, and wake locks so the watch AP sleeps; manual-only mode exits the foreground service cleanly after sync.
- **3 Power Modes** (synced between watch page 3 and phone settings) & **3 Pickup Sensitivity Levels** (local toggle on watch page 3: `Standard / High [default] / Max`):
  - **Deep Sleep (Default)**: After 60s of silence, releases both `AudioRecord` and `PARTIAL_WAKE_LOCK` so the watch AP sleeps; wakes briefly every 10s (~2.8s audio check) and resumes continuous recording when speech is detected.
  - **Smart VAD**: Keeps a ~2.5s pre-roll ring buffer (to reduce clipped openings) with anti-false-trigger ZCR VAD and 20-minute batched syncing.
  - **Continuous**: Uninterrupted chunked recording.
- **7-Day Verified Local Cache**: Compresses audio to 16kHz / 24kbps AAC (~10 MB/hour). Files are deleted on-watch only after receiving a `SHA-256`-verified `CHUNK_ACK` from the phone and passing the retention window (7 days by default). If free watch storage drops below `200 MB`, already-synced chunks are pruned oldest-first; unsynced recordings are never deleted.
- **No GMS Required**: Uses standard Bluetooth Classic RFCOMM directly with system-bonded devices (no extra in-app pairing; both listeners enforce `BOND_BONDED` checks), plus transparent **AES-256-GCM encrypted LAN TCP acceleration** using a one-time random key negotiated over Bluetooth (with a 30-minute cooldown on failure).
- **Watchface Status Indicator**: Uses AndroidX `OngoingActivity` at the 12 o'clock position (blue mic while recording, neutral mic while syncing, hidden when idle/sleeping).

### Phone (`phone-app`)
- **On-Device Offline ASR (Default)**: Bundles `Sherpa-ONNX` + `Silero VAD` and downloads `SenseVoice-Small int8` (~226 MB) in-app on first setup so raw audio never leaves your phone. Cloud ASR and direct multimodal audio LLMs are also supported.
- **On-Device Speaker Voiceprint ("Me" vs "Others")**: Optional in-app download of Alibaba `3D-Speaker Cam++` (~27 MB). You can enroll via phone mic or tap any sentence in a synced watch recording ("This is me") to calibrate against the watch microphone and batch-relabel history.
- **Daily Timeline + 24h Rhythm Chart**: Auto-rolls over at midnight, renders a 24-hour busy/idle bar chart, skips ultra-short noise clips (`<8` meaningful chars), and auto-collapses low-content entries in both Timeline and Voice Memos tabs with one-tap expand.
- **Streaming Memory Q&A (RAG)**: Ask questions across multi-day timelines and transcripts with SSE streaming and clickable audio reference chips.
- **Bring Your Own Key (BYOK)**: Supports OpenAI-compatible APIs, native Google Gemini, native Anthropic Claude, and local Ollama.

---

## Architecture

```mermaid
flowchart LR
    subgraph Watch["Watch App (YuyiWatch)"]
        W1["Manual / Scheduled\n16kHz 24kbps AAC"] --> W2["Anti-Noise VAD &\nAP Deep Sleep"] --> W3["Local SQLite\n7-Day Safe Cache"]
    end

    subgraph Sync["GMS-Free Sync"]
        S1["Bluetooth RFCOMM Push/Pull\nBOND_BONDED + Bound ACK"]
        S2["Encrypted LAN TCP Turbo\nAES-256-GCM / 30-min Cooldown"]
    end

    subgraph Phone["Phone App (YuyiPhone)"]
        P1["Offline Pipeline (Sherpa-ONNX)\nSilero VAD → SenseVoice → 3D-Speaker"] --> P2["Low-Content Filter &\nUI Auto-Collapse"] --> P3["BYOK LLM\nTimeline & RAG Chat"]
    end

    W3 <--> S1 <--> P1
    W3 <--> S2 <--> P1
```

---

## Battery Benchmark (Xiaomi Watch 5 eSIM)

Test setup: **Xiaomi Watch 5 eSIM (930 mAh, Snapdragon W5 dual-chip)** + **Xiaomi 14 Pro (HyperOS)**, scheduled `08:00–22:00` (14h/day).

Baseline context: **without Yuyi, this watch drains under 20% per day** because the Snapdragon W5 AP stays mostly suspended while the low-power MCU handles the watchface and sensors. Third-party Wear OS apps cannot run custom VAD on the MCU, so any background recording will draw more power than pure idle.

Comparing `dumpsys batterystats` over ~22.7h off-charger:

| Metric (~22.7h off-charger) | Earlier Always-Listening Build | Current `v2.2.0` Deep Sleep |
| :--- | :---: | :---: |
| **Total Drain (930 mAh)** | 75% (~693 mAh) | **42% (~386 mAh, 58% left)** |
| **System Deep Doze** | Minimal during daytime | **20h 09m (88.7%)** |
| **App WakeLock / Mic Active** | 13h 36m / 13h 40m | **4h 16m / 4h 32m** |
| **App CPU Time** | 37m (originally 1h25m) | **15m 15s** |
| **Watch Wi-Fi Active** | 7h 25m (33%) | **1h 37m (7.1%)** |

On the phone side (7.5h background run, 12.9 MB synced over BT + local SenseVoice & voiceprint inference), Yuyi held only `0.4s` of wake locks in total.

---

## Known Limitations & Tradeoffs

1. **Deep Sleep wake latency**: After >60s of silence, the first **2–8 seconds** of a new sudden conversation may be clipped while the watch wakes from deep sleep. Switch to **Smart VAD** mode if you need a ~2.5s pre-roll to reduce clipped openings (at higher battery usage).
2. **Tested hardware**: Extensively field-tested on **Xiaomi Watch 5 eSIM + Xiaomi 14 Pro**. Other Wear OS / Android watches should work since only standard Android and Bluetooth RFCOMM APIs are used, though vendor background-kill policies vary.
3. **ABI support**: Only `arm64-v8a` (`libsherpa-onnx-jni.so`) is currently bundled for the phone app.
4. **No Apple Watch / iOS**: watchOS does not permit persistent third-party background audio capture.
5. **Android 14 background mic restriction**: After reinstalling or rebooting the watch, open the watch app once in the foreground so Android 14 grants `FOREGROUND_SERVICE_TYPE_MICROPHONE` eligibility.

---

## Build From Source (No Gradle)

Both apps compile directly with `javac` and Android SDK CLI tools (`aapt2`, `d8`, `zipalign`, `apksigner`) in ~15 seconds.

### Requirements
- **JDK 11+** (OpenJDK 17 recommended)
- **Android SDK** with `build-tools;34.0.0` and `platforms;android-34`
- `zip`, `keytool`

### Build & Install

```bash
git clone https://github.com/xcl-zyl/yuyi.git
cd yuyi

# Optional if SDK isn't auto-detected:
# export ANDROID_HOME=/path/to/android-sdk

bash build-all.sh

# Pair watch & phone in system Bluetooth first, then install:
adb -s <PHONE_SERIAL> install -r phone-app/YuyiPhone.apk
adb -s <WATCH_SERIAL> install -r watch-app/YuyiWatch.apk
```

> Local debug keystores (`debug-watch.keystore` / `debug-phone.keystore`) are auto-generated and git-ignored. Set `YUYI_KEYSTORE`, `YUYI_STORE_PASS`, `YUYI_KEY_PASS`, and `YUYI_KEY_ALIAS` for release signing.

### First-Time Setup Notes
- **Watch**: Grant microphone, notification, and nearby-devices permissions; swipe to **Page 3 (Sync & Storage)** and enable "Ignore battery optimizations".
- **Phone**: Grant nearby-devices and notification permissions. On aggressive Android ROMs (HyperOS / MIUI / ColorOS / HarmonyOS), enable **Auto-start** and set Battery Saver to **No restrictions** for Yuyi.
- **Models**: Open Phone **Settings** → download offline `SenseVoice` (~226 MB), optionally download `3D-Speaker Cam++` (~27 MB), and enter your LLM API key (or local Ollama URL).

---

## FAQ

**Q: Why doesn't the watch upload immediately after every short sentence?**
While recording on battery, the watch batches uploads (5 chunks, 1.5 MB, or 20 minutes) to avoid constant Bluetooth/Wi-Fi radio wakeups. Tap the watch status pill on the phone ("Sync now") or the button on Watch Page 3 to force an immediate sync.

**Q: What if in-app offline model download is slow or blocked?**
The downloader tries `hf-mirror.com` first and falls back to HuggingFace / GitHub (saving under app-private `files/asr_models/sensevoice/`). You can also push the files manually to `/sdcard/Android/data/com.yaling.yuyi.phone/files/` (both paths are auto-detected): `model.int8.onnx` and `tokens.txt` (SenseVoice ASR), plus optional `3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx` (3D-Speaker voiceprint).

**Q: Where does my audio data go?**
Raw audio, offline transcripts, and voiceprint embeddings stay in your phone's local app storage and SQLite database; there is no developer-operated backend or telemetry. Settings separate **Auto local offline transcription** (ON by default) from **Auto cloud AI summary** (OFF by default), and each mode stores its own API key without silent reuse. Data is only sent to the endpoint you configure when you enable auto cloud summaries or manually trigger analysis/chat: the default **Offline ASR + Text LLM** mode sends only transcript text, whereas switching to **Cloud ASR** or **Multimodal Direct Audio** uploads audio clips to your configured provider (or stay fully offline with local Ollama).

---

## License

[MIT License](./LICENSE). See [THIRD_PARTY_NOTICES.md](./THIRD_PARTY_NOTICES.md) for bundled library and model licenses.

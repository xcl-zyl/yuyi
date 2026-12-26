# Yuyi 语忆

[简体中文](./README.md) · [Download latest release](https://github.com/xcl-zyl/yuyi/releases/latest) · [Sync protocol](./PROTOCOL.md) · [Third-party notices](./THIRD_PARTY_NOTICES.md)

Turn an Android smartwatch into a personal voice memory device: the watch records and buffers audio independently; the phone handles offline transcription and speaker matching, with optional AI timeline and Q&A via your own model—no extra hardware required. Phone `v2.4.0` · Watch `v2.2.0`.

## Why I built Yuyi

In the AI era, personal data is the real foundation. Capturing everyday life on video is still impractical for most of us, whereas audio can be recorded naturally with the smartwatch already on your wrist. I built Yuyi to turn an existing watch into a personal memory archive: the watch stores audio locally first, and once synced, your phone handles offline transcription and speaker matching—keeping your daily experiences in your own hands.

More than a recorder, I wanted it to be a personal memory companion. After a work presentation or meeting, you can replay it to see what could have gone better; after a misunderstanding or disagreement with a partner, you can revisit the conversation calmly to find the root cause and work through it. Over time, these records let you reflect, iterate on yourself, and build a memory archive that truly belongs to you.

Those are just two examples from work and daily life. How else to use it is up to all of you to explore—beyond reflection and growth, it may also quietly capture moments worth cherishing and voices you will be glad to hear again years later.

**Try a short recording and play it back on your phone before relying on Yuyi.** For an important meeting, choose Continuous. The default Deep Sleep mode periodically turns off the microphone and can miss the opening words or an entire short remark.

## Where your data goes

Automatic local transcription is on by default. Automatic cloud analysis is off. For offline transcription alone, download SenseVoice and keep the defaults. Tell people before recording and get their consent. Check what you have permission to share before sending audio or transcripts elsewhere.

| Action | Data used |
| --- | --- |
| Record and transcribe locally | The watch stores audio and transfers it to the phone. Transcription and optional voiceprint matching run on the phone. Models can be downloaded or imported manually. |
| Generate a timeline after local transcription | The text model may receive a full clip transcript, timestamps, speaker labels and markers. This step sends no audio. |
| Use cloud transcription or a multimodal audio model | The selected service receives audio clips for analysis. Cloud transcripts may then go to the text model. |
| Generate a daily overview | If configured, the text model receives event titles, times and summaries for the day. This can also happen after multimodal analysis. |
| Ask a question | The chat model receives the question, retrieved events or transcript excerpts, and some recent conversation history. It shares the text model configuration by default. You can configure it separately. |

Manual analysis, AI summary refreshes and questions can call your configured services even when automatic cloud analysis is off. Check the endpoint and model before use. Providers may charge for requests. If you run a model on another computer, your phone still needs a network connection to that computer.

## Interface previews

These illustrations use fictional conversations. Controls, colors and layout may differ by device or build.

![Phone previews showing the journal, chat and settings](./docs/images/phone-showcase.png)

![Watch previews showing recording, scheduling and sync settings](./docs/images/watch-showcase.png)

## Choose a recording mode

On the watch, start or stop on page 1, set a schedule on page 2, and open Sync & Storage (同步与存储) on page 3 to adjust power mode and sensitivity or sync manually. Scheduling is off by default. Use the phone to set multiple windows for every day, weekdays or weekends.

| Mode | Microphone behavior | When to use it |
| --- | --- | --- |
| Deep Sleep (深度省电, default) | Turns the microphone off after sustained quiet, then wakes briefly to check for speech. Speech between checks may be lost. | Everyday use when gaps are acceptable |
| Smart VAD (语音省电) | Keeps listening and buffers about 2.5 seconds before a speech trigger. Quiet or short remarks may still be missed. | When the first few words matter |
| Continuous (全程录) | Records consecutive clips without skipping silence. Usually uses more power and storage. | Meetings and interviews |

In Deep Sleep, after speech stops, the recorder waits about 20 seconds before closing an active clip. It then starts a fresh idle counter of about 60 seconds. Once asleep, it requests a wake-up about 10 seconds later and checks audio for about 2.8 seconds, longer if it detects possible speech. [Android can delay alarms](https://developer.android.com/reference/android/app/AlarmManager), so the time between checks and the length of missed audio can vary.

Power mode syncs between the two devices. Sensitivity is set on the watch only, with Standard, High (default) and Max settings. Low battery, microphone contention and system restrictions can interrupt recording. A foreground service notification may remain visible between scheduled windows. The system and watch face control how the status icon appears.

## Sync and retention

- Pair the devices in system Bluetooth settings. Yuyi uses Bluetooth Classic RFCOMM for watch pushes and phone pulls without the Google Wearable Data Layer.
- When the transfer queue reaches 450 KiB and the local network is available, Yuyi can try an AES-256-GCM encrypted LAN transfer. If that fails, it falls back to Bluetooth and pauses LAN retries for about 30 minutes.
- Default audio is mono AAC at 16 kHz with a target bitrate of 24 kbps, about 11 MB per hour of continuous audio.
- **Seven days is the default retention period for synced audio on the watch.** The watch cleans up expired copies after the phone confirms receipt and file integrity. Below 200 MiB of free space, the oldest confirmed copies may be removed earlier. Automatic cleanup selects only confirmed uploads. This setting does not control copies on the phone.

## Requirements and installation

Both apps require Android 8.0 (API 26) or later. The watch must support APK installation, a microphone and Bluetooth Classic RFCOMM. The phone package includes native libraries for `arm64-v8a` only. Long-term use has been documented on a Xiaomi Watch 5 eSIM paired with a Xiaomi 14 Pro running HyperOS. Installation, scheduling and background behavior on other watches remain unverified. There is no iOS or watchOS client.

### Install from Releases

Download `YuyiPhone-v2.4.0-arm64-v8a.apk` and `YuyiWatch-v2.2.0.apk` from [GitHub Releases](https://github.com/xcl-zyl/yuyi/releases/latest) (checksums are in `SHA256SUMS.txt`). You can sideload the phone APK directly, or install both apps over [ADB (Platform-Tools)](https://developer.android.com/tools/adb) after enabling debugging on each device:

```bash
adb devices
adb -s PHONE_SERIAL install -r YuyiPhone-v2.4.0-arm64-v8a.apk
adb -s WATCH_SERIAL install -r YuyiWatch-v2.2.0.apk
```

### Build from source

The Bash scripts call Android SDK tools directly without Gradle. Use JDK 17, Git, Bash, `zip`, `unzip` and the Android SDK with `platforms;android-34` and `build-tools;34.0.0`. For ADB installation, add [Platform-Tools](https://developer.android.com/tools/adb). Use a project path without spaces.

```bash
git clone https://github.com/xcl-zyl/yuyi.git
cd yuyi
# Set ANDROID_HOME first if the scripts cannot find the SDK.
bash build-all.sh
bash run-tests.sh
```

The scripts generate local debug keystores by default. Keep them for future upgrades. For custom signing, set `YUYI_KEYSTORE`, `YUYI_STORE_PASS`, `YUYI_KEY_PASS` and `YUYI_KEY_ALIAS`. Keep signing files and credentials out of version control.

Enable debugging on each device and authorize your computer. Check that both devices appear in `adb devices`, then replace the two serial numbers below.

```bash
adb devices
adb -s PHONE_SERIAL install -r phone-app/YuyiPhone.apk
adb -s WATCH_SERIAL install -r watch-app/YuyiWatch.apk
```

### Make your first recording

1. Open Yuyi on both devices and grant nearby device and notification permissions when prompted. The watch needs microphone access. The phone also needs it to enroll a voiceprint.
2. On the phone, select on-device transcription (手机内置离线) in Settings and download SenseVoice (about 226 MB). Wait for the ready status.
3. Record a few complete sentences on the watch. Stop, then tap 立即同步手机 on page 3. For offline transcription alone, switch to Voice Memos (手记 → 语音备忘录) to read the transcript (tap to expand longer clips) and play back the audio; generating the Daily Timeline requires configuring a text or multimodal model and running analysis.
4. To distinguish your speech from others, download 3D-Speaker Cam++ (about 27 MB) and read aloud for 6–12 seconds. You can add samples by selecting 这句是我说的 on a timestamped sentence in an expanded timeline entry. Relabel a single clip or today's recordings. Speaker labels can be wrong.
5. For AI timelines or chat, choose a preset under 文本总结模型. Check the endpoint, current model ID and API key, then test and save. Yuyi implements OpenAI-compatible, Gemini and Anthropic interfaces. Preset names may go out of date. Skip this step if you only need offline transcription.

## Find and replay a conversation

The journal groups recordings by date. A 24-hour chart estimates speech activity in half-hour intervals from speech duration, sound levels and other signals. Quiet work and periods without recordings can both look idle. Expand collapsed entries to check short or apparently silent clips.

With a chat model configured, try asking “What did I agree to do yesterday?” Yuyi retrieves a selection of timeline events and transcript excerpts. If playback links appear under the answer, tap a timestamp to hear the original audio. Retrieval can miss details, so check the recording for important decisions.

## Battery observations

On a Xiaomi Watch 5 eSIM paired with a Xiaomi 14 Pro, recording was scheduled from 08:00 to 22:00. In one Deep Sleep run, the watch came off the charger at 23:15 at 100% and had 58% left at 21:58 the next day. The microphone was active for about 4 hours 32 minutes over those 22 hours 43 minutes.

| Observed over about 22.7 hours | Earlier always-listening build | Deep Sleep build |
| --- | ---: | ---: |
| Watch battery drop | 75 percentage points | 42 percentage points |
| Yuyi wake lock held | 13 h 36 min | 4 h 16 min |
| Microphone active | 13 h 40 min | 4 h 32 min |

These are personal observations. Speech, background noise, connectivity and device settings can change the results. The 14-hour schedule specifies when recording is enabled. Actual microphone use varies.

## FAQ

### Why hasn't my recording arrived?

The watch batches uploads. When a clip closes, it may attempt a sync if charging, if at least five clips or about 1.5 MB are pending, or if 20 minutes have passed since the last successful sync. Retry delays can affect timing.

Try 立即同步手机 on watch page 3 or tap the watch status in the phone journal and select 立即从手表拉取同步. If sync only fails with the screen off, check phone auto-start and background battery settings, plus 后台保活 on watch page 3.

### Why didn't a scheduled recording start?

Check the schedule, day of the week, microphone permission, battery level and alarm access. After a reboot or update, open Yuyi on the watch and make a short test recording. Android 14 and later [restrict starting microphone foreground services from the background](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start). Device policies vary.

### Can I install the offline models manually?

Place the files under `/sdcard/Android/data/com.yaling.yuyi.phone/files/` or its `asr_models/sensevoice/` subdirectory. Keep the two SenseVoice files together. Check model status in Settings.

- SenseVoice needs `model.int8.onnx` and `tokens.txt`. The downloader tries hf-mirror.com and then Hugging Face.
- The optional voiceprint model is `3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx`. The downloader tries hf-mirror.com and then GitHub.

### Is a local Ollama URL enough?

The app requires a nonempty endpoint, model name and API key. Use a phone-accessible URL ending in `/v1` and an installed model name. For the [local Ollama compatibility interface](https://docs.ollama.com/api/openai-compatibility) without authentication, enter `ollama` as a placeholder key. If your server requires authentication, use its configured credentials.

## License

Project code is available under the [MIT License](./LICENSE). See [third-party notices](./THIRD_PARTY_NOTICES.md) for bundled components and separately downloaded models.

# Third-Party Notices & Open-Source Attributions

**Yuyi (语忆)** builds upon the following open-source libraries and models:

1. **sherpa-onnx (`k2-fsa/sherpa-onnx`)**
   - License: Apache License 2.0
   - Repository: https://github.com/k2-fsa/sherpa-onnx
   - Bundled components: `phone-app/libs/sherpa-onnx.jar`, `phone-app/jniLibs/arm64-v8a/libsherpa-onnx-jni.so`

2. **Silero VAD (`snakers4/silero-vad`)**
   - License: MIT License
   - Repository: https://github.com/snakers4/silero-vad
   - Bundled component: `phone-app/res/raw/silero_vad_int8.onnx`

3. **SenseVoice-Small Multilingual ASR (Downloaded on-device at runtime)**
   - Upstream: FunAudioLLM / Alibaba Tongyi Speech Team (`FunAudioLLM/SenseVoice`)
   - License: Apache License 2.0 (model weights subject to upstream license)
   - Packaged ONNX mirror: `csukuangfj/sherpa-onnx-sense-voice-zh-en-ja-ko-yue-int8-2025-09-09`

4. **3D-Speaker Cam++ Chinese Voiceprint Model (Downloaded on-device at runtime)**
   - Upstream: Alibaba DAMO Academy / `modelscope/3D-Speaker`
   - License: Apache License 2.0
   - Model file: `3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx`

5. **AndroidX Wear Ongoing & Core Libraries**
   - License: Apache License 2.0
   - Bundled components: `watch-app/libs/wear-ongoing.jar`, `core.jar`, `versionedparcelable.jar`, `collection-1.0.0.jar`, `annotation-1.1.0.jar`

6. **Kotlin Standard Library**
   - License: Apache License 2.0
   - Bundled component: `phone-app/libs/kotlin-stdlib.jar`

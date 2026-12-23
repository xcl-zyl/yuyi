# 语忆 · Yuyi

<p align="center">
  <strong>把你手腕上现成的安卓 / Wear OS 手表，变成全天候、隐私优先的开源 AI 语音记忆助手</strong><br/>
  零额外吊坠硬件 · 零自建服务器 · 无需 Google Play 服务 · 手机端 100% 离线转写与声纹识别
</p>

<p align="center">
  <b>简体中文</b> | <a href="./README_EN.md">English</a> | <a href="./PROTOCOL.md">通信协议</a> | <a href="./THIRD_PARTY_NOTICES.md">开源许可与致谢</a>
</p>

<p align="center">
  <img src="./docs/images/hero-banner.png" alt="语忆 Yuyi 双端全景展示" width="100%" />
</p>

> *注：以上及下方界面预览均采用虚构演示数据生成，不含任何真实个人录音。*

---

## 为什么做「语忆」？

市面上的 AI 随身录音设备（Plaud / Limitless / Omi 等）往往需要额外购买专用硬件、按月订阅云服务，还要把全天原始录音上传到第三方云端。

**语忆 (Yuyi)** 是一套完全解耦的**手表端 + 手机端**原生开源方案：
- **零额外硬件、零后端部署**：不需要焊板子买吊坠，也不需要搭 Docker 服务器。一块现成的 Wear OS / 安卓手表 + 一部安卓手机即可跑通全天闭环。
- **彻底摆脱 GMS 限制**：不依赖 Google Wearable Data Layer API，使用自研**标准蓝牙 RFCOMM（双向推拉）+ 局域网 TCP 加速**，国行小米手表（Xiaomi Watch 5 等）、OPPO、三星等 Wear OS / 安卓手表通吃。
- **双芯真机实测调教的深度省电**：不是停留在 Demo 阶段的常驻录音，深度适配 Android 14 前台服务与高通 W5 双芯手表休眠机制——安静后真正释放 `AudioRecord` 与 `PARTIAL_WAKE_LOCK`，实测**每天定时 14 小时录音仍可轻松两天一充**。
- **隐私优先（原声绝不出手机）**：手机端直接内置 **Silero VAD + SenseVoice（离线中文/多语 ASR）+ 3D-Speaker Cam++（离线声纹识别）**，自动区分「我」与「对方」，只有提炼出的文字才按需发送给你自己配置的任意大模型（BYOK，甚至本地 Ollama）。
- **极简零 Gradle 编译**：纯原生 Java + Android SDK 命令行工具链（`aapt2` / `d8` / `apksigner`），几秒钟即可从源码编出双端 APK（手表端 < 1 MB，手机端 ~11 MB）。

---

## 界面预览

### 📱 手机端（手记时间线 · AI 记忆对话 · 离线模型与省电设置）
<p align="center">
  <img src="./docs/images/phone-showcase.png" alt="语忆手机端三核心界面展示" width="100%" />
</p>

### ⌚ 手表端（表盘 12 点常驻图标 · 深度省电主界面 · 7 天缓存与同步）
<p align="center">
  <img src="./docs/images/watch-showcase.png" alt="语忆手表端三屏展示" width="100%" />
</p>

---

## 系统架构

```mermaid
flowchart LR
    subgraph W["⌚ 手表端 YuyiWatch (Wear OS / Android)"]
        W1["手动 / 定时自动录音\n16kHz 24kbps AAC (~10MB/h)"]
        W2["三档省电引擎\n抗误触发 VAD + AP 深度休眠"]
        W3["本地 SQLite + 7天安全缓存\n(仅已同步+超期才清理)"]
        W1 --> W2 --> W3
    end

    subgraph SYNC["📡 免 GMS 混合同步通道"]
        S1["Bluetooth RFCOMM 双向推拉\n断点续传 + SHA-256 校验"]
        S2["同 Wi-Fi 局域网 TCP 极速通道\n失败自动冷却 30 分钟"]
    end

    subgraph P["📱 手机端 YuyiPhone (Android arm64-v8a)"]
        P1["100% 离线语音管线 (Sherpa-ONNX)\nSilero VAD → SenseVoice ASR → 3D-Speaker 声纹"]
        P2["低价值过滤 + 自动折叠\n有效字数 <8 跳过 · 双列表自动收起杂音片段"]
        P3["自定义大模型分析 (BYOK)\nOpenAI / DeepSeek / Gemini / Claude / Ollama"]
        P4["手记时间线 + 24h 节律图\n原声拖动播放 + 声纹一键校准 + RAG 记忆问答"]
        P1 --> P2 --> P3 --> P4
    end

    W3 <--> S1
    W3 <--> S2
    S1 <--> P1
    S2 <--> P1
```

---

## 核心特性一览

### ⌚ 手表端 (`watch-app`)
- **手动 + 多时段定时自动录音**：自由设定每日/工作日定时开关（如 `09:00–21:00`），通过 `AlarmManager` 精准唤醒，定时窗口外自动退出前台服务做到 **0 唤醒锁待机**。
- **三档省电模式（手表/手机双向同步）**：
  - **深度省电（默认）**：人声静默 45 秒后释放 `AudioRecord` 与 `PARTIAL_WAKE_LOCK`，让手表 AP 主芯片进入深度休眠，每 10 秒短暂嗅探 1.8 秒，检测到说话立刻切回连续录制。
  - **语音省电**：保持 2 秒前置环形缓冲（0 漏字）+ 抗误触发人声过零率 VAD + 20 分钟批量同步。
  - **全程连续录**：无损连续分片录制。
- **7 天防丢存储与安全清理**：16kHz / 24kbps AAC 高效压缩，本地至少稳定存满 7 天；仅当手机回传 `SHA-256` 校验通过的 `CHUNK_ACK` 且超过保留天数后才自动清理。
- **表盘 12 点状态指示**：接入 AndroidX `OngoingActivity`，录音中显示醒目蓝色麦克风，同步待机显示原色麦克风，休眠后自动收起。

### 📱 手机端 (`phone-app`)
- **100% 离线中文/多语转写**：内置 `Sherpa-ONNX` + `Silero VAD`，首次在设置页一键下载 `SenseVoice-Small int8`（~226 MB，自带国内镜像与 HuggingFace 双源），无需任何 ASR API Key。
- **100% 离线声纹识别（「我」vs「对方」）**：支持一键下载阿里 `3D-Speaker Cam++`（~27 MB），录入本人声纹（还支持直接点击手表历史原声中的任意一句「这句是我说的」做跨麦克风校准！），自动标出说话人并支持一键重标与实时进度条。
- **手记时间线 + 24h 忙碌节律图**：自动按日期归档、跨午夜自动切日；顶部 24 小时节律图直观呈现一天忙闲分布；支持**无实质/极少文字记录自动折叠**，一键展开核对。
- **语音备忘录与可拖动播放器**：内置波形预览、支持进度条拖动与 `-15s / +15s` 快进快退；悬浮吸顶切换栏 + 一键回顶。
- **AI 记忆问答（RAG 对话）**：类似 ChatGPT 的流式对话页面，自动检索多天历史时间线与原始转写片段回答问题（如「我昨天下午和谁聊了什么方案？」「本周有哪些待办？」）。
- **全协议自定义模型（BYOK）**：支持 `独立 ASR + 文本模型` 与 `多模态音频直传` 双引擎，兼容 OpenAI、DeepSeek、Google Gemini、Anthropic Claude、火山方舟、硅基流动、OpenRouter 以及本地 Ollama。

---

## 真机实测续航数据

测试设备：**Xiaomi Watch 5 eSIM（930 mAh，高通 W5 + 低功耗协处理器双芯）**，自动定时录音 `08:00–22:00`（全天 14 小时开启）：

| 实测指标（约 22.7 小时脱电运行） | 传统常驻监听版 | 语忆 `v2.2.0` 深度省电版 | 改善幅度 |
| :--- | :---: | :---: | :---: |
| **全天总掉电** | 75%（~693 mAh） | **42%（~386 mAh，剩余 58%）** | **耗电降低 44%，可撑 2 天** |
| **整机 Deep Doze 深度休眠** | 白天几乎无法入睡 | **20h 09m（88.7%）** | **大核真正进入休眠** |
| **录音服务唤醒锁 / 麦克风时长** | 13h 36m / 13h 40m | **4h 16m / 4h 32m** | **下降约 68%** |
| **手表 CPU 累计消耗** | 37m ~ 1h25m | **15m 15s** | **大幅降低** |
| **手表 Wi-Fi 活跃时长** | 7h 25m（33%） | **1h 37m（7.1%）** | **消灭射频风暴（-78%）** |

> 手机端（Xiaomi 14 Pro）后台常驻 7.5 小时 + 蓝牙同步 13 MB 语音 + 本地 SenseVoice 离线转写与声纹识别，累计唤醒锁仅 **0.4 秒**，功耗几乎无感。

---

## 快速编译（零 Gradle）

### 环境要求
- **JDK 11+**（推荐 OpenJDK 17）
- **Android SDK**（包含 `build-tools;34.0.0` 及 `platforms;android-34`，无需安装 Android Studio，仅需 `cmdline-tools` 即可）
- `zip`、`keytool`（系统或 JDK 自带）

### 一键编译双端 APK

```bash
git clone https://github.com/xcl-zyl/yuyi.git yuyi
cd yuyi

# 如未自动探测到 SDK，可显式指定 ANDROID_HOME
# export ANDROID_HOME=/path/to/android-sdk

# 一键编译手表端与手机端 APK
bash build-all.sh
```

也可以单独编译：
```bash
bash watch-app/build.sh   # 输出 watch-app/YuyiWatch.apk
bash phone-app/build.sh   # 输出 phone-app/YuyiPhone.apk
```

> 默认会自动生成本地测试签名 `debug-watch.keystore` / `debug-phone.keystore`（已加入 `.gitignore`）。如需正式签名，可通过环境变量传入：`YUYI_KEYSTORE`、`YUYI_STORE_PASS`、`YUYI_KEY_PASS`、`YUYI_KEY_ALIAS`。

---

## 安装与首次使用指引

1. **安装到手机与手表**
   ```bash
   adb -s <PHONE_SERIAL> install -r phone-app/YuyiPhone.apk
   adb -s <WATCH_SERIAL> install -r watch-app/YuyiWatch.apk
   ```
2. **基础权限（关键）**
   - **手表端**：授予录音权限、通知权限、附近设备（蓝牙）权限，并在手表 App 第 2 页开启「忽略电池优化」。
   - **手机端**：授予附近设备（蓝牙）与通知权限；如为小米 HyperOS / 华为 / OPPO 等国产系统，强烈建议在系统设置中开启**「自启动」**并将省电策略设为**「无限制」**，避免后台蓝牙监听被冻结。
3. **手机端 1 分钟完成 AI 配置**
   - 打开手机「语忆」→「设置」：
     1. 点击下载内置离线转写模型 **`SenseVoice (~226 MB)`**（免费、离线、隐私安全）；
     2. （可选）下载离线声纹模型 **`3D-Speaker Cam++ (~27 MB)`** 并录 1～2 句声音即可自动区分「我」和「对方」；
     3. 在「文本分析与对话模型」中选择任一厂商模板（DeepSeek / OpenAI / Gemini / Claude / 火山方舟 / 硅基流动 / 本地 Ollama）填入你自己的 API Key，保存即可开始自动分析！

---

## 目录结构

```text
yuyi/
├── build-all.sh                 # 一键编译手表 + 手机双端 APK
├── PROTOCOL.md                  # 蓝牙 RFCOMM + 局域网 TCP 混合同步协议说明
├── THIRD_PARTY_NOTICES.md       # 第三方开源组件与离线模型许可声明
├── LICENSE                      # MIT License
├── watch-app/                   # 手表端（Wear OS / Android 8.0+）
│   ├── build.sh
│   ├── AndroidManifest.xml
│   ├── libs/                    # AndroidX Core & Wear Ongoing
│   ├── res/                     # 图标与资源
│   └── src/com/yaling/yuyi/watch/
│       ├── SeamlessAacRecorder.java   # AAC 分片编码 + 抗误触发 VAD + AP 深度休眠
│       ├── WatchRecorderService.java  # 前台服务 + OngoingActivity + 定时守护
│       ├── WatchSyncManager.java      # 批量蓝牙同步 + 双向拉取 + LAN 加速 + 冷却
│       ├── ScheduleEngine.java        # 多时段定时引擎
│       ├── ChunkDb.java               # 本地 7 天安全存储与清理
│       └── MainActivity.java          # 圆形表盘双页原生 UI
└── phone-app/                   # 手机端（Android 8.0+ arm64-v8a）
    ├── build.sh
    ├── AndroidManifest.xml
    ├── libs/                    # sherpa-onnx.jar + kotlin-stdlib.jar
    ├── jniLibs/arm64-v8a/       # libsherpa-onnx-jni.so
    ├── res/raw/                 # silero_vad_int8.onnx
    └── src/com/yaling/yuyi/phone/
        ├── PhoneSyncService.java      # 蓝牙 RFCOMM + LAN 接收 + 主动拉取服务
        ├── LocalAsrEngine.java        # Silero VAD + SenseVoice 离线转写引擎
        ├── SpeakerVoiceprintEngine.java # 3D-Speaker Cam++ 离线声纹引擎
        ├── AnalysisPipeline.java      # 异步分析管线 + 低内容源头过滤 + 进度追踪
        ├── MemoryRagEngine.java       # 本地时间线/原文检索 + 流式对话问答
        ├── ModelClient.java           # OpenAI / Gemini / Anthropic 多协议适配
        ├── TimelineView.java          # 手记时间线 + 节律图 + 自动折叠 + 波形抽屉
        ├── ChatView.java              # 流式记忆问答界面
        └── SettingsView.java          # 模型配置 + 声纹库管理 + 手表三档省电遥控
```

---

## 隐私与安全承诺

- 所有音频切片、离线转写原文、声纹向量均仅保存在你自己的手机私有存储（SQLite + App 私有目录）中。
- 项目源码不含任何硬编码 API Key、埋点统计或第三方云后端。
- 仅在执行文字总结或 AI 问答时，才会将文本内容直连发送至你在设置中自行配置的模型 API（如果配置本地 Ollama，则可做到 100% 全链路离线）。

---

## License

本项目采用 [MIT License](./LICENSE) 开源。所集成的第三方组件与模型许可详见 [THIRD_PARTY_NOTICES.md](./THIRD_PARTY_NOTICES.md)。

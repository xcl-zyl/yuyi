# 语忆 (Yuyi)

[简体中文](./README.md) | [English](./README_EN.md) | [同步协议](./PROTOCOL.md) | [第三方组件许可](./THIRD_PARTY_NOTICES.md)

一套独立的 **Wear OS / 安卓手表 + 安卓手机** 语音记录与整理工具。

做它的初衷很简单：平时戴着智能手表，不想为了日常会议、聊天和灵感记录再多买一个 Plaud / Omi 之类的蓝牙吊坠，也不想把全天的原始录音传到第三方云端或者按月交转写费。既然手腕上本来就有一块带麦克风的手表，就干脆自己写了一套双端应用——手表负责低功耗录音和本地缓存，手机负责拉取、离线转写、区分说话人，再把提炼后的文字交给自己配置的模型整理成时间线，方便事后检索和提问。

当前版本：手表端 `v2.2.0` / 手机端 `v2.4.0`

---

## 界面预览

> 说明：以下展示图使用虚构的日常对话数据渲染，界面布局和配色与当前源码保持一致。

### 手机端（`YuyiPhone`）
![YuyiPhone 界面预览](./docs/images/phone-showcase.png)

### 手表端（`YuyiWatch`，共 3 页左右滑动）
![YuyiWatch 界面预览](./docs/images/watch-showcase.png)

---

## 它能做什么

### 手表端 (`watch-app`)
- **手动录音 + 定时自动录音**：支持设置每天或工作日定时开关（比如 `08:00–22:00`），通过 `AlarmManager` 准点启停；开启定时自动录音时，窗口外且同步完成后会保留空载前台服务（避免次日后台重启被 Android 14 静默麦克风），同时彻底释放 `AudioRecord`、嗅探闹钟和唤醒锁让主芯片休眠；仅手动模式在同步完成后会直接退出前台服务。
- **三档省电模式**（手表第 3 页和手机设置页双向同步）与**三档拾音灵敏度**（手表第 3 页本地切换：`标准 / 高灵敏（默认）/ 极高`）：
  - **深度省电（默认）**：连续安静 60 秒后主动释放 `AudioRecord` 和 `PARTIAL_WAKE_LOCK`，让手表主芯片进入休眠；之后每 10 秒唤醒约 2.8 秒检测一次人声，听到说话再切回连续录制。
  - **语音省电**：保留约 2.5 秒前置环形缓冲，减少漏掉开头字，但会持续监听麦克风；包含抗误触发 VAD 与 20 分钟批量同步。
  - **全程录**：不间断分片录制。
- **本地压缩与 7 天缓存**：使用 16kHz / 24kbps AAC 编码（约 10 MB/小时）。手表只会在**收到手机端 `SHA-256` 校验通过的确认包**且**超过保留天数（默认 7 天）**后才删除本地文件（若手表剩余存储低于 `200 MB`，会按时间顺序提前回收已确认上传的旧文件，未同步录音绝不删除）。
- **免 GMS 传输**：不依赖 Google Wearable Data Layer API，直接走标准蓝牙 Classic RFCOMM（无需 App 内二次配对，双端被动监听强制校验系统 `BOND_BONDED` 已配对身份），同 Wi-Fi 下大文件自动使用蓝牙握手协商的一次性随机密钥进行 **AES-256-GCM 局域网 TCP 加密快传**，失败后冷却 30 分钟回退蓝牙。
- **表盘常驻状态图标**：通过 AndroidX `OngoingActivity` 在表盘 12 点位置显示状态（录音中蓝色麦克风、同步待机原色麦克风、休眠后隐藏）。

### 手机端 (`phone-app`)
- **本地离线转写（默认）**：内置 `Sherpa-ONNX` 和 `Silero VAD`，首次在设置页下载 `SenseVoice-Small int8`（约 226 MB，提供国内镜像与 HuggingFace 双地址），原声不需要上传云端；也支持切换为云端 ASR 或多模态音频直传。
- **本地离线声纹区分（「我」vs「对方」）**：可选下载阿里 `3D-Speaker Cam++`（约 27 MB）。除了在设置页录本人声纹外，还可以直接在手表同步过来的任意一句转写上点「这句是我说的」，用手表真实麦克风音色做校准，并支持后台批量重标历史记录。
- **手记时间线 + 全天忙碌节律图**：自动按日期归档、跨零点自动切到新一天；顶部展示 24 小时忙碌/空闲节律图；对于静音或有效字数过少的杂音片段，源头直接跳过并在「每日时间线」与「语音备忘录」双列表中默认折叠，需要核对时点一下即可展开。
- **对话检索（RAG）**：在「对话」页直接用自然语言问过去几天说过的事情或待办，支持流式输出，回答下方会附带可点击的蓝色原声跳转按钮。
- **自带模型 Key（BYOK）**：支持 OpenAI 兼容接口、Google Gemini 原生接口、Anthropic Claude 原生接口，内置 DeepSeek、OpenAI、Gemini、Claude、火山方舟、硅基流动、OpenRouter、本地 Ollama 等快捷模板。

---

## 工作流程

```mermaid
flowchart LR
    subgraph Watch["手表端 YuyiWatch"]
        W1["定时 / 手动录音\n16kHz 24kbps AAC"] --> W2["抗误触发 VAD\n与深度休眠调度"] --> W3["本地 SQLite\n7天安全缓存"]
    end

    subgraph Sync["免 GMS 同步"]
        S1["蓝牙 RFCOMM 双向推拉\nBOND_BONDED 校验 + 绑定 ACK"]
        S2["局域网 TCP 加密快传\nAES-256-GCM / 冷却 30 分钟"]
    end

    subgraph Phone["手机端 YuyiPhone"]
        P1["离线处理 (Sherpa-ONNX)\nSilero VAD → SenseVoice → 3D-Speaker"] --> P2["低字数过滤\n与列表自动折叠"] --> P3["用户自配 LLM\n时间线总结 / 对话检索"]
    end

    W3 <--> S1 <--> P1
    W3 <--> S2 <--> P1
```

---

## 续航实测（Xiaomi Watch 5 eSIM）

实测环境：**Xiaomi Watch 5 eSIM（930 mAh，高通 W5 + 低功耗协处理器双芯）** + **Xiaomi 14 Pro (HyperOS)**，手表每天定时录音 `08:00–22:00`（14 小时）。

先说一个客观前提：**这块表不装语忆、正常佩戴一天掉电不到 20%**（因为平时主芯片基本休眠，全靠小核扛着）。Wear OS 第三方应用无法调用小核做离线语音监听，只要开麦克风就必须唤醒高通 W5 主芯片，所以**开着全天自动录音不可能做到和完全不开一样省电**。

在同样 22.7 小时脱电使用周期下，优化前后的 `dumpsys batterystats` 实测对比如下：

| 指标（约 22.7 小时） | 早期常驻监听版 | 当前 `v2.2.0` 深度省电版 |
| :--- | :---: | :---: |
| **总掉电（电池 930 mAh）** | 75%（~693 mAh） | **42%（~386 mAh，剩余 58%）** |
| **整机 Deep Doze 休眠时长** | 白天几乎未进入 | **20h 09m（88.7%）** |
| **语忆唤醒锁 / 麦克风活跃** | 13h 36m / 13h 40m | **4h 16m / 4h 32m** |
| **语忆 CPU 耗时** | 37m（最早曾 1h25m） | **15m 15s** |
| **手表 Wi-Fi 活跃时长** | 7h 25m（33%） | **1h 37m（7.1%）** |

实测结果：满电 `23:15` 拔掉充电器，次日 `21:58` 剩余 `58%`，正常使用可以撑到接近两天一充。同期手机端后台运行 7.5 小时（蓝牙同步 12.9 MB 语音 + 本地 SenseVoice 转写与声纹推理），唤醒锁累计 `0.4 秒`，感知不到明显额外耗电。

---

## 已知限制与权衡

在决定使用或二次开发前，建议先了解下面几条现实限制：

1. **深度省电的漏字权衡**：选择默认的「深度省电」后，如果周围连续安静超过 60 秒进入休眠，再次突然开口说话时，最开头 **2～8 秒**的内容可能会漏录（醒来后整段对话会完整保留）。如果不能接受漏开头，可在设置里切回「语音省电」（约 2.5 秒前置缓冲，减少漏掉开头字，但耗电会高于深度省电）。
2. **已验证的设备范围**：目前长期实测仅覆盖 **Xiaomi Watch 5 eSIM + Xiaomi 14 Pro**。由于走标准 Android API 和蓝牙 RFCOMM，其他 Wear OS / 国产安卓手表理论上兼容，但不同厂商的后台保活策略差异较大，遇到问题欢迎提 Issue。
3. **手机 CPU 架构**：仓库目前仅预置了 `arm64-v8a` 的 `libsherpa-onnx-jni.so`（覆盖近几年绝大多数 64 位安卓手机），暂未打包 `armeabi-v7a` 或 `x86_64`。
4. **不支持 Apple Watch / iOS**：watchOS 不对第三方应用开放后台常驻长录音能力。
5. **Android 14 后台麦克风权限限制**：手表端覆盖安装或重启后，如果只由后台广播自启而从未打开过前台界面，Android 14 会拦截后台直接申请 `FOREGROUND_SERVICE_TYPE_MICROPHONE`。装完包或重启手表后点开一次手表端「语忆」即可恢复正常。

---

## 编译与安装

项目没有使用 Gradle，直接用原生 `javac` 和 Android SDK 自带的 `aapt2` / `d8` / `zipalign` / `apksigner` 构建，双端从零编译大约十来秒。

### 环境依赖
- **JDK 11+**（推荐 OpenJDK 17）
- **Android SDK**（需要 `build-tools;34.0.0` 和 `platforms;android-34`，装 Android Command-line Tools 即可，不必装 Android Studio）
- `zip`、`keytool`

### 编译双端 APK

```bash
git clone https://github.com/xcl-zyl/yuyi.git
cd yuyi

# 如果脚本未自动找到 SDK，可手动指定
# export ANDROID_HOME=/path/to/android-sdk

bash build-all.sh
```

编译产物位于 `watch-app/YuyiWatch.apk`（约 850 KB）和 `phone-app/YuyiPhone.apk`（约 11 MB）。

> 脚本默认会在本地生成测试签名 `debug-watch.keystore` / `debug-phone.keystore`（已加入 `.gitignore`）。如需使用自己的正式签名，可通过环境变量指定：`YUYI_KEYSTORE`、`YUYI_STORE_PASS`、`YUYI_KEY_PASS`、`YUYI_KEY_ALIAS`。

### 安装与初始化

1. **确保手表和手机已在系统蓝牙中完成配对**。
2. 通过 ADB 安装（也可直接传到手机安装）：
   ```bash
   adb -s <PHONE_SERIAL> install -r phone-app/YuyiPhone.apk
   adb -s <WATCH_SERIAL> install -r watch-app/YuyiWatch.apk
   ```
3. **权限配置**：
   - **手表端**：首次打开授予录音、通知、附近设备（蓝牙）权限；滑到**第 3 页「同步与存储」**点击开启「忽略电池优化」。
   - **手机端**：授予附近设备（蓝牙）与通知权限。如果是小米 HyperOS / 华为 / OPPO / vivo，请务必在系统应用设置中开启**「自启动」**，并将省电策略改为**「无限制」**，否则息屏后后台蓝牙服务会被系统冻结。
4. **模型配置**：
   - 打开手机端「设置」→ 下载离线转写模型 `SenseVoice`（~226 MB）；
   - （可选）下载离线声纹模型 `3D-Speaker Cam++`（~27 MB）并录入 1～2 句本人声音；
   - 在「文本分析与对话模型」中选择任一厂商模板，填入自己的 API Key 保存即可。

---

## 常见问题（FAQ）

**Q：手机息屏一段时间后，手表录完音不会自动传过来？**
大概率是手机系统把后台服务冻结了。请检查系统设置里是否给「语忆」开启了「自启动」和「省电策略：无限制」。另外，手表在电池录音期间默认改为批量同步（攒够 5 段 / 1.5 MB / 20 分钟才统一传一次，以减少蓝牙和 Wi-Fi 耗电）；想立刻看到，可以在手机首页点右上角手表胶囊 →「立即从手表拉取同步」，或者在手表第 3 页点「立即同步手机」。

**Q：离线模型在 App 内下载慢或失败怎么办？**
内置下载器默认优先走 `hf-mirror.com` 镜像并自动回退 HuggingFace / GitHub（下载后存放在应用私有目录 `files/asr_models/sensevoice/`）。如果网络受限，也可以在电脑上手动下载后放到手机目录 `/sdcard/Android/data/com.yaling.yuyi.phone/files/` 下（应用启动时会自动兼容识别该目录），对应文件名为：`model.int8.onnx`、`tokens.txt`（SenseVoice 离线转写），以及可选的 `3dspeaker_speech_campplus_sv_zh-cn_16k-common.onnx`（3D-Speaker 离线声纹）。

**Q：我的录音和转写数据会上传到哪里？**
原始音频、离线转写原文和声纹向量全部存在你手机本地私有目录和 SQLite 中，源码不含任何第三方云后端或统计代码。设置页将「同步后自动本地离线转写」（默认开）与「同步后自动云端 AI 总结」（默认关）拆为两个独立开关，各模式 API Key 独立保存不暗中串用；只有在开启自动云端总结，或你手动点击分析/问答时，才会向你自己填写的模型地址发送数据——其中默认的**「内置离线 ASR + 文本模型」**模式仅发送转写文本，若切到**「云端 API 转写」**或**「多模态直传音频」**则会上传对应录音音频（填写本地 Ollama 地址即可全程离线运行）。

---

## 目录结构

```text
yuyi/
├── build-all.sh                 # 一键编译手表 + 手机 APK
├── PROTOCOL.md                  # 蓝牙 RFCOMM + LAN TCP 混合同步协议
├── THIRD_PARTY_NOTICES.md       # 第三方开源库与离线模型许可
├── LICENSE                      # MIT License
├── watch-app/                   # 手表端（minSdk 26 / targetSdk 34）
│   ├── build.sh
│   ├── AndroidManifest.xml
│   ├── libs/                    # AndroidX Core & Wear Ongoing
│   └── src/com/yaling/yuyi/watch/
│       ├── SeamlessAacRecorder.java   # AAC 编码、抗误触发 VAD 与 AP 深度休眠
│       ├── WatchRecorderService.java  # 前台服务、OngoingActivity 与闹钟守护
│       ├── WatchSyncManager.java      # 批量同步、双向拉取与 LAN 加速
│       ├── ScheduleEngine.java        # 定时窗口调度
│       ├── ChunkDb.java               # 本地数据库与 7 天安全清理
│       └── MainActivity.java          # 圆形表盘 3 页界面
└── phone-app/                   # 手机端（minSdk 26 / targetSdk 34, arm64-v8a）
    ├── build.sh
    ├── AndroidManifest.xml
    ├── libs/                    # sherpa-onnx.jar, kotlin-stdlib.jar
    ├── jniLibs/arm64-v8a/       # libsherpa-onnx-jni.so
    ├── res/raw/                 # silero_vad_int8.onnx
    └── src/com/yaling/yuyi/phone/
        ├── PhoneSyncService.java      # 蓝牙 RFCOMM + LAN 接收与主动拉取
        ├── LocalAsrEngine.java        # Silero VAD + SenseVoice 离线转写
        ├── SpeakerVoiceprintEngine.java # 3D-Speaker Cam++ 声纹提取与比对
        ├── AnalysisPipeline.java      # 异步分析管线、低字数过滤与进度反馈
        ├── MemoryRagEngine.java       # 本地时间线/原文检索与流式问答
        ├── ModelClient.java           # OpenAI / Gemini / Anthropic 协议适配
        ├── TimelineView.java          # 手记时间线、忙碌节律图与自动折叠
        ├── ChatView.java              # 对话问答页
        └── SettingsView.java          # 模型、声纹与手表遥控设置页
```

---

## License

基于 [MIT License](./LICENSE) 开源。所集成的第三方库与离线模型协议详见 [THIRD_PARTY_NOTICES.md](./THIRD_PARTY_NOTICES.md)。

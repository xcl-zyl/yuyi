# 「语忆 (Yuyi)」双端混合同步与配置协议 v2.2

> 不依赖 Google Play Services / Wearable Data Layer，基于经典蓝牙 RFCOMM（系统已配对校验 + 双向推拉）与 AES-256-GCM 局域网 TCP 加密传输。

---

## 1. 传输通道与双 UUID 架构

1. **蓝牙推流通道（Watch → Phone）**
   - Service UUID：`00007975-0000-1000-8000-00805f9b34fb`（`YuyiSync`）
   - 手机端 `PhoneSyncService` 监听 RFCOMM；连接建立后**立即校验对端 `BluetoothDevice.getBondState() == BOND_BONDED`**，直接拒绝未在系统蓝牙配对的陌生设备。无需任何 App 内二次配对操作。
2. **蓝牙主动拉取通道（Phone → Watch）**
   - Service UUID：`00007976-0000-1000-8000-00805f9b34fb`（`YuyiWatchPull`）
   - 手表端 `WatchSyncManager` 监听单连接拉取服务，同样**连接建立后立即校验 `BOND_BONDED`**；仅接受系统已配对手机主动拉取待传录音、同步配置或下发远程启停指令。
3. **局域网 TCP 加密加速通道（可选自动升级）**
   - 手机端在同 Wi-Fi 下自动开启局域网监听端口，并在**已配对蓝牙握手帧**（`HELLO_RESP` / `HELLO_REQ`）中顺带下发 `lan_ip`、`lan_port`、服务实例随机生成的 `lan_token`（32-hex）与 256-bit `lan_key`（64-hex）。
   - 当手表待传总数据量达到阈值（`>= 450 KiB`）且处于同局域网时，优先通过 TCP 连接并用 **`AesGcmFrameIO`（AES-256-GCM + 方向隔离单调序号 Nonce + AAD，外层帧类型 `0x20`）** 透明加密传输，无额外用户操作；失败后自动回退蓝牙并进入 30 分钟冷却。

---

## 2. 二进制帧封装格式

蓝牙 RFCOMM 与局域网 TCP 解密后的内部帧复用同一套长度前缀帧协议（按帧长度切分消息边界）：

```text
[ 1 byte FrameType ][ 4 bytes Big-Endian PayloadLength ][ N bytes Payload ]
```

局域网 TCP 外层再包裹一层 `0x20` 加密帧：`[ 0x20 ][ 4 bytes len ][ 8 bytes seq ][ AES-256-GCM Ciphertext + 16B Tag ]`。

| FrameType | 名称 | 方向 | Payload 格式 | 说明 |
| :--- | :--- | :--- | :--- | :--- |
| `0x01` | `HELLO_REQ` | 发起端 → 接收端 | UTF-8 JSON | 推流时手表上报实时遥测与待传数；拉取时手机下发最新配置、可选 `remote_cmd` 及 `lan_*` 加密加速参数 |
| `0x02` | `HELLO_RESP` | 接收端 → 发起端 | UTF-8 JSON | 返回 `ok`, `server_time_ms`, 可选 `lan_ip`/`lan_port`/`lan_token`/`lan_key`, 可选 `new_config` / `remote_cmd` |
| `0x03` | `CHUNK_META` | Watch → Phone | UTF-8 JSON | 切片元数据：`chunk_id`, `start_ms`, `end_ms`, `duration_ms`, `size`, `sha256`, `mode`, `bitrate`, `sample_rate`, `avg_rms`, `peak_rms`, `speech_sec`, `markers` |
| `0x04` | `CHUNK_OFFSET` | Phone → Watch | UTF-8 JSON | `chunk_id`, `action` (`send` / `already_done` / `reject`), `offset`；`already_done` 同时附带已落盘并实测校验通过的 `sha256` 与 `size` |
| `0x05` | `CHUNK_DATA` | Watch → Phone | Raw Bytes | 二进制 `.m4a` 数据分片（蓝牙单帧 4 KB，局域网 16 KB，上限 `MAX_FRAME_LEN = 256 KB`） |
| `0x06` | `CHUNK_EOF` | Watch → Phone | UTF-8 JSON | `{"chunk_id":"..."}`，标记单切片传输完毕 |
| `0x07` | `CHUNK_ACK` | Phone → Watch | UTF-8 JSON | `{"chunk_id":"...","ok":true,"sha256_match":true,"sha256":"...","size":...}`；仅当 `fsync`、SHA-256、原子落盘及 DB 提交全部成功时回复 `ok:true`，手表严格比对 `(chunk_id, sha256, size)` 后才标记 `uploaded=1` |
| `0x08` | `BYE` | 双向 | Empty / JSON | 优雅关闭本次会话 |
| `0x20` | `FRAME_ENCRYPTED` | 双向（仅 LAN TCP） | `seq + AES-GCM` | 局域网 Wi-Fi 快传透明加密封装帧 |

---

## 3. 配置双向同步与三档省电字段

手表与手机均维护单调递增时间戳 `config_version`（最新修改方胜出）：

- `auto_enabled` (`boolean`)：是否启用每日定时自动录音
- `schedules` (`array`)：多时段定时窗口列表（`start_min`, `end_min`, `days_mask`, `enabled`）
- `power_mode` (`int`)：
  - `0` = 全程连续录
  - `1` = 语音省电（约 2.5s 前置缓冲 + 抗误触发 VAD）
  - `2` = 深度省电（默认：片段封段后空闲约 60s 释放 `AudioRecord` 与 `PARTIAL_WAKE_LOCK`，休眠期间请求约 10s 后唤醒并检测约 2.8s 人声，实际唤醒间隔受系统闹钟调度影响）
- `bitrate` (`int`)：AAC 码率（默认 `24000` bps，16kHz 单声道）
- `retention_days` (`int`)：手表已同步录音保留天数（默认 `7` 天）

---

## 4. 可靠落盘与 7 天自动清理

- **手机端落盘约束**：校验 `chunk_id` 白名单与目录边界、64 位十六进制 `sha256` 及单切片上限（`32 MB`），写入 `<chunkId>.m4a.part` 并执行严格 `fsync`；通过 `.bak` 原子提交为 `<chunkId>.m4a` 且 `YuyiDb` 事务提交成功（重传时幂等保留既有转写与分析结果，不冲掉历史内容）后，才回复绑定 `(chunk_id, sha256, size)` 的 `CHUNK_ACK`。
- **手表端自动清理规则**：仅在切片同时满足 `uploaded == 1`（经绑定 ACK 或绑定 `already_done` 核验）、`now_ms - start_ms > retention_days * 86400000L`（默认 7 天）且非当前活动录音文件时，才执行物理删除。清理过期切片后会重新检查实时剩余空间；若仍低于 `200 MiB`，则按时间顺序提前回收**已确认上传**的旧切片（自动清理仅选择已确认上传的文件）。

# 「语忆 (Yuyi)」双端混合同步与配置协议 v2.2

> 彻底摆脱 Google Play Services / Wearable Data Layer 限制，基于标准 **Bluetooth Classic RFCOMM（双向推拉） + 局域网 TCP 加速**，全机型 Wear OS / 国产安卓手表开箱即用。

---

## 1. 传输通道与双 UUID 架构

1. **蓝牙推流通道（Watch → Phone）**
   - Service UUID：`00007975-0000-1000-8000-00805f9b34fb`（`YuyiSync`）
   - 手机端 `PhoneSyncService` 监听 RFCOMM，接收手表批量上传的 `.m4a` 语音切片、校验 SHA-256、返回 ACK 并同步配置。
2. **蓝牙主动拉取通道（Phone → Watch）**
   - Service UUID：`00007976-0000-1000-8000-00805f9b34fb`（`YuyiWatchPull`）
   - 手表端 `WatchSyncManager` 监听单连接拉取服务，支持手机端在应用回到前台或用户点击「立即同步 / 远程启停录音」时主动拉取待传录音与实时状态（绕过部分国产 ROM 后台冻结对反向连接的限制）。
3. **局域网 TCP 加速通道（可选自动升级）**
   - 手机端在同 Wi-Fi 下自动开启局域网监听端口（并在蓝牙握手帧 `HELLO_RESP` 中下发 `lan_ip` / `lan_port`）。
   - 当手表待传总数据量达到阈值（`>= 450 KB`）且处于同局域网时，优先通过 TCP 极速传输；若连接失败则自动回退蓝牙并进入 30 分钟冷却，避免反复拉起 Wi-Fi 射频耗电。

---

## 2. 二进制帧封装格式

所有蓝牙 RFCOMM 与局域网 TCP 连接均复用同一套长度前缀帧协议（彻底防止粘包/半包）：

```text
[ 1 byte FrameType ][ 4 bytes Big-Endian PayloadLength ][ N bytes Payload ]
```

| FrameType | 名称 | 方向 | Payload 格式 | 说明 |
| :--- | :--- | :--- | :--- | :--- |
| `0x01` | `HELLO_REQ` | Watch → Phone | UTF-8 JSON | 上报手表实时遥测：`watch_name`, `battery`, `free_bytes`, `total_bytes`, `is_recording`, `record_mode`, `config_version`, `config`（含定时规则与 3 档 `power_mode`）, `pending_count`, `total_chunks`, `stored_bytes` |
| `0x02` | `HELLO_RESP` | Phone → Watch | UTF-8 JSON | 返回 `ok`, `server_time_ms`, 可选 `lan_ip` / `lan_port`, 可选 `new_config`（版本号较新时自动双向同步）, 可选 `remote_cmd` (`start_manual` / `stop_manual`) |
| `0x03` | `CHUNK_META` | Watch → Phone | UTF-8 JSON | 切片元数据：`chunk_id`, `start_ms`, `end_ms`, `duration_ms`, `size`, `sha256`, `mode`, `bitrate`, `sample_rate`, `avg_rms`, `peak_rms`, `speech_sec`, `markers` |
| `0x04` | `CHUNK_OFFSET` | Phone → Watch | UTF-8 JSON | 断点续传指令：`chunk_id`, `action` (`send` / `already_done`), `offset`（手机端已落盘字节数） |
| `0x05` | `CHUNK_DATA` | Watch → Phone | Raw Bytes | 二进制 `.m4a` 数据分片（单帧最大 16 KB） |
| `0x06` | `CHUNK_EOF` | Watch → Phone | UTF-8 JSON | `{"chunk_id":"..."}`，标记单切片传输完毕 |
| `0x07` | `CHUNK_ACK` | Phone → Watch | UTF-8 JSON | `{"chunk_id":"...","ok":true,"sha256_match":true}`；仅当校验完全通过时手表标记 `uploaded=1` |
| `0x08` | `BYE` | 双向 | Empty / JSON | 优雅关闭本次会话 |

---

## 3. 配置双向同步与三档省电字段

手表与手机均维护单调递增时间戳 `config_version`（最新修改方胜出）：

- `auto_enabled` (`boolean`)：是否启用每日定时自动录音
- `schedules` (`array`)：多时段定时窗口列表（`start_min`, `end_min`, `days_mask`, `enabled`）
- `power_mode` (`int`)：
  - `0` = 全程连续录
  - `1` = 语音省电（2s 前置缓冲 + 抗误触发 VAD）
  - `2` = 深度省电（默认：安静 45s 后释放 `AudioRecord` 与 `PARTIAL_WAKE_LOCK`，10s 周期嗅探）
- `bitrate` (`int`)：AAC 码率（默认 `24000` bps，16kHz 单声道）
- `retention_days` (`int`)：手表已同步录音保留天数（默认 `7` 天）

---

## 4. 7 天安全自动清理铁律（手表端）

手表仅在切片**同时满足以下全部条件**时，才会物理删除本地 `.m4a` 文件：
1. `uploaded == 1`（已收到手机端 `CHUNK_ACK` 且 `sha256_match == true`）；
2. `now_ms - start_ms > retention_days * 86400000L`（默认 7 天）；
3. 该切片不是当前正在写入的活动文件。

容量兜底安全阀：仅当手表可用空间低于 `200 MB` 时，优先按时间顺序回收**已确认上传**的历史切片，绝不静默误删未同步录音。

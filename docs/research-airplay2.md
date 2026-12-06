# AirPlay 2 接收端协议调研（2026-12-05）

本笔记只记录公开实现中的可追溯事实，用于 API 19 Java 接收端的增量实现。代码移植仍需遵守 GPLv3/上游许可证要求，不能把参考仓库代码直接复制进项目。

## 结论摘要

1. **Phase 2 `SETUP` 的 `streams[]` 才是原生 AirPlay 2 音频密钥入口。** 每个 stream 通常包含 `type`、`ct`、`audioFormat`、`spf`、`shk`、`shiv`、`controlPort` 等字段。`shk` 是 RTP 音频共享密钥；`shiv` 在 realtime 流中作为 AES-CBC IV 使用。公开 Python 接收端直接读取 `stream["shk"]`，并在 realtime 流读取 `stream["shiv"]`。
2. **AirPlay 2 RTP 音频存在 ChaCha20-Poly1305 路径。** 公开接收端把 RTP 负载拆为 `RTP header (12)`、加密 payload、16 字节 tag、8 字节 nonce；AAD 为 RTP timestamp 与 SSRC（8 字节）。`shk` 直接作为 ChaCha20-Poly1305 key，传输 nonce 为 8 字节，解密库内部补成 12 字节 nonce。旧 AirPlay 1 的 AES-CBC (`ekey/eiv`) 仍需保留。
3. **`SETUP` 是两阶段。** 第一阶段返回 `eventPort`/timing 信息；第二阶段请求 `streams`，服务端返回 data/control ports 和 stream ID。不能只依赖第一阶段的 `ekey/eiv` 判断 AirPlay 2 音频是否可用。公开 PTP 接收端把 legacy `timingPort` 置零，并在 `timingPeerInfo` 描述接收端地址和时钟身份。
4. **`RECORD` 与 event channel 是独立步骤。** 常见顺序为：`GET /info` → 配对 → `SETUP` phase 1 → `SETUP` phase 2 → `RECORD` → 周期性 `/feedback` → `SET_PARAMETER`/`FLUSH` → `TEARDOWN`。Phase 1 的 `eventPort` 是发送端连接接收端事件 TCP 端口的地址；仅返回 `101 /reverse` 而不监听/维持 event socket，可能导致新客户端在约几十秒后断开。配对后的 event socket 使用 `Events-Salt` 派生的 HomeKit 帧密钥，并要求对每个 RTSP 请求返回 200。
5. **瞬时配对的音频密钥长度要截断到 32 字节。** transient Pair-Setup 的 SRP `K` 是 64 字节，控制通道 HKDF 可以使用完整 `K`，但 ChaCha20-Poly1305 音频 key 需要使用 `K` 的前 32 字节；持久 pair-verify 的 X25519 secret 已是 32 字节。
6. **公开接收端的 `SETRATEANCHORTIME` 处理不能证明 PTP 已实现。** openairplay/airplay2-receiver 只按 `rate` 和 `rtpTime` 通知音频线程播放或暂停；它没有消费 `networkTimeSecs`、`networkTimeFrac`，`SETPEERS`/`SETPEERSX` 也只解析记录。该仓库 README 明确标注准确 PTP/NTP 音频同步尚未实现。
7. **本地单设备播放可以用 `rtpTime` 建立单调时钟锚点。** openairplay 音频线程在收到 `play-<rtpTime>` 时记录本机 monotonic 时间，随后按 RTP 时间差和采样率计算目标播放时刻，并扣除音频输出延迟。这个方法可用于平滑本机缓冲播放；它不建立发送端与接收端的 PTP 时钟映射，也不提供多房间同步。
8. **PT=84 和 PT=87 是不同的时间通知格式。** openairplay 的控制解析区分 NTP PT=84（wire byte `0xD4`）与 PTP PT=87（`0xD7`）；PT=84 包长为 20 字节，PT=87 包长为 28 字节。PTP 包偏移 8–15 是发送端单调纳秒时钟，不能按 PT=84 的 NTP 32.32 字段解析。

## 关键字段与流程

### Phase 1 `SETUP`

公开规范草案记录的常见请求字段：

```text
deviceID, sessionUUID, timingPort, timingProtocol,
ekey, eiv, et
```

常见响应字段：

```text
eventPort, timingPort
```

`et=32` 表示 ChaCha20-Poly1305 相关加密类型的协商值；具体媒体加密仍以 Phase 2 的 `shk`/`shiv` 和 stream type 为准。

### Phase 2 `SETUP`

请求主体是 binary plist：

```text
{
  streams: [
    {
      type: 96 或 103,
      ct: 压缩类型,
      audioFormat: 格式位图,
      sr: 采样率,
      spf: 每包采样数,
      shk: RTP 共享密钥,
      shiv: realtime AES IV（部分流存在）, 
      controlPort: 发送端控制端口
    }
  ]
}
```

参考实现对 realtime (`type=96`) 和 buffered (`type=103`) 都创建独立 data/control socket，并在响应中返回 `type`、`dataPort`、`controlPort`、`streamID`、`audioBufferSize`。

### RTP ChaCha20-Poly1305 解密

参考实现的 RTP 拆包逻辑等价于：

```text
header = packet[0:12]
payload = packet[12:-24]
tag = packet[-24:-8]       # 16 bytes
nonce8 = packet[-8:]       # 8 bytes
AAD = header[4:12]         # timestamp(4) + SSRC(4)
```

然后用 `shk` 解密 `payload`。Java/API 19 实现应使用项目已有 ChaCha20-Poly1305 原语；若底层仅接受 12 字节 nonce，应构造与参考实现一致的 12 字节 nonce，再验证 tag。AES-CBC 分支仍按原 AirPlay 1 行为处理，不能因为支持 ChaCha 路径而删除。

### RECORD 与 event channel

参考实现和公开发送端资料都把 `RECORD` 放在两次 `SETUP` 之后。服务端至少应：

- 记录当前连接是否已经 `RECORD`；
- 在 phase 1 返回可连接的 `eventPort`；
- 接受 event TCP 连接并持续读取/处理帧；
- 对 event channel 的 keepalive/command 做最小响应，避免发送端因无响应超时；
- 在 `TEARDOWN` 时关闭对应事件连接与 RTP socket。

如果客户端只走 AirPlay 1，原有 `/reverse` 和未加密控制路径应继续可用；AirPlay 2 的 event socket 状态应按连接隔离。

### `SETRATEANCHORTIME` 与本地播放

openairplay 的参考链路把 `rate=1` 和 `rtpTime` 转成 `play-<rtpTime>` 命令；音频线程收到后记录本机 monotonic 锚点，并用下面的关系计算每帧到本地播放时刻的时间差：

```text
playDelay = (frameRtpTime - anchorRtpTime) / sampleRate - elapsedMonotonic
```

其实现会在帧早到时等待、严重迟到时丢弃，并扣除输出设备延迟。MTGA 可以用 Java/API 19 自己实现本地节奏控制。当前实现优先使用最近 `0xD7` announce 的 Clock Identity 和 PTP 时间估算 `networkTimeSecs`、无符号 64 位 `networkTimeFrac` 到本机 monotonic 的锚点；没有匹配或样本过期时，回退到收到 `rate=1` 的本机时刻。该估算仍受单向网络延迟影响，不能标记为完整 PTP 或多房间同步。

## 当前 Android 实现状态

- Phase 2 `SETUP` 读取 `streams[].shk`/`shiv`，支持 `type=96` 实时 RTP 和 `type=103` buffered TCP 音频，并保留 AirPlay 1 AES-CBC 路径。
- 现代 `streamConnections` 会按请求布局返回 RTP/RTCP 端口；平面布局继续只返回 `dataPort`/`controlPort`。RTP 请求中的 `streamConnectionKeyUseStreamEncryptionKey` 只用于协商，响应不回显该布尔键。
- 已加入可选 MediaDataControl 接收端：仅当 HAP 音频请求带 `streamConnectionKeyEncryptionSeed` 时创建端口，按 `DataStream-Salt` 派生方向密钥，读取加密 `raup`/`rrmt` 报告并对 `sync` 返回 `rply`。该实现保持初始延迟，不实施动态延迟调节。
- HAP 配对、加密 event socket、`SETPEERS`/`SETPEERSX`、`SETRATEANCHORTIME` 和 `rate=0/1` 控制已接入；event 通道按 RTSP 会话释放。
- HAP Pair-Setup/Pair-Verify 的 SRP 与验证状态按发送端地址复用，兼容 Pair-Setup M1/M3/M5 之间发生 TCP 重连或 Wi-Fi 切换；媒体会话仍按各自 RTSP 连接隔离。
- HAP 第二阶段只带 `streams`/`shk` 的 SETUP 也会登记为活动 RTSP 会话，事件端口不会因为缺少旧式 `ekey/eiv` 而被误拒绝。
- PTP 会话的 `RECORD` 响应返回 `Audio-Latency: 0`；AirPlay 1 旧链路继续返回原有的 `11025`。
- 加密 event 通道现可处理 `updateInfo` 与 `updateTimingPeerInfo`；后者会使本地 PTP 估算等待新 timeline 的下一条 RTCP announce。空闲连接由 TCP keepalive 保持，sender 主动命令仍逐条返回 200。
- 响应带接收端单调时钟时间头；音频控制口解析 `0xD7` 的 sender RTP、发送端单调纳秒时钟、play-at RTP 与 Clock Identity。Clock Identity 与 anchor timeline ID 匹配且样本不旧时，使用单向收包偏移估算播放锚点；否则退回命令到达锚点。
- 单向偏移含网络延迟误差。项目没有实现双向 gPTP Sync/Follow_Up、Delay_Req/Resp，也未返回 `ClockPorts`；不能据此宣称精确 PTP 或多房间同步。
- AirPlay 1 NTP `0xD4` 时间通知也已解析；若独立 timing exchange 在 10 秒内得到新鲜 NTP 偏移，则更新实时音频的 RTP 锚点，过期时回退到控制消息到达锚点。
- Buffered type 103 的 TCP 帧按大端 16 位长度读取（长度包含前缀自身）；`flushUntilSeq` 使用 RTP 头中屏蔽 marker 位后的 23 位 wire sequence，只有 `flushUntilTS` 时按 RTP 时间戳回退清理。
- API 19 云端构建与签名检查已由 GitHub Actions 覆盖。Apple 发送端和 Android 4.4 电视的运行兼容仍需实机验证。

## 参考来源

- [openairplay/airplay2-receiver `stream.py`](https://github.com/openairplay/airplay2-receiver/blob/master/ap2/connections/stream.py)：`shk`/`shiv` 读取、stream type 与端口响应。
- [openairplay/airplay2-receiver `audio.py`](https://github.com/openairplay/airplay2-receiver/blob/master/ap2/connections/audio.py)：RTP 头、tag/nonce 布局、AAD 和 AES/ChaCha 解密分支。
- [openairplay/airplay2-receiver `audio.py`](https://github.com/openairplay/airplay2-receiver/blob/6c343d3679ddb561c61566985acaaf587d0a3bd3/ap2/connections/audio.py#L594-L610)：本机 monotonic 锚点、RTP sample 时间与采样率如何计算本地播放时间。
- [openairplay/airplay2-receiver `audio.py`](https://github.com/openairplay/airplay2-receiver/blob/6c343d3679ddb561c61566985acaaf587d0a3bd3/ap2/connections/audio.py#L875-L920)：播放命令如何设置本地锚点，以及等待/丢弃迟到帧。
- [openairplay/airplay2-receiver `ap2-receiver.py`](https://github.com/openairplay/airplay2-receiver/blob/6c343d3679ddb561c61566985acaaf587d0a3bd3/ap2-receiver.py#L734-L760)：`SETRATEANCHORTIME` 只处理 rate/RTP 播放位置，没有使用网络时间字段。
- [openairplay/airplay2-receiver `session_properties.py`](https://github.com/openairplay/airplay2-receiver/blob/6c343d3679ddb561c61566985acaaf587d0a3bd3/ap2/connections/session_properties.py)：将网络时间换算为远端 monotonic 纳秒，说明 fraction 单位和手机休眠时钟行为。
- [openairplay/airplay2-receiver README](https://github.com/openairplay/airplay2-receiver/blob/6c343d3679ddb561c61566985acaaf587d0a3bd3/README.md#L25-L37)：明确标注准确 PTP/NTP 音频同步未实现。
- [openairplay/airplay2-receiver `control.py`](https://github.com/openairplay/airplay2-receiver/blob/6c343d3679ddb561c61566985acaaf587d0a3bd3/ap2/connections/control.py#L18-L85)：区分 PT=84 NTP 与 PT=87 PTP 时间通知。
- [openairplay/airplay2-receiver `ap2-receiver.py`](https://github.com/openairplay/airplay2-receiver/blob/6c343d3679ddb561c61566985acaaf587d0a3bd3/ap2-receiver.py#L796-L845)：`SETPEERS`/`SETPEERSX` 解析并记录请求。
- [lmcgartland/airplay2-rs `AIRPLAY_2_SPEC.md`](https://github.com/lmcgartland/airplay2-rs/blob/master/AIRPLAY_2_SPEC.md)：配对、控制通道、SETUP 字段和 RTP 结构的整理规范。
- [akustikrausch/airplay2-sender-cpp README](https://github.com/akustikrausch/airplay2-sender-cpp/)：原生 AP2 的 event channel、RECORD 顺序和 transient 音频 key 截断说明。

## 证据边界

以上结论来自公开源码静态阅读。openairplay 将 `networkTimeSecs`/`networkTimeFrac` 换算为远端 monotonic 纳秒，并把 fraction 定义为 1/2^64 秒；该源码本身没有实现远端时钟到本机时钟映射。MTGA 目前用匹配的 `0xD7` 时钟身份和本机收包时刻估算偏移，网络延迟会直接进入误差。GitHub Actions 证明 API 19 代码可构建、Lint/Checkstyle 通过且 APK 签名有效；它没有证明 Apple 设备端到端协议兼容或电视上的播放效果。

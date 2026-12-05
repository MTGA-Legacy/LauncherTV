# AirPlay 2 接收端协议调研（2026-12-05）

本笔记只记录公开实现中的可追溯事实，用于 API 19 Java 接收端的增量实现。代码移植仍需遵守 GPLv3/上游许可证要求，不能把参考仓库代码直接复制进项目。

## 结论摘要

1. **Phase 2 `SETUP` 的 `streams[]` 才是原生 AirPlay 2 音频密钥入口。** 每个 stream 通常包含 `type`、`ct`、`audioFormat`、`spf`、`shk`、`shiv`、`controlPort` 等字段。`shk` 是 RTP 音频共享密钥；`shiv` 在 realtime 流中作为 AES-CBC IV 使用。公开 Python 接收端直接读取 `stream["shk"]`，并在 realtime 流读取 `stream["shiv"]`。
2. **AirPlay 2 RTP 音频存在 ChaCha20-Poly1305 路径。** 公开接收端把 RTP 负载拆为 `RTP header (12)`、加密 payload、16 字节 tag、8 字节 nonce；AAD 为 RTP timestamp 与 SSRC（8 字节）。`shk` 直接作为 ChaCha20-Poly1305 key，传输 nonce 为 8 字节，解密库内部补成 12 字节 nonce。旧 AirPlay 1 的 AES-CBC (`ekey/eiv`) 仍需保留。
3. **`SETUP` 是两阶段。** 第一阶段返回 `eventPort`/timing 信息；第二阶段请求 `streams`，服务端返回 data/control ports 和 stream ID。不能只依赖第一阶段的 `ekey/eiv` 判断 AirPlay 2 音频是否可用。公开 PTP 接收端把 legacy `timingPort` 置零，并在 `timingPeerInfo` 描述接收端地址和时钟身份。
4. **`RECORD` 与 event channel 是独立步骤。** 常见顺序为：`GET /info` → 配对 → `SETUP` phase 1 → `SETUP` phase 2 → `RECORD` → 周期性 `/feedback` → `SET_PARAMETER`/`FLUSH` → `TEARDOWN`。Phase 1 的 `eventPort` 是发送端连接接收端事件 TCP 端口的地址；仅返回 `101 /reverse` 而不监听/维持 event socket，可能导致新客户端在约几十秒后断开。配对后的 event socket 使用 `Events-Salt` 派生的 HomeKit 帧密钥，并要求对每个 RTSP 请求返回 200。
5. **瞬时配对的音频密钥长度要截断到 32 字节。** transient Pair-Setup 的 SRP `K` 是 64 字节，控制通道 HKDF 可以使用完整 `K`，但 ChaCha20-Poly1305 音频 key 需要使用 `K` 的前 32 字节；持久 pair-verify 的 X25519 secret 已是 32 字节。
6. **控制面会在媒体建立后更新 PTP peer 与播放锚点。** `SETPEERS` 携带地址数组，`SETPEERSX` 携带带时钟 ID/端口的扩展 peer 字典，`SETRATEANCHORTIME` 携带 rate、RTP 时间和网络时间锚点。公开接收端通常先记录这些值，再由媒体时钟层使用；即使接收端暂时不做 PTP 重排，也应解析并返回 200，避免发送端把控制连接判为不兼容。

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

## 对当前 Android 实现的落地顺序

1. 在 binary plist `SETUP` 解析中优先读取 `streams[].shk`、`streams[].shiv`；存在 `streams` 时不要因为缺少 `ekey/eiv` 直接返回“未建立会话”。
2. 为 `type=96/103` 增加 ChaCha20-Poly1305 RTP 解密分支；保留现有 AES-CBC 分支，并按 key 长度区分路径。
3. 增加每个 AirPlay RTSP 连接的 `recorded` 状态和 `Events-Salt` 加密 event socket 生命周期，再接入 native AP2 audio。
4. 控制连接增加 `SETPEERS`、`SETPEERSX` 和 `SETRATEANCHORTIME` 的最小兼容处理：保存当前连接的 peer/anchor 状态并记录摘要，并将 `rate=0/1` 接到原生音频输出的暂停/恢复。
5. 先用离线 packet fixture 覆盖 RTP 拆包、AAD、nonce、tag 边界；GitHub Actions 只证明编译/静态检查，真实 Apple 客户端兼容性仍需目标电视联调。

## 参考来源

- [openairplay/airplay2-receiver `stream.py`](https://github.com/openairplay/airplay2-receiver/blob/master/ap2/connections/stream.py)：`shk`/`shiv` 读取、stream type 与端口响应。
- [openairplay/airplay2-receiver `audio.py`](https://github.com/openairplay/airplay2-receiver/blob/master/ap2/connections/audio.py)：RTP 头、tag/nonce 布局、AAD 和 AES/ChaCha 解密分支。
- [openairplay/airplay2-receiver `ap2-receiver.py`](https://github.com/openairplay/airplay2-receiver/blob/master/ap2-receiver.py)：两阶段 `SETUP`、`eventPort`、`RECORD`、`/feedback` 处理顺序。
- [lmcgartland/airplay2-rs `AIRPLAY_2_SPEC.md`](https://github.com/lmcgartland/airplay2-rs/blob/master/AIRPLAY_2_SPEC.md)：配对、控制通道、SETUP 字段和 RTP 结构的整理规范。
- [akustikrausch/airplay2-sender-cpp README](https://github.com/akustikrausch/airplay2-sender-cpp/)：原生 AP2 的 event channel、RECORD 顺序和 transient 音频 key 截断说明。

## 证据边界

以上结论来自公开源码和协议笔记的静态阅读；尚未证明 MTGA LauncherTV 在 Android 4.4 真实硬件上能接收 iPhone/iPad/macOS 的原生 AirPlay 2 音频。实现后仍需 GitHub Actions 构建、APK 签名检查和真实设备联调。

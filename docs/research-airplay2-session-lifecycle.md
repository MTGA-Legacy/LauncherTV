# AirPlay 2 会话生命周期核对

调研日期：2026-12-06。本文只记录本次对公开源码和协议文档的核对结果，不能替代真实 iPhone/iPad 与 Android 4.4 电视联调。

## 结论

1. AirPlay 2 的事件 TCP 连接通常在 `SETUP` 后建立，但接收端的第一条 `POST /command` `updateInfo` 应在 `RECORD` 之后发送，初始 `CSeq` 为 `0`。事件请求的响应必须带 `CSeq` 和成功状态，否则发送端会在约 30 秒内关闭会话。
2. type 130 MediaRemote 是独立的数据连接，数据帧是 32 字节大端头；请求的 `sync` 帧必须先用只含头部的 `rply` 帧回同一个序号，业务 protobuf 响应另发 `sync/comm` 帧。负载是二进制 plist，`params.data` 内再放一个或多个 varint 长度前缀 protobuf 消息；公开客户端还可能发送不带 varint 的 `ConfigureConnectionMessage`。
3. 事件通道和 type 130 数据通道使用不同的 HKDF salt/info。事件通道使用 `Events-Salt`、`Events-Write-Encryption-Key` 和 `Events-Read-Encryption-Key`；type 130 使用带无符号十进制 seed 的 `DataStream-SaltX` 及对应输入输出 info。
4. 反向遥控使用事件通道上的 plist `sendMediaRemoteCommand`，字段是 `modernMediaRemoteCommand`。它不能写进 type 130 protobuf 数据通道。

## 本仓库对应实现

- 事件通道连接前先绑定当前 RTSP 对端地址；`updateInfo` 延迟到 `RECORD` 后发送，初始序号为 `0`，后续电视端命令从 `1` 开始。
- 事件连接断线后可以再次连接到同一个 RTSP 会话；旧连接不会清理掉新连接的 socket 状态。
- type 130 接收端按完整 32 字节头读取，允许一个加密帧中包含多个 protobuf 消息，并逐条确认；未知消息仍返回同步确认。
- `DEVICE_INFO_MESSAGE` 返回带 `DeviceInfoMessage` 扩展的 MRP protobuf，包含稳定唯一标识、设备名、Apple TV 类别、协议版本和已实现能力；随后可处理键盘会话请求和 `GENERIC_MESSAGE` 心跳；`CLIENT_UPDATES_CONFIG_MESSAGE` 确认后会附带音量能力、端点能力变化和当前音量通知；`GET_STATE_MESSAGE` 与 `PLAYBACK_QUEUE_REQUEST_MESSAGE` 返回当前播放状态、位置、标题、支持的控制命令和可用封面。

## 来源

- [pyatv AirPlay/MRP 协议文档](https://github.com/postlund/pyatv/blob/master/docs/documentation/protocols.md)：事件通道时序、初始 `updateInfo`、CSeq、DataStream 帧结构和 type 130 握手。
- [Music Assistant airplay-cli `ap2_mrp.c`](https://github.com/music-assistant/airplay-cli/blob/main/src/ap2_mrp.c)：32 字节数据头、`sync/comm` 与 `rply`、MRP envelope 和 DataStream 加密帧。
- [Shairport Sync AirPlay 2 反向遥控讨论](https://github.com/mikebrady/shairport-sync/discussions/2262)：事件通道 `sendMediaRemoteCommand` 的字段形状及其与 type 130 的边界。
- [openairplay/airplay2-receiver](https://github.com/openairplay/airplay2-receiver)：AirPlay 2 接收端能力边界和多连接行为参考。
- [pyatv MRP 音量字段](https://github.com/postlund/pyatv/blob/b277a4c8222ecdcbaab8a24e3e713ca44765adb4/pyatv/protocols/mrp/protobuf/VolumeControlAvailabilityMessage.proto)：音量能力和 `VOLUME_DID_CHANGE_MESSAGE` 的扩展字段定义。

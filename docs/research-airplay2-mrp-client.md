# AirPlay 2 MediaRemote 客户端标识调研

本轮只移植协议行为，不直接复制其他仓库的代码。

## 结论

- 原生 AirPlay 2 发送端会在加密控制连接的 `POST /command` 中发送
  `updateMRNowPlayingClient`。
- `params.mrNowPlayingClient` 是一个序列化的 protobuf，字段与 `NowPlayingClient`
  对应：进程标识、应用包名、父应用包名、用户标识、可见性、显示名称和包名层级。
- 接收端需要接受未知 protobuf 字段，不能因为发送端增加字段而断开控制连接。
- `senderSupportsRelay` 与 `isMultiSelectAirPlay` 出现在原生会话 `SETUP`，会影响
  Apple 设备的远程控制发现；本项目记录这两个标志，但不改变现有媒体链路。

事件通道的音频控制命令与 MRP 数据通道分开。公开的 AirPlay 2 接收端资料列出了
`dvlc`、`duckAudio`、`unduckAudio`、`mute`、`unmute`、`changeRelativeVolume` 和
`fadeAudio`；当前实现接受这些命令的顶层参数及一层 `params` 嵌套，把主音量、静音和
导航播报压低状态合并后交给播放器。`duckAudio` 的 `volume` 同时兼容 Apple 常见的
dB 值和 0..1 线性值。
- `SET_STATE_MESSAGE` 的 `PlaybackQueue.contentItems[0]` 还可携带
  `ContentItemMetadata`。公开实现使用字段 1/6/7/14/35/39/64/65/74 分别表达
  标题、专辑、艺人、时长、已播时间、播放速率、媒体类型、媒体子类型和时间戳；
  这些字段应与外层 `NowPlayingInfo` 合并，避免只发送播放队列的客户端丢失标题或进度。
- `ConfigureConnectionMessage` 是类型 120、扩展字段 94 的无长度前缀消息，至少包含
  `groupID`；公开 MRP 客户端将它作为设置连接分组的单向消息发送，接收端不应等待业务回复。

## 本项目实现

`MediaRemoteClient` 使用 API 19 可用的 Java 输入流逐字段读取 protobuf：

```text
wire 0: 读取 varint（字段 1、4、5）
wire 2: 读取 UTF-8 字符串（字段 2、3、7、8）
wire 1/5: 跳过固定宽度未知字段
```

解析失败只记录日志并忽略本条消息，保持 AirPlay 音视频和事件通道继续工作。

## 参考

- [cidermill-airplay MediaRemote command schema](https://docs.rs/cidermill-airplay/latest/src/cidermill_airplay/command.rs.html)
- [Music Assistant airplay-cli MediaRemote sequence](https://github.com/music-assistant/airplay-cli/blob/main/DESIGN.md)
- [Music Assistant airplay-cli `ContentItemMetadata` 编码](https://github.com/music-assistant/airplay-cli/blob/main/src/ap2_mrp.c#L3216-L3260)
- [Apple Protocols `ConfigureConnectionMessage.proto`](https://github.com/basmilius/apple-protocols/blob/main/packages/airplay/proto/ConfigureConnectionMessage.proto)
- [Shairport Sync AirPlay 2 reverse command discussion](https://github.com/mikebrady/shairport-sync/discussions/2262)
- [OwnTone MediaRemote interoperability notes](https://github.com/owntone/owntone-server/issues/1348)
- [Apple Protocols AirPlay reference](https://apple-protocols.dev/reference/airplay)

## 验证边界

静态代码审计和 GitHub Actions 构建只能证明解析器可编译、API 19 包可产出；
真实 iPhone/iPad 控制中心是否展示完整应用信息，仍需实机端到端联调。

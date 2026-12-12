# AirPlay 被投屏接收端

MTGA LauncherTV 现在同时提供两条接收路径：

- AirPlay 1：通过 `_airplay._tcp` 和 `_raop._tcp` mDNS 广播，控制端口为 `7000`。
- DLNA/UPnP：保留原有 SSDP 广播和 HTTP 控制端口 `8765`。

AirPlay 接收端基于 [exgota/android-tv-airplay-receiver](https://github.com/exgota/android-tv-airplay-receiver)
的纯 Java 协议实现，移植到 API 19，并接入现有的后台 `CastReceiverService` 生命周期。支持：

- iPhone、iPad 和 Mac 的 AirPlay 1 屏幕镜像（H.264）；
- AirPlay `/play` 视频 URL 接收（MP4、设备支持的 HLS/HTTP 流）；
- AirPlay URL 播放会响应 `GET /playback-info`，在 `POST /play` 前向发送端报告可播放状态、位置和速率；
- AAC-ELD、AAC-LC、ALAC、PCM 音频；
- AirPlay 图片；
- AirPlay 图片预加载：按 `X-Apple-AssetKey` 缓存 `cacheOnly` JPEG，后续
  `displayCached` 直接复用；缓存按会话清理，并限制为最多 8 张、总计 24 MiB，避免长期占用 API 19 堆内存；
- Legacy Pairing、FairPlay SAP v1 和 AirPlay timing；
- AirPlay 2 实验性 HAP Pair-Setup/Pair-Verify、HKDF 和 ChaCha20-Poly1305 控制通道；
- AirPlay 2 HAP 镜像视频 ChaCha20-Poly1305（128 字节视频头作为 AAD、逐帧 nonce）和旧 AES-CTR 兼容路径；
- AirPlay 2 `updateMRNowPlayingInfo` / `updateMRPlaybackState` / `updateMRNowPlayingClient` 正在播放信息，以及 AirPlay 1 DMAP 标题、艺术家、专辑、封面和 `progress: start/curr/end` RTP 进度；元数据进入后台服务状态通知，发送端应用标识保存到当前 RTSP 连接并记录日志；`mrNowPlayingClient` 的 protobuf 字段会被解析并保存，未知字段会跳过；
- AirPlay 2 type 130 MediaRemote 数据通道：SETUP 返回独立 `dataPort`，使用 `DataStream-Salt` 派生 HAP 帧密钥，解析长度前缀的 MRP protobuf，并兼容公开客户端发送的未加长度前缀 `ConfigureConnectionMessage`；收到 `ConfigureConnectionMessage` 时记录 `groupID`，并在后续 `UPDATE_OUTPUT_DEVICE_MESSAGE` 的 `groupID`/`airPlayGroupID` 字段中回显，保持其 fire-and-forget 语义；收到 `sync` 请求先回空 `rply` 确认，再用独立 `sync/comm` 帧返回业务 protobuf，符合 pyatv 的 DataStream 顺序；`DEVICE_INFO_MESSAGE` 返回包含稳定标识、设备名、Apple TV 类别和能力字段的 `DeviceInfoMessage`；支持播放、暂停、停止、切换、绝对跳转、15/30 秒快进快退、带 `skipInterval` 的相对跳转和音量命令；未知消息会确认后忽略；
- type 130 MRP 连接会处理 `DEVICE_INFO_MESSAGE`、`SET_CONNECTION_STATE_MESSAGE`、`CLIENT_UPDATES_CONFIG_MESSAGE`、`GET_KEYBOARD_SESSION_MESSAGE` 和 `GENERIC_MESSAGE` 心跳初始化/保活；GenericMessage 心跳按公开 `pyatv` 参考实现返回带请求标识的 `UNKNOWN_MESSAGE` 确认；DataStream 断线重连时会重新启用默认订阅，等待新连接的 `CLIENT_UPDATES_CONFIG_MESSAGE`；配置订阅确认前会先推送一次当前 `SET_STATE_MESSAGE`，随后发送音量控制能力、端点能力变化和当前音量，最后返回带请求标识的确认；收到 `GET_STATE_MESSAGE` 时返回当前播放状态、位置和媒体信息，兼容需要在握手后立即读取状态的发送端；
- type 130 MRP 会根据 `CLIENT_UPDATES_CONFIG_MESSAGE` 的音量/输出设备订阅开关发送更新；音量变化会通过加密 `sync/comm` DataStream 主动推送 `VOLUME_DID_CHANGE_MESSAGE`，静音状态支持 `GET_VOLUME_MUTED`、`SET_VOLUME_MUTED` 和 `VOLUME_MUTED_DID_CHANGE_MESSAGE`，并同步发送带 `volumeMuted` 的 `UPDATE_OUTPUT_DEVICE_MESSAGE`；握手完成后补发 `DEVICE_INFO_UPDATE_MESSAGE`，让 Apple Remote 的设备和音量界面保持可见；
- type 130 MRP 现在解析 `MODIFY_OUTPUT_CONTEXT_REQUEST_MESSAGE`（类型 48、扩展字段 52）和 `REMOVE_OUTPUT_DEVICES_MESSAGE`（类型 66、扩展字段 70）。本机设备 UID 的添加、移除和设置会更新选中状态，并按公开 MRP 客户端行为主动重新发送带 `endpointUID` 的 `UPDATE_OUTPUT_DEVICE_MESSAGE`；未知的外部设备 UID 会被保留为拓扑请求信息，不会伪造第二个本地播放端点；
- MediaRemote 的 `updateMRPlaybackState` 和 type 130 `SET_STATE_MESSAGE` 会分别处理播放、暂停、停止状态；停止状态会释放当前原生音频、URL 视频和图片会话，避免发送端已停止而电视仍保留旧播放流；
- type 130 的 `SET_STATE_MESSAGE`/`SET_ARTWORK_MESSAGE` 也会解析标题、艺术家、专辑、时长、进度、播放速率和 JPEG 封面，接入现有后台媒体通知；
- `SET_STATE_MESSAGE` 会读取 `PlaybackQueue` 首个 `ContentItem` 的 `ContentItemMetadata`、`artworkData`，兼容只通过播放队列发送标题/艺人/专辑/进度的客户端；响应 `PLAYBACK_QUEUE_REQUEST_MESSAGE` 时返回当前状态、`ContentItemMetadata` 和封面，兼容把封面随完整播放状态一起发送或按请求获取的客户端；
- AirPlay 2 事件通道在完成 `updateInfo` 握手后保持加密长连接；电视端的媒体播放、暂停、停止、上一首和下一首按键会通过同一通道发送 `modernMediaRemoteCommand` 回发送端。发送端发来的 `updateMRNowPlayingInfo`、`updateMRSupportedCommands`、`updateMRPlaybackState` 和 `updateMRNowPlayingClient` 在主加密控制通道解析。
- AirPlay 2 事件通道还处理 Apple 接收端公开的音频控制事件：`dvlc`、`changeRelativeVolume`、`mute`、`unmute`、`duckAudio`、`unduckAudio` 和 `fadeAudio`。音量变化会进入现有 `AudioRenderer`，静音与导航播报压低会保留恢复前的主音量；`durationMs` 当前用于记录协议事件，API 19 播放器采用立即生效的兼容路径。
- 原生 AirPlay 2 会话 SETUP 中的 `senderSupportsRelay` 与 `isMultiSelectAirPlay` 会被记录，用于兼容 Apple 设备对远程控制发现的能力协商；当前接收端不依赖它们改变已有媒体链路。
- `updateMRSupportedCommands` 会记录发送端声明的可用遥控命令；电视端反向发送命令时会遵守该能力列表，避免向不支持的发送端发送无效控制。
- Android `MediaCodec`、`AudioTrack` 硬件/系统解码。

## API 19 适配

`MediaCodec` 在 API 21 才提供单个输入/输出缓冲区访问器，因此渲染器在 API 19 使用
`getInputBuffers()` 和 `getOutputBuffers()`，API 21 以上才使用新接口。镜像分辨率固定在
720p 或 1080p，避免旧电视的 4K 能力探测和新 API 依赖。

## 限制

- AirPlay 2 当前完成 HAP 持久配对（M1–M6，含 M5 控制器签名校验）、多控制器身份保存、Transient Pairing（M1–M4）、验证、控制通道加密，以及将验证密钥传入现有媒体 SETUP；已有单控制器数据仍可读取。mDNS/`/info` 已声明 CoreUtils、HomeKit 和 transient pairing 能力。真实 Apple 客户端兼容性仍需电视联调；Transient 会话不会写入持久化控制器身份。
- URL 视频播放依赖电视系统 `MediaPlayer` 的格式、网络和 DRM 能力；
- Transient 会话的 SRP 共享密钥已用于 FairPlay 媒体会话派生；音频/镜像是否能被具体 Apple 客户端接受仍需真实设备验证；
- AirPlay 2 ChaCha20-Poly1305 音频使用 `shk` 的前 32 字节作为密钥，兼容发送端提供的 64 字节瞬时配对材料；
- AirPlay 能力声明现在打开已实现的 buffered audio、PTP timing、现代 `streamConnections` 和 RFC2198 冗余；`streamConnections` 同时兼容旧字典和公开实现使用的字典数组，并返回 RTP、RTCP、MediaDataControl 端口；HEVC 仍关闭，避免 API 19 渲染器选择未实现的编码路径；实时 RTP 的 RFC2198 清晰头会在解密前剥离，随后只把主帧送入解码器；
- AirPlay 2 每个 HTTP/RTSP 响应都会带接收端单调时钟时间和实际处理耗时；音频控制通道会解析 `0xD7` PTP announce，并在时钟身份匹配且样本新鲜时把 `SETRATEANCHORTIME` 的 network time 估算到本机播放时刻，否则回退到收到命令时的本机锚点；该单向估算仍有网络延迟误差；
- AirPlay 2 加密事件通道按 RTSP 会话持有并随会话关闭，`play`/`paus` 会控制原生音频播放，`stop` 和 `TEARDOWN` 都会结束当前镜像和音频接收流；`spos` 会清空原生音频旧缓冲，等待发送端随后的 RTP 时间锚点完成跳转，URL 视频仍转发到系统播放器；镜像数据 TCP 连接只接受建立 RTSP 会话的发送端地址；
- 镜像显示 surface 重建后，接收端会通过 AirPlay 2 事件通道发送 `forceKeyFrame`，请求发送端尽快补发 IDR，缩短解码器恢复时的黑屏时间；事件通道不可用时不影响现有投屏链路；
- HAP 普通配对和旧式 `/pair-setup-pin` 共用一次性四位 PIN；`/pair-pin-start` 或直接开始 HAP Pair-Setup 时会在电视上显示动态 PIN，SRP 状态按发送端地址保存，因此 Pair-Setup 的 M1/M3/M5 在连接重建或 Wi-Fi 切换后仍可继续，配对完成或失败后清除；旧式流程继续使用 2048 位 SRP、SHA-1 两计数器会话密钥和 AES-GCM 公钥交换；Transient Pairing 仍按 HAP SRP M1–M4 直接切换加密控制通道；
- AirPlay 2 事件通道建立后会主动发送一次 `updateInfo`，只接受当前 RTSP 会话发送端的连接；电视端媒体按键可通过 `modernMediaRemoteCommand` 反向控制发送端；镜像视频数据端口支持同一会话断线重连；
- 事件 TCP 连接可以早于 `RECORD` 建立，但初始 `updateInfo` 会严格延迟到 `RECORD` 后发送，使用 `CSeq: 0`；断线重连会重新发送一次，避免发送端因握手时序错误在约 30 秒后关闭会话。事件连接还会校验对端地址，拒绝其他主机的连接。
- 镜像 AVCC access unit 会剥离 AUD、SPS、PPS 后再送入 API 19 解码器；发送端在帧内更新参数集时，会先刷新解码器配置再交付视频帧；
- 原生 AirPlay 音量设置会同步到 `GET_PARAMETER` 查询响应，发送端读取时不会再看到固定的最大音量；
- 现在播放元数据在连接结束时清理；封面保留为原始 JPEG/PNG 字节，不会阻塞 API 19 的媒体解码线程；
- AirPlay realtime `FLUSH` 会读取 `RTP-Info` 中的 `seq`，从发送端指定的新帧序号恢复接收，避免把跳转前的迟到数据送入解码器；
- AirPlay realtime 音频的数据和 RTCP 控制包会校验发送端 IP，忽略其他主机或旧会话的包，避免污染序列状态或触发错误的重传请求；
- AirPlay 音频控制口同时识别 AirPlay 1 的 20 字节 NTP `0xD4` sync 和 AirPlay 2 的 28 字节 PTP `0xD7` sync；已有 timing exchange 可用时，会用发送端 NTP 偏移细化 RTP 播放锚点；没有新鲜偏移时仍回退到本机到达时间；
- AirPlay 2 buffered type 103 使用大端长度前缀；RTP 头 bytes 1–3 的 marker 位以下 23 位是 wire sequence，支持 `FLUSHBUFFERED` 按 `flushUntilSeq` 或 `flushUntilTS` 丢弃旧缓冲包；`rtptime` 边界会按时间戳处理，不会误当成 sequence；
- AirPlay 2 buffered type 103 现在处理 `SETRATE`、`GETANCHOR` 和 `SETRATEANCHORTIME`：接收端记录 RTP 与 network time 锚点，并把锚点 plist 返回给发送端；切换或 flush 时清理旧锚点，避免下一首歌沿用过期时间线；
- buffered 音频 TCP 数据连接断开后会保留监听端口并接受下一条连接，支持切歌、跳转和无线网络重连恢复同一会话；
- buffered 音频 type 103 和 MediaDataControl 的 TCP 数据连接会绑定到创建 RTSP 音频会话的发送端地址，其他主机的连接会被拒绝；只有完成解密并确认有效的音频帧才会更新 RTP 播放锚点，损坏或伪造的数据不会污染后续 `SETRATE`；
- buffered 音频的 UDP control 端口会持续接收并校验发送端的 AirPlay `0xD7` PTP 时间通知，与实时音频共用时间映射；没有有效通知时仍使用现有的到达时间回退；
- 实时和 buffered 音频共用可变长度 RTP 头解析，兼容 CSRC、扩展头和 padding；`0xD7` 仍是单向到达时间估算，不能替代完整双向 gPTP；
- AirPlay 2 PTP 会话按公开接收端约定将 legacy `timingPort` 置零，并在 `timingPeerInfo` 返回接收端地址与时钟标识；双向 gPTP 主从同步、完整媒体时间重排和多房间同步仍未实现，`ClockPorts` 暂不返回。
- AirPlay 2 `POST /feedback` 会按活动流持续回显 `streamID`、发送端提供的 `streamConnectionID`、`eventPort` 和可用的 timing 端口，覆盖镜像、实时音频、buffered 音频与 MediaRemote 重连。
- PTP 会话会可选尝试接收标准 UDP 319/320 的 Announce、Sync、Follow_Up 和 Delay_Resp，并向发送端 320 端口请求 Announce/Sync/Delay_Resp 的单播传输；标准时间戳按 48 位秒数和 32 位 2^-32 秒小数解析，四时间戳先在 epoch 墙上时钟域计算偏移，再通过进程级墙上/单调时钟锚点转换到媒体时间线。若 API 19 或系统服务拒绝低端口绑定，会记录降级并继续使用 RTP `0xD7`/AirPlay 1 NTP 回退，不改变旧设备启动流程；该可选单会话接收器不能宣称多房间精确同步。
- gPTP 的 `correctionField` 按有符号 64 位 `2^-16` 纳秒读取，Follow_Up 同时校验 sequenceId 和 source clock identity，避免异常校正或其他时钟包污染当前会话锚点；
- gPTP Announce 会分别保存时间线的 `grandmasterIdentity` 和报文的 `sourcePortIdentity`；存在桥接或中继时，合法 Sync 不会因为两者不同而被错误丢弃；
- gPTP Delay_Req 按约 1 秒节流并设置超时；较快的 Sync/Follow_Up 不再覆盖唯一待处理样本，同时每个 Follow_Up 会先提供单向临时映射，等待四时间戳样本修正；
- gPTP 接收器还会针对当前发送端回应标准 44 字节双步 `Pdelay_Req`，发送 54 字节的 `Pdelay_Resp` 与 `Pdelay_Resp_Follow_Up`，避免发送端因没有链路延迟应答而把会话标记为不可用；
- gPTP 单播续租会在收到发送端 Announce 后回填其完整 `targetPortIdentity`，首个请求仍使用通配身份以兼容尚未公布端口的发送端；
- FairPlay DRM 内容（例如 Netflix、Apple TV+）不能保证工作；
- Miracast、Chromecast 和 Lelink v2 私有加密协议不属于此实现；Lelink v1 接收端见 `docs/lelink.md`；
- 实际视频编码和 HLS/音频能力仍取决于电视固件的解码器。

## 许可证与来源

协议和 FairPlay 代码按 GPLv3 发布，保留上游版权与 `docs/LICENSE-java-airplay-lib` 许可说明。
项目整体因此按 GPLv3 分发；发布 APK 时应同时提供对应源码。

# MTGA LauncherTV 投屏服务

MTGA LauncherTV 内置一个轻量的 UPnP/DLNA MediaRenderer，参考
[KBTVCaster](https://github.com/Kaiji-Z/KBTVCaster) 的设备发现和遥控流程，使用
Android API 19 可用的 Java `Service`、`ServerSocket` 和 `MediaPlayer` 实现。

## 后台运行

- 启动桌面时启动 `CastReceiverService`。
- 设备开机后由 `CastBootReceiver` 自动启动。
- 服务使用 `START_STICKY`，Android 8 及以上显示低优先级前台通知。
- 服务监听 SSDP `239.255.255.250:1900`，HTTP 控制端口由系统动态分配，并通过 SSDP 的 `LOCATION` 和 DIAL `APPLICATION-URL` 公布。

## 与系统乐播投屏共存

服务使用独立的设备名、UUID、动态 HTTP 端口和设备描述，不会停止、禁用或接管系统乐播投屏。Lelink UDP `25353` 尝试以 `SO_REUSEADDR` 共享；端口被独占时继续通过 mDNS 公告服务。
手机端是否同时显示两台设备还取决于发送端、电视固件的多播转发和固定端口占用，需在目标设备上验证。

## 支持的控制

当前实现覆盖 `SetAVTransportURI`、`SetNextAVTransportURI`、`Play`、`Pause`、`Stop`、`Seek`、传输状态、播放位置和基础音量命令。`Seek` 接受常见的 `REL_TIME` 和 `ABS_TIME`，支持 `HH:MM:SS` 以及带小数秒的时间值，并在已知时长时限制到媒体范围内。设置下一 URI 后，当前媒体自然播放结束会自动切换到下一条，并沿用下一条媒体的请求头；手动 Stop 不会触发队列切换。DLNA 的 DIDL-Lite `CurrentURIMetaData`/`NextURIMetaData` 会解析 `<res>` 地址，以及 `protocolInfo` 和常见的 `User-Agent`、`Referer`、`Cookie`、`Authorization`、`Accept`、`Range` 等请求头，传给电视系统 `MediaPlayer`。播放地址交给电视系统 `MediaPlayer`，因此实际支持的协议、HLS 编码和 DRM 能力仍取决于电视固件；这些边界需要通过 GitHub Actions 生成 APK 后在目标电视上验证。

SSDP 会响应 `ssdp:all`、`upnp:rootdevice`、`MediaRenderer:1`，以及常见客户端直接搜索的 `AVTransport:1`、`RenderingControl:1` 和 `ConnectionManager:1`。设备描述、SCPD 和控制 URL 允许带查询参数，兼容部分手机投屏 SDK 的请求格式。
服务启动后会广播 `ssdp:alive`，每 15 分钟刷新一次，停止时发送 `ssdp:byebye`，减少只监听 SSDP 通告的投屏客户端漏发现设备的情况。

`ConnectionManager:1` 提供 `GetProtocolInfo`、`GetCurrentConnectionIDs`、
`GetCurrentConnectionInfo`、`PrepareForConnection` 和 `ConnectionComplete`。该轻量接收器
使用单一固定连接 ID `0`，并在 SCPD 中声明对应的输入、输出参数和状态变量。

### DLNA GENA 状态事件

`/AVTransport/events`、`/RenderingControl/events` 支持 `SUBSCRIBE`、续订和 `UNSUBSCRIBE`，
旧的 `/events` 路径仍兼容为 AVTransport 事件。订阅成功后会向控制端的 `CALLBACK` 地址发送
`NOTIFY`，同步 `TransportState`、当前 URI、播放位置、时长和音量；播放期间每 5 秒同步一次位置，
订阅超时会自动清理，回调连接失败也会立即移除失效订阅。
新订阅要求 `NT: upnp:event`，续订只接受 `SID` 和 `TIMEOUT`；首次
`ConnectionManager` 事件会带上协议能力和当前连接 ID，便于严格校验 GENA 的投屏客户端完成初始化。

### DIAL 应用发现

SSDP 同时响应 `urn:dial-multiscreen-org:service:dial:1`，并提供 `/dial/device.xml`、
`/apps/MTGALauncherTV`。DIAL 客户端可以查询状态、POST 启动桌面或 DELETE 停止应用；设备描述的
HTTP 响应会带 `Application-URL`，首次启动返回 `201 Created` 和 `Location`，重复启动返回 `200 OK`。
POST 正文会作为 `additionalData` 保留在状态响应中，DELETE 会清除它并停止当前播放；媒体传输仍使用 DLNA 或 AirPlay。

DLNA AVTransport 还提供媒体信息、设备能力、传输设置和当前可用动作查询；RenderingControl 的
`SetVolume` 会同步到当前 `MediaPlayer` 的左右声道音量。

AirPlay URL 视频使用同一个 `CastPlaybackActivity` 播放器，支持 `POST /play` 的
`Content-Location` 和 `Start-Position`；请求中的 `User-Agent`、`Referer`、`Cookie`、
`Authorization`、`Accept`、`Accept-Language`、`Origin` 和 `Range` 会随媒体 URL 传给
API19 `MediaPlayer`，并处理 `/rate`、`/scrub`、`/stop` 控制。

AirPlay 2 原生音频会读取 `streams[].shk`，按 RTP 时间戳和 SSRC 作为 AAD，解密负载后的
ChaCha20-Poly1305 音频包；`type=103` buffered 音频通过 TCP 长度帧接收，并在发送端关闭后
继续监听同一数据端口，允许切歌、跳转或 Wi-Fi 重连恢复音频；旧 AirPlay 1
音频继续使用 FairPlay 派生的 AES-CBC 路径。实时 RTP 兼容 RFC2198 冗余 payload type `97`，
会先保留明文冗余头，再解密拼接的音频负载，最后丢弃冗余旧帧，仅把当前帧送入解码器。
会话 SETUP 会返回独立的 event TCP 端口，服务接受 RECORD 和后续事件连接。真实 Apple
设备联调仍是发布前验证项；事件连接使用配对后的 `Events-Salt` HomeKit 帧密钥，并对
建立连接后主动发送 `updateInfo`，随后对收到的 RTSP 事件请求返回 200 响应。`/command` 中的播放/暂停命令会控制原生音频流，
绝对位置命令转发到当前 URL 播放器；原生 AirPlay 音频位置命令会清空旧缓冲并等待新的 RTP 锚点，停止命令会结束当前镜像、音频和 URL 播放。`/command` 也接受 AirPlay 2 的
`updateMRNowPlayingInfo` 与 `updateMRPlaybackState`，并将标题、艺术家、专辑、进度和封面同步到后台服务通知；AirPlay 1 的
DMAP `SET_PARAMETER` 元数据路径同样受支持。
AirPlay 2 的 `POST /feedback` 会返回当前音频、镜像流的端口和
`streamID`，并处理 `FLUSHBUFFERED` 与 `SETMAGICCOOKIE`，让缓冲音频在切歌或跳转后
及时清空本地播放队列。

AirPlay 2 远程控制会先以 type 130 建立独立的 MediaRemote 数据端口。该端口使用
HAP DataStream 密钥和 32 字节数据帧，载荷中的 MRP protobuf 命令会接入现有播放、
暂停、停止、绝对跳转、15/30 秒快进快退、相对跳转和音量回调；`POST /feedback` 会持续返回该端口，便于发送端重连。
收到 MediaRemote 的停止状态时会释放原生音频、URL 视频和图片会话；播放与暂停状态会同步到当前活动媒体路径。
type 130 的 `SET_STATE_MESSAGE` 和 `SET_ARTWORK_MESSAGE` 会把标题、艺术家、专辑、进度和封面同步到后台媒体通知。
连接初始化阶段会确认 `DEVICE_INFO_MESSAGE`、`SET_CONNECTION_STATE_MESSAGE` 和
`CLIENT_UPDATES_CONFIG_MESSAGE`；发送端请求 `GET_STATE_MESSAGE` 时返回当前 MRP 播放状态和媒体信息。
事件通道完成初始 `updateInfo` 响应后保持加密长连接。电视端媒体按键会通过该通道发送 `modernMediaRemoteCommand`，可反向控制发送端的播放、暂停、停止、上一首和下一首；发送端的播放状态与元数据仍通过主控制通道上报。

该服务不实现 Miracast，也不修改系统投屏应用。卸载 MTGA LauncherTV 会同时移除其投屏服务。

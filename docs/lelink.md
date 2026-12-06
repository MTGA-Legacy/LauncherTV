# 乐播 / Lelink 接收端

MTGA LauncherTV 现在内置 Lelink v1 接收层，代码位于
`launcher/src/main/java/org/cosinus/launchertv/LelinkReceiver.java`。实现参考了
[macast-lelink-plugin](https://github.com/ukewu/macast-lelink-plugin) 的 MIT 许可协议笔记，
按 Java 和 Android API 19 重新实现，没有复制其 Python 运行时。

## 已接入

- UDP `25353` 的 `magic-number:PTBL` 发现和 `vv=0` 接收端公告；
- HTTP URL 推送：`/server-info`、`/play`、`/send_videoInfo`；`/play` 同时接受正文参数、HTTP 头中的 `Content-Location`/`Content-URLID`，以及直接 JSON 正文；JSON 推送中的 `header`/`headers`、顶层常见请求头和 HTTP 请求头中的 `User-Agent`、`Referer`、`Cookie` 等会合并后随 URL 传给 API19 `MediaPlayer`；
- 发现同时兼容 UDP `25353` PTBL 和 `_leboremote._tcp.local` mDNS；
- 能力探测兼容：`/lelink-player-info`、`/lelink-playinfo`、`/lelink-info`；`/playback-info` 和 `/scrub` 返回动态播放进度；
- 播放控制：`/rate`、`/scrub`、`/stop`、`/app_stop_url`、`/close_cast`，以及 `/add_volume`、`/sub_volume`、`/volume_up`、`/volume_down`；
- `/scrub`、音量控制和 `/playback-info` 会返回当前播放位置、时长、状态和音量，供发送端更新进度条；
- `/reverse` 长连接事件通道：101 升级后持续发送播放状态、URL ID、时长和位置；`/scrub` 同时接受查询参数和正文参数；
- Lelink v1 镜像：RTSP/HTTP `GET`、`ANNOUNCE`、`SETUP`、`RECORD`、`GET_PARAMETER`、`SET_PARAMETER`、`TEARDOWN` 和私有 128 字节帧头；`/stream.xml` 与 `/stream` 分别返回显示能力和媒体端口描述，镜像数据连接可处理发送端插入的 HTTP 控制请求；收到 `stream-time` 时按 HappyCast v1 规则解密 IDR 帧并转换为 Annex-B H.264；
- 镜像 AAC-ELD 音轨：解析 44.1 kHz 双声道、每帧 480 个采样的 SDP；为 RTP/UDP 协商独立音频端口，按 RTP 序号去重后复用 API 19 `MediaCodec` 解码和 `AudioTrack` 输出；
- H.264 SPS/PPS 配置、Annex-B 帧和 API19 `MediaCodec` 解码；
- 镜像数据 TCP 连接会校验其发送端 IP 必须与视频 RTSP 会话相同，其他主机的连接会被关闭；
- 与现有 DLNA、AirPlay 1 共用后台服务，但端口和发现协议相互独立。

## 当前边界

- 与系统乐播并行时，UDP `25353` 在 bind 前启用 `SO_REUSEADDR`；若系统服务仍独占该端口，Lelink mDNS 与动态 HTTP/RTSP 端口继续运行，PTBL UDP 搜索不可用；
- 只声明 Lelink v1（`vv=0`）；Lelink v2 的 SRP6、Ed25519 和 ChaCha20 加密通道没有伪装成已完成；
- 目前只接入公开实现验证过的 AAC-ELD 44.1 kHz 双声道镜像音轨，并为媒体、控制、时钟端口预留连续的 RTP/UDP 端口；其他镜像音频格式、触控反控和 H.265/HEVC 镜像尚未接入；
- URL 播放实际支持的编码、HLS 和 DRM 仍由电视 API19 `MediaPlayer` 决定。

本功能和原有投屏服务一起随 `CastReceiverService` 开机启动并保持后台运行。

音频 RTP/SDP 行为参考 [Nubia Link Linux](https://github.com/wangshuo1468/nubia-link-linux) 的 Apache-2.0 开源实现；本项目按 Android Java / API 19 接收和解码路径独立实现，没有复制其 FFmpeg 解码器代码。

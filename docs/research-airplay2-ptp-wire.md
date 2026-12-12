# AirPlay 2 PTP 时间链路核对

调研日期：2026-12-05。本文核对当前 `codex/simple-api19` 的 PTP SETUP 响应、时间头和音频时间通知包。只记录可追溯的公开源码与抓包说明；tvpipe 文档中的行为不是 Apple 官方规范，须按其注明的证据等级理解。

## 结论

1. **响应头为接收端时钟提供映射入口。** tvpipe 记录 `X-Apple-RequestReceivedTimestamp` 和 `X-Apple-ProcessingTime` 都是接收端时钟的十进制毫秒；发送端将它们用于映射接收端时钟与自己的 PTP timeline。初始 `/info` 响应和后续响应都可提供校准值；此方法本身不需要绑定 UDP 319/320。[tvpipe 时间映射说明](https://github.com/mitsuhiko/tvpipe/blob/22111c0007e4241d7426b7c9e0e54f9859df8c0f/docs/airplay-mirroring.md#L926-L965)、[实现](https://github.com/mitsuhiko/tvpipe/blob/22111c0007e4241d7426b7c9e0e54f9859df8c0f/crates/tvpipe/src/airplay/timing.rs#L1-L10)
2. **头应覆盖 PTP 会话中的后续响应。** tvpipe 将同一组头加在每个响应上，并在读取 `/feedback` 响应时重新校准锚点，若新值落后于本地投影则保持时钟单调。[抓包记录与规则](https://github.com/mitsuhiko/tvpipe/blob/22111c0007e4241d7426b7c9e0e54f9859df8c0f/docs/airplay-mirroring.md#L391-L394)、[重锚逻辑](https://github.com/mitsuhiko/tvpipe/blob/22111c0007e4241d7426b7c9e0e54f9859df8c0f/crates/tvpipe/src/airplay/timing.rs#L49-L55)
3. **AirPlay 2 RTCP PTP announce 是 28 字节 `0xD7` 包。** openairplay 解析出 `senderRtpTimestamp` 位于偏移 4，发送端单调纳秒时钟（大端 64 位）位于偏移 8，`playAtRtpTimestamp` 位于偏移 16，Clock Identity 位于偏移 20。PTP announce 不等同于 AirPlay 1 的 NTP `0xD4` 包。[openairplay RTCP 解析](https://github.com/openairplay/airplay2-receiver/blob/6c343d3679ddb561c61566985acaaf587d0a3bd3/ap2/connections/control.py#L44-L85)
4. **`SETRATEANCHORTIME` 给出播放速率、RTP 时间和网络时间锚点。** openairplay 的媒体层把 `networkTimeSecs` 与 64 位 `networkTimeFrac` 组合成远端 monotonic 纳秒，并记录 `networkTimeTimelineID` 与 `rtpTime`；它的注释说明要把远端 monotonic 时间关联到本地 PTP 时间，不能直接把该值当作本机 `System.nanoTime()`。[openairplay 锚点字段处理](https://github.com/openairplay/airplay2-receiver/blob/6c343d3679ddb561c61566985acaaf587d0a3bd3/ap2/connections/session_properties.py#L81-L109)
5. **字段单位来自公开实现注释，不是官方 AirPlay 规格。** openairplay 将 `networkTimeFrac` 的单位写为 `1/2^64` 秒；tvpipe 的 PTP 时间头则使用毫秒并把毫秒转换为 32.32 秒。这两种表示不能直接互换，必须先还原秒数，再按目标时钟映射。[openairplay 字段](https://github.com/openairplay/airplay2-receiver/blob/6c343d3679ddb561c61566985acaaf587d0a3bd3/ap2/connections/session_properties.py#L95-L103)、[tvpipe 固定点转换](https://github.com/mitsuhiko/tvpipe/blob/22111c0007e4241d7426b7c9e0e54f9859df8c0f/crates/tvpipe/src/airplay/timing.rs#L18-L55)
6. **gPTP `correctionField` 必须按有符号数读取。** IEEE 1588 的 `correctionField` 是以 `2^-16` 纳秒为单位的有符号 64 位值；负校正若按无符号数解释，会把一个小的路径校正变成巨大的正偏移。Follow_Up 还必须匹配待处理 Sync 的 sequenceId 和 source clock identity，避免把其他时钟的时间戳套到当前会话。
7. **单播时序需要 Signaling 请求。** Music Assistant 的 AirPlay 2 PTP 实现会向发送端的 UDP 320 端口发送 `REQUEST_UNICAST_TRANSMISSION` TLV，分别申请 Announce、Sync 和 Delay_Resp；发送端回 Grant 后才会持续把时序报文单播给该接收端。当前实现会在 gPTP 接收器启动及每 30 秒续租一次，并继续接受已有的多播或直接单播报文。
8. **Pdelay 是独立的链路可用性探测。** 公开发送端在 gPTP 会话中可能发送 `Pdelay_Req`；接收端应在 319 端口返回 `Pdelay_Resp`，再在 320 端口返回 `Pdelay_Resp_Follow_Up`。这组报文不改变媒体时间映射，但缺失时某些发送端会把链路判为不可用。
9. **Pdelay_Req 的标准长度是 44 字节。** 它只有 34 字节 PTP 头和 10 字节 originTimestamp；接收端返回的 `Pdelay_Resp`/`Pdelay_Resp_Follow_Up` 才扩展为 54 字节并附带 requestingPortIdentity。
10. **单播 Signaling 的 targetPortIdentity 应跟随 Announce。** 首次请求可以使用全零通配身份；收到发送端的 sourcePortIdentity 后，续租请求应复制这 10 字节身份，避免严格实现忽略目标不明确的请求。
11. **Announce 的两个时钟身份不能混用。** `grandmasterIdentity` 标识选定的时间线，而 PTP 头部的 `sourcePortIdentity.clockIdentity` 标识当前报文发送源；桥接/中继场景中两者可能不同，Sync 校验应优先匹配后者。
12. **Delay_Req 不应跟随每个 Sync 发送。** Sync/Follow_Up 可以是 125 ms 周期，而 Delay_Req 通常是约 1 秒周期；接收端应保留一个有超时的待处理请求，并用 Follow_Up 的单向样本作为等待期间的临时映射。

## 当前实现对照

| 项目 | 当前代码 | 证据结论 |
|---|---|---|
| `X-Apple-RequestReceivedTimestamp` | 每个 HTTP/RTSP 响应都写入 | 十进制毫秒，来自接收端自己的单调时钟；`GET /info` 阶段即可供发送端建立接收端时钟映射，不代表发送端 PTP 绝对时间 |
| `X-Apple-ProcessingTime` | 每个 HTTP/RTSP 响应都按请求读取完成后的实际处理耗时写入 | 十进制毫秒；接收时间加处理耗时近似响应生成时刻 |
| 后续响应头 | 每个 HTTP/RTSP 响应统一添加 | 发送端可从初始 `/info` 和后续 `/feedback` 响应读取时钟校准值 |
| `timingPeerInfo.ClockID` | 已返回 | 生成稳定本地 ID |
| `timingPeerInfo.ClockPorts` | 当前未返回 | 字段是 `{peer ID: PTP port number}`；公开实现将它解释为本设备面向该 peer 使用的 PTP 逻辑端口号，示例值有 `32787`。它不是 UDP 319/320。当前接收端没有可通告的 gPTP PortIdentity，因此继续省略，不伪造端口值 |
| AirPlay `0xD7` | `AudioStreamReceiver` 校验版本及 28 字节包长，解析 RTP、发送端单调纳秒时钟与 Clock Identity，并用收包单调时间估算偏移 | 仅接受当前音频控制端地址；字段偏移来自公开 sender 实现；单向收包延迟使偏移估算不精确 |
| AirPlay `0xD4` | 校验 20 字节 NTP sync；解析无延迟 RTP、NTP 时间和带输出延迟的 RTP；若 timing exchange 有新鲜发送端偏移，则用 NTP 时间细化无延迟参考锚点 | AirPlay 1 NTP 和 AirPlay 2 PTP 字段不能混用；NTP 偏移仍受交换延迟和有效期影响 |
| `SETRATEANCHORTIME` | timeline ID 与新鲜 `0xD7` Clock Identity 匹配时，将 `networkTimeSecs` 与 64 位 `networkTimeFrac`（1/2^64 秒）映射成本机 monotonic 锚点；否则用 RTSP 到达时间回退 | 使用 networkTimeSecs/networkTimeFrac 排程有依据，但偏移依赖单向包到达估算，不是完整 PTP 校时 |

当前代码位置：`AirPlayServer.Connection.run()` 记录请求读取完成后的单调毫秒并给响应加实际处理耗时；`timingPeerInfo()` 返回 ClockID 但没有 ClockPorts；`AudioStreamReceiver.receive()` 解析 `0xD7` PTP、`0xD4` NTP 和 `0x56` 重传响应，`PtpClockMapper` 及 `TimingClient` 将匹配的时间估算到本机单调时钟。

## 已完成调整

1. 所有 HTTP/RTSP 响应都返回接收端单调毫秒时间和实际处理耗时，包括 PTP 协商前的 `/info`。
2. `ClockPorts` 继续省略。参考资料已说明它是 PTP 逻辑端口映射，但当前接收端没有运行对应的 gPTP 时序端口，不能虚构一个值。
3. `0xD7` announce 现已按 AirPlay 固定 28 字节布局和字段位置解析；偏移 8–15 按发送端单调纳秒时钟读取，匹配的 clock identity 可建立近似的一向时间偏移，供 `SETRATEANCHORTIME` 使用，偏移过期或 ID 不匹配时回退到本机到达时间。
4. `0xD4` sync 现已按 AirPlay 的固定 20 字节布局解析；AirPlay 1 timing exchange 提供新鲜偏移时，播放线程使用无延迟 RTP 字段更新锚点，不清空队列，音频包自身的输出延迟自然保留。

## 后续实施路径

1. `SETRATEANCHORTIME` 的定义是：某个 PTP timeline 上的 network time 对应要播放的 RTP 时间。必须先有从该 timeline 到本机 monotonic 时钟的有效映射，才能把它转换成 AudioTrack 的目标时间；当前代码仍将 RTP 锚点设为收到控制消息时的本机时刻。
2. 用双向 gPTP Sync/Follow_Up 与 Delay_Req/Resp 交换替换单向到达偏移估算，再验证 Android 4.4 设备上的时钟精度和长时间漂移。
3. 只有实现 gPTP 时序与 PortIdentity 后，才加入 `ClockPorts`；不要把 UDP 319/320 填入该 plist 字段。

以上近似映射由公开字段语义和包到达时刻组合推导，不是 Apple 官方规范或完整 PTP 实现。网络抖动会形成单向偏移误差；精确同步仍需双向 gPTP 和真实 Apple 发送端、Android 4.4 设备联调。

## 参考来源

- [tvpipe AirPlay mirroring 时钟格式、PTP 锚点与真实 Apple TV 会话](https://github.com/mitsuhiko/tvpipe/blob/22111c0007e4241d7426b7c9e0e54f9859df8c0f/docs/airplay-mirroring.md#L391-L394)：所有响应中的毫秒时间头与反馈重锚说明。
- [tvpipe PTP 头映射实现](https://github.com/mitsuhiko/tvpipe/blob/22111c0007e4241d7426b7c9e0e54f9859df8c0f/crates/tvpipe/src/airplay/timing.rs#L49-L55)：毫秒解析、锚点生成。
- [openairplay RTCP PTP/NTP 包解析](https://github.com/openairplay/airplay2-receiver/blob/6c343d3679ddb561c61566985acaaf587d0a3bd3/ap2/connections/control.py#L44-L85)：PTP PT、包长、RTP/PTP/Clock Identity offsets。
- [openairplay `SETRATEANCHORTIME` 字段解析](https://github.com/openairplay/airplay2-receiver/blob/6c343d3679ddb561c61566985acaaf587d0a3bd3/ap2/connections/session_properties.py#L81-L109)：锚点概念、字段单位与远端时钟域。
- [cidermill-airplay `RateAnchor`](https://docs.rs/cidermill-airplay/latest/cidermill_airplay/audio/control/struct.RateAnchor.html)：明确定义 `SETRATEANCHORTIME` 的 network time、RTP 时间与 timeline ID 关系。
- [openairplay timing peer SETUP 示例](https://github.com/openairplay/airplay2-receiver/blob/6c343d3679ddb561c61566985acaaf587d0a3bd3/ap2-receiver.py#L211-L224)：明确区分 legacy `timingPort` 与 PTP `timingPeerInfo`，但不实现完整 ClockPorts。
- [cidermill-airplay `TimingPeerInfo`](https://docs.rs/cidermill-airplay/latest/cidermill_airplay/audio/control/struct.TimingPeerInfo.html)：将 `ClockPorts` 定义为 peer ID 到本机 PTP 逻辑端口号的映射；文档说明接收端字段形状来自 tvOS 26 观察。
- [raspair PTP entertainment group 示例](https://github.com/pmdroid/raspair/blob/d184c10a1917b331329ab112a4f5a06111d8d783/apps/airplay-rs/docs/ENTERTAINMENT_GROUPS.md)：SETUP/peer 样例中的 `ClockPorts` 值为 `32787`，可见其不是 UDP 319/320。
- [Music Assistant AirPlay CLI PTP 实现](https://github.com/music-assistant/airplay-cli/blob/main/src/ap2_ptp.c)：区分 PTP event/general 传输的 UDP 319/320 与时序包中的 PTP port identity。

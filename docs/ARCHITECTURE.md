# TS6 安卓客户端架构说明

## 模块分层

1. **协议与信令层（`:ts6-proto`）**
   - 不依赖 Android SDK 或 WebRTC，纯 Kotlin JVM 实现，可快速通过 JUnit 进行协议与状态机回归测试。
   - 依赖注入接口 `Ts6Transport` 将底层 UDP/加密/身份/语音与 TS6 视频直播信令完全解耦。

2. **WebRTC 媒体层（`app/core/WebRtcStreamEngine.kt`）**
   - 负责创建 `PeerConnectionFactory`（Unified Plan）、硬件 H.264 编解码器与 `EglBase`。
   - 对远端 Offer 和本地 Answer 自动调用 `SdpNormalizer`，解决 TS6 桌面客户端与移动端 `libwebrtc` 之间的已知差异。

3. **状态与表现层（`vm/` + `ui/`）**
   - `Ts6ViewModel` 通过 `StateFlow<Ts6UiState>` 驱动 Jetpack Compose 界面。
   - 延续 `ts3-android-client` 的经验：内置 `DiagLog`（时间戳 + 一键复制），避免真机联调时黑盒排障。

## TS6 视频直播信令时序（观看端）

1. 服务器推送 `client_is_streaming=1` → 客户端调用 `requeststreaminfo` 获取流详情（或直接收到 `notifystreamstarted`）。
2. 用户点击观看 → `StreamSessionManager.requestWatch()` 发送 `joinstreamrequest`（`is_remove=0`）。
3. 主播响应 → 收到 `notifyrespondjoinstreamrequest`（含 `offer` SDP）。
4. `WebRtcStreamEngine` 对 Offer 进行 H.264 profile 兼容处理并生成 Answer，通过 `SdpNormalizer.syncSessionVersion()` 对齐 `o=` 版本号后以 `streamsignaling`（`cmd="answer"`）回发。
5. 双方通过 `streamsignaling`（`cmd="iceCandidate"`，协议名强制小写）交换候选地址；早于 Offer 到达的候选会在 `StreamSessionManager` 内自动缓冲。
6. 切频道或退出时发送 `joinstreamrequest`（`is_remove=1`）并释放 `PeerConnection`。

# GemiSpeak

> **第三方的 TeamSpeak 6（TS6）安卓开发版客户端** —— 支持实时语音通话、TS6 P2P 视频直播/屏幕共享观看、服务器收藏、4×2 桌面小组件与 DeepSeek 蓝白 / 深色双主题。

- 包名：`com.gemispeak`（Debug 版：`com.gemispeak.debug`）
- 当前版本：`v1.0.0`（`versionCode = 100`）
- 架构支持：`arm64-v8a`（Android 8.0 / API 26+）
- 更新记录：详见 [CHANGELOG.html](https://htmlpreview.github.io/?https://github.com/fhfzfy1231/gemispeak/blob/main/CHANGELOG.html)

> **安全说明**：本仓库已移除所有私有服务器地址、TURN 中继地址、用户名、密码与签名密钥。如需在移动流量（对称型 NAT）环境下观看 TS6 视频直播，请在应用内 **语音设置 → 启用 TURN 中继** 中自行填写你的 TURN 服务器信息。

---

## 主要功能

- **真实 TS6 / TS3 服务器联机**
  - 基于纯 Java `ts3j` + `concentus` 协议栈与 Rust 原生核心（`libts6_core.so`）
  - 本地持久化 Ed25519 身份（`identity.ini`），支持频道树、带密码频道、频道聊天
  - 断线重连防串号与 `disconnectBlocking` 退出清理，避免残留 Ghost UID
- **双向 Opus 语音引擎（48 kHz 单声道 / 20 ms 帧）**
  - 说话状态圆点指示（静音变红、说话实心、空闲空心）
  - 实时 dBFS 电平表、**VAD 语音激活检测**（3 dB 滞回 + 350 ms 保持）与 **ZCR 人声频率过滤**
  - 麦克风增益调节、闭麦（`client_input_muted`）、**闭耳 / 关闭音频输出**（`client_output_muted`）
  - 扬声器 / 听筒 / 蓝牙路由切换（自动避开耳机麦克风上的重复 AEC/NS）
- **TS6 P2P 视频直播 / 屏幕共享观看**
  - 完整 `STREAM_P2P` 信令（`requeststreaminfo`、`joinstreamrequest`、`streamsignaling`）
  - 硬件 H.264 编解码（`io.github.webrtc-sdk:android:125.6422.06.1`）
  - `SdpNormalizer` 互通规范化（`o=` 会话版本对齐、小写 `udp`/`tcp` 候选、`m=audio` 检测等）
  - 支持自定义 **TURN 中继**（解决移动网络对称型 NAT 无法打洞的问题）
  - 点击直播画面自动收起/展开顶部横幅；进入全屏自动切换横屏并隐藏系统栏
- **服务器收藏与一键连接**
  - 本地持久化收藏列表，支持添加、编辑、删除与一键直连
- **4×2 桌面小组件与前台通知栏**
  - 桌面小组件（横 4 × 高 2）实时显示当前服务器与说话成员，支持未连接时一键重连、已连接时快捷闭麦/闭耳/切换输出模式
  - 点击小组件空白区域直接回到通话界面，不重置回连接页
  - 前台常驻通知栏实时展示当前服务器与正在说话的成员
- **界面与诊断**
  - **DeepSeek 蓝（`#4D6BFE`）+ 白**浅色主题，支持一键切换深色模式并持久化
  - 内置时间戳诊断日志与崩溃日志持久化（`last-crash.log`），支持一键导出到 `Download/` 并复制/分享

---

## 目录结构

```text
gemispeak/
├── .github/workflows/build.yml   # GitHub Actions CI（单元测试 + Debug APK）
├── docs/ARCHITECTURE.md          # 架构设计与 TS6 直播信令时序说明
├── CHANGELOG.html                # 可视化版本更新日志（支持浅/深色切换）
├── ts6-core-rs/                  # Rust JNI 原生核心（arm64-v8a）
│   ├── Cargo.toml
│   └── src/lib.rs                # 协议辅助与 JNI 桥接
├── ts6-proto/                    # 纯 Kotlin JVM 协议与信令模块（零 Android 依赖）
│   ├── src/main/kotlin/org/ts6native/proto/
│   │   ├── Ts6Command.kt         # TS 命令行编解码与 9KB 上限校验
│   │   ├── MiniJson.kt           # 轻量 JSON 解析/序列化
│   │   ├── StreamModels.kt       # 直播流与信令数据模型
│   │   ├── SdpNormalizer.kt      # WebRTC SDP/ICE 互通规范化
│   │   ├── Ts6StreamProtocol.kt  # TS6 直播信令编解码
│   │   ├── Ts6Transport.kt       # 传输层抽象接口
│   │   └── StreamSessionManager.kt # 直播发现、观看、ICE 缓冲与退流状态机
│   └── src/test/                 # JUnit 4 单元测试
└── app/                          # Android 客户端（Jetpack Compose + Material 3）
    ├── libs/                     # 复用的纯 Java 依赖（ts3j / concentus 等）
    └── src/main/
        ├── jniLibs/arm64-v8a/libts6_core.so
        ├── kotlin/org/ts6native/app/
        │   ├── core/             # AudioEngine / RealTsClient / WebRtcStreamEngine /
        │   │                     # FavoriteStore / IdentityStore / DiagLog /
        │   │                     # Ts6SessionService / Ts6WidgetProvider / RustCore
        │   ├── vm/Ts6ViewModel.kt
        │   └── ui/               # ConnectScreen / ServerScreen / StreamPlayerView /
        │                         # DiagLogScreen / Theme / MainActivity
        └── res/                  # 启动图标、4×2 小组件布局与资源
```

---

## 自定义 TURN 中继配置

当手机使用移动蜂窝网络（通常为对称型 NAT）时，直连 P2P 直播可能无法完成 ICE 打洞。你可以在自己的服务器上部署 `coturn` 等 TURN 服务，然后在应用内填入：

1. 打开应用 → 进入 **语音设置**
2. 开启 **启用 TURN 中继（流量看直播）**
3. 填写以下字段并保存：
   - **TURN 地址**：`turn:<你的服务器域名或IP>:3478`
   - **用户名**：`<你的 TURN 用户名>`
   - **密码**：`<你的 TURN 密码>`

`coturn` 配置示例参考（`/etc/turnserver.conf`）：

```ini
listening-port=3478
external-ip=<你的公网IP>
min-port=49152
max-port=49252
realm=<你的域名>
lt-cred-mech
user=<用户名>:<密码>
no-tls
no-dtls
```

---

## 本地构建

### 环境要求

- JDK 17
- Android SDK 34（Build-Tools 34.0.0）
- Gradle 8.9
- （可选，仅在修改 `ts6-core-rs` 时需要）Rust + `aarch64-linux-android` target + Android NDK r27

### 常用命令

```bash
# 运行纯 Kotlin 协议层单元测试
gradle :ts6-proto:test

# 运行 Rust 核心单元测试
cd ts6-core-rs && cargo test && cd ..

# 编译 Debug APK
gradle :app:assembleDebug

# 编译 Release APK（通过环境变量传入签名信息，切勿硬编码到仓库）
export GEMISPEAK_STORE_PASS="<store_password>"
export GEMISPEAK_KEY_ALIAS="AkagiZen"
export GEMISPEAK_KEY_PASS="<key_password>"
gradle :app:assembleRelease
```

---

## 开源致谢与许可说明

| 参考仓库 | 角色与借鉴点 | 许可证 |
|---|---|---|
| [`fhfzfy1231/ts3-android-client`](https://github.com/fhfzfy1231/ts3-android-client) | 纯 Java 协议栈复用（`ts3j.jar` + `concentus.jar`）与诊断日志设计 | Apache-2.0 |
| [`HoneyBBQ/teamspeak-js`](https://github.com/HoneyBBQ/teamspeak-js) | TS6 `STREAM_P2P` 信令与桌面端 SDP 互通文档参考 | MIT |
| [`KorppuJauho/pocketts`](https://github.com/KorppuJauho/pocketts) | 验证了 `io.github.webrtc-sdk:android` + STUN 互通方案（**未拷贝 GPL 源码**） | GPL-3.0 |
| `flamme-demon/TS6_Droid` | Jetpack Compose + 前台服务架构参考 | 开源 |
| `teamspeak/teamspeak6-server` | 官方服务端与生态参考 | 官方 |

本项目为**第三方非官方开发版**，与 TeamSpeak Systems GmbH 或 Google 无关。

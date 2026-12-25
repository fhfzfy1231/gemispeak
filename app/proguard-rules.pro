# 保留 WebRTC JNI 类，避免混淆导致运行时崩溃
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**

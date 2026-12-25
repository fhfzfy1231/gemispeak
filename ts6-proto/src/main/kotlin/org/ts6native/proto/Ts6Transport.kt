package org.ts6native.proto

/**
 * 传输层抽象接口：
 * 可直接桥接用户现有的 `ts3j.jar`（纯 Java 协议栈，零 NDK），
 * 也可在后续替换为 Rust `tsclientlib/tslib` JNI 桥接层。
 */
interface Ts6Transport {
    val isConnected: Boolean
    val myClientId: Int
    val serverCapabilities: ServerCapabilities

    /** 发送一条 TeamSpeak 命令。 */
    fun sendCommand(command: Ts6Command)

    /** 申请一个唯一 return_code。 */
    fun nextReturnCode(): String

    /** 根据 clientId 获取已知昵称。 */
    fun resolveNickname(clientId: Int): String = "User#$clientId"
}

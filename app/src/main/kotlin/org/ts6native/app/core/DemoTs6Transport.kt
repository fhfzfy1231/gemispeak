package org.ts6native.app.core

import org.ts6native.proto.ServerCapabilities
import org.ts6native.proto.Ts6Command
import org.ts6native.proto.Ts6Transport
import java.util.concurrent.atomic.AtomicInteger

/**
 * 初版 TS6 传输适配器骨架。
 *
 * 接入真实服务器时：
 * - 方案 A（推荐，零 NDK）：将 `fhfzfy1231/ts3-android-client/app/libs/` 下的
 *   `ts3j.jar` + `concentus.jar` + `bcprov` + `dnsjava` 复制到本工程 `app/libs/`，
 *   在此类中通过 `ts3j` 发送原生命令行并把 `notify*` 回调转发给 `StreamSessionManager.handleNotification()`。
 * - 方案 B（原生高性能）：接入 Rust `tsclientlib/tslib` JNI 桥接。
 */
class Ts3jTransportStub : Ts6Transport {
    private val seq = AtomicInteger(0)

    override var isConnected: Boolean = false
        private set

    override var myClientId: Int = 0
        private set

    override var serverCapabilities: ServerCapabilities = ServerCapabilities(setOf("STREAM_P2P"))
        private set

    private val nicknames = mutableMapOf<Int, String>()

    fun connectLocalPreview(nickname: String) {
        isConnected = true
        myClientId = 101
        nicknames[101] = nickname
        nicknames[102] = "Host_PC"
        nicknames[103] = "Teammate"
        DiagLog.info("Transport", "已进入本地预览连接模式（预留 ts3j.jar / Rust tslib 真实传输接入点）")
    }

    fun disconnect() {
        isConnected = false
        myClientId = 0
        DiagLog.info("Transport", "传输连接已断开")
    }

    override fun sendCommand(command: Ts6Command) {
        DiagLog.info("TX", command.encode().take(240))
    }

    override fun nextReturnCode(): String = "ts6-${seq.incrementAndGet()}"

    override fun resolveNickname(clientId: Int): String = nicknames[clientId] ?: "User#$clientId"
}

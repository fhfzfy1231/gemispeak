package org.ts6native.proto

/** TS6 流来源类型：1=摄像头，2=屏幕共享。 */
enum class StreamSource(val wireType: Int) {
    CAMERA(1),
    SCREEN(2);

    companion object {
        fun fromWire(value: Int?): StreamSource =
            entries.firstOrNull { it.wireType == value } ?: SCREEN
    }
}

/** TS6 媒体传输模式。目前标准 TS6 服务端均使用 P2P（mode=1）。 */
enum class StreamTransport(val wireMode: Int) {
    P2P(1),
    UNKNOWN(0);

    companion object {
        fun fromWire(value: Int?): StreamTransport =
            if (value == null || value == 1) P2P else UNKNOWN
    }
}

/** 服务端能力声明，用于判断是否支持 TS6 流扩展。 */
data class ServerCapabilities(
    val extensions: Set<String> = emptySet(),
) {
    val supportsP2pStreams: Boolean
        get() = extensions.any { it.equals("STREAM_P2P", ignoreCase = true) }
}

/** 频道内正在进行的一个直播流信息。 */
data class StreamInfo(
    val streamId: String,
    val ownerClientId: Int,
    val ownerNickname: String = "",
    val name: String = "Screen",
    val source: StreamSource = StreamSource.SCREEN,
    val transport: StreamTransport = StreamTransport.P2P,
    val bitrateKbps: Int = 2500,
    val hasAudio: Boolean = true,
    val paused: Boolean = false,
)

/** ICE 候选地址（WebRTC 互通格式）。 */
data class IceCandidateData(
    val candidate: String,
    val sdpMid: String? = "0",
    val sdpMLineIndex: Int? = 0,
)

/** 收到的 `streamsignaling` 消息。 */
data class StreamSignal(
    val streamId: String,
    val fromClientId: Int,
    val command: String,
    val args: Map<String, Any?>,
) {
    val sdp: String?
        get() = (args["offer"] ?: args["answer"] ?: args["sdp"]) as? String

    val candidate: IceCandidateData?
        get() {
            val sdpLine = (args["sdp"] ?: args["candidate"]) as? String ?: return null
            val mid = (args["mid"] ?: args["sdp_mid"])?.toString()
            val mLine = ((args["mLine"] ?: args["sdp_mline_index"]) as? Number)?.toInt()
            return IceCandidateData(sdpLine, mid, mLine)
        }
}

/** 他人请求观看本机推流的入站请求。 */
data class IncomingJoinRequest(
    val streamId: String,
    val viewerClientId: Int,
    val viewerNickname: String = "",
    val message: String = "",
)

/** TS6 流协议相关异常。 */
open class Ts6StreamException(message: String) : RuntimeException(message)

class StreamsUnsupportedException(
    message: String = "当前服务器未声明 STREAM_P2P 扩展，可能为 TeamSpeak 3 服务器",
) : Ts6StreamException(message)

class StreamTransportUnsupportedException(
    message: String = "仅支持 P2P 模式的 TS6 直播流",
) : Ts6StreamException(message)

class StreamPayloadTooLargeException(
    val actualBytes: Int,
    val limitBytes: Int = Ts6Command.MAX_COMMAND_BYTES,
) : Ts6StreamException("信令命令行过长: $actualBytes bytes > $limitBytes bytes")

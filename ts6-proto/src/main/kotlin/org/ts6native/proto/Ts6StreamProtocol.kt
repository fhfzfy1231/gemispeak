package org.ts6native.proto

/**
 * TeamSpeak 6 视频直播/屏幕共享命令与通知构造/解析器。
 */
object Ts6StreamProtocol {
    /** TeamSpeak 官方 STUN 服务器列表。 */
    val DEFAULT_STUN_SERVERS = listOf(
        "stun:turn.teamspeak.com:3478",
        "stun:turn2.teamspeak.com:3478",
    )

    // 命令名常量
    const val CMD_SETUP_STREAM = "setupstream"
    const val CMD_STOP_STREAM = "stopstream"
    const val CMD_JOIN_STREAM_REQUEST = "joinstreamrequest"
    const val CMD_RESPOND_JOIN_REQUEST = "respondjoinstreamrequest"
    const val CMD_REQUEST_STREAM_INFO = "requeststreaminfo"
    const val CMD_STREAM_SIGNALING = "streamsignaling"

    // 通知名常量
    const val NOTIFY_STREAM_STARTED = "notifystreamstarted"
    const val NOTIFY_STREAM_STOPPED = "notifystreamstopped"
    const val NOTIFY_JOIN_REQUEST = "notifyjoinstreamrequest"
    const val NOTIFY_RESPOND_JOIN_REQUEST = "notifyrespondjoinstreamrequest"
    const val NOTIFY_STREAM_INFO = "notifystreaminfo"
    const val NOTIFY_CLIENT_STREAM_INFO = "notifyclientstreaminfo"
    const val NOTIFY_STREAM_SIGNALING = "notifystreamsignaling"

    fun buildSetupStream(
        name: String,
        source: StreamSource,
        bitrateKbps: Int = 2500,
        audio: Boolean = true,
        returnCode: String,
    ): Ts6Command {
        val cleanName = name.replace(Regex("[\r\n]+"), " ").trim().take(64).ifEmpty { "Screen" }
        return Ts6Command.build(
            CMD_SETUP_STREAM,
            "name" to cleanName,
            "type" to source.wireType,
            "bitrate" to bitrateKbps.coerceIn(500, 10000),
            "accessibility" to 1,
            "mode" to StreamTransport.P2P.wireMode,
            "viewer_limit" to 0,
            "audio" to if (audio) 1 else 0,
            "return_code" to returnCode,
        )
    }

    fun buildStopStream(streamId: String, reason: String = ""): Ts6Command =
        Ts6Command.build(CMD_STOP_STREAM, "id" to streamId, "reason" to reason)

    fun buildJoinRequest(
        streamId: String,
        streamerClientId: Int,
        message: String = "",
        remove: Boolean = false,
        returnCode: String,
    ): Ts6Command = Ts6Command.build(
        CMD_JOIN_STREAM_REQUEST,
        "id" to streamId,
        "clid" to streamerClientId,
        "msg" to message,
        "is_remove" to if (remove) 1 else 0,
        "return_code" to returnCode,
    )

    fun buildRespondJoinRequest(
        streamId: String,
        viewerClientId: Int,
        accept: Boolean,
        offerSdp: String = "",
        message: String = "",
        returnCode: String,
    ): Ts6Command {
        val cmd = Ts6Command.build(
            CMD_RESPOND_JOIN_REQUEST,
            "id" to streamId,
            "clid" to viewerClientId,
            "msg" to message,
            "offer" to if (accept) offerSdp else "",
            "decision" to if (accept) 1 else 0,
            "return_code" to returnCode,
        )
        assertSizeLimit(cmd)
        return cmd
    }

    fun buildRequestStreamInfo(clientId: Int, returnCode: String): Ts6Command =
        Ts6Command.build(CMD_REQUEST_STREAM_INFO, "clid" to clientId, "return_code" to returnCode)

    fun buildSignal(
        streamId: String,
        targetClientId: Int,
        signalCmd: String,
        args: Map<String, Any?>,
        returnCode: String,
    ): Ts6Command {
        val json = MiniJson.stringify(mapOf("cmd" to signalCmd, "args" to args))
        val cmd = Ts6Command.build(
            CMD_STREAM_SIGNALING,
            "id" to streamId,
            "clid" to targetClientId,
            "json" to json,
            "return_code" to returnCode,
        )
        assertSizeLimit(cmd)
        return cmd
    }

    fun buildAnswerSignal(streamId: String, streamerClientId: Int, sdp: String, returnCode: String): Ts6Command =
        buildSignal(streamId, streamerClientId, "answer", mapOf("answer" to sdp), returnCode)

    fun buildOfferSignal(streamId: String, viewerClientId: Int, sdp: String, returnCode: String): Ts6Command =
        buildSignal(streamId, viewerClientId, "offer", mapOf("offer" to sdp), returnCode)

    fun buildIceCandidateSignal(
        streamId: String,
        targetClientId: Int,
        candidate: IceCandidateData,
        returnCode: String,
    ): Ts6Command = buildSignal(
        streamId,
        targetClientId,
        "iceCandidate",
        mapOf(
            "sdp" to SdpNormalizer.lowercaseCandidateProtocol(candidate.candidate),
            "mid" to (candidate.sdpMid ?: "0"),
            "mLine" to (candidate.sdpMLineIndex ?: 0),
        ),
        returnCode,
    )

    /** 解析 `notifystreamsignaling` 通知。 */
    @Suppress("UNCHECKED_CAST")
    fun parseSignal(cmd: Ts6Command): StreamSignal? {
        val params = cmd.params
        val jsonText = params["json"] ?: params["data"] ?: return null
        val root = try {
            MiniJson.parseObject(jsonText)
        } catch (_: Exception) {
            null
        } ?: return null

        val args = when (val rawArgs = root["args"]) {
            is Map<*, *> -> rawArgs as Map<String, Any?>
            is String -> mapOf("sdp" to rawArgs)
            else -> emptyMap()
        }

        val streamId = params["id"] ?: params["stream_id"].orEmpty()
        val fromId = params["clid"]?.toIntOrNull() ?: 0
        val signalCmd = root["cmd"]?.toString().orEmpty()
        return StreamSignal(streamId, fromId, signalCmd, args)
    }

    /** 解析 `notifystreamstarted` / `notifystreaminfo` 中的流描述。 */
    fun parseStreamInfo(cmd: Ts6Command, fallbackOwnerName: String = ""): StreamInfo? {
        val p = cmd.params
        val id = p["id"] ?: p["stream_id"] ?: return null
        if (id.isBlank()) return null
        val ownerId = p["clid"]?.toIntOrNull() ?: 0
        return StreamInfo(
            streamId = id,
            ownerClientId = ownerId,
            ownerNickname = fallbackOwnerName,
            name = p["name"]?.takeIf { it.isNotBlank() } ?: "Screen",
            source = StreamSource.fromWire(p["type"]?.toIntOrNull()),
            transport = StreamTransport.fromWire(p["mode"]?.toIntOrNull()),
            bitrateKbps = p["bitrate"]?.toIntOrNull() ?: 2500,
            hasAudio = (p["audio"]?.toIntOrNull() ?: 1) != 0,
        )
    }

    /** 解析 `notifyjoinstreamrequest` 通知。 */
    fun parseJoinRequest(cmd: Ts6Command, viewerNickname: String = ""): IncomingJoinRequest? {
        val p = cmd.params
        val streamId = p["id"] ?: p["stream_id"] ?: return null
        val viewerId = p["clid"]?.toIntOrNull() ?: return null
        return IncomingJoinRequest(
            streamId = streamId,
            viewerClientId = viewerId,
            viewerNickname = viewerNickname,
            message = p["msg"].orEmpty(),
        )
    }

    fun assertSizeLimit(cmd: Ts6Command) {
        val bytes = cmd.utf8Size()
        if (bytes > Ts6Command.MAX_COMMAND_BYTES) {
            throw StreamPayloadTooLargeException(bytes, Ts6Command.MAX_COMMAND_BYTES)
        }
    }
}

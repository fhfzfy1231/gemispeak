package org.ts6native.proto

/**
 * TS6 直播会话状态机（无 Android / WebRTC 依赖，便于纯 JVM 单元测试）。
 *
 * 职责：
 * - 维护频道内可见的直播流列表；
 * - 管理“观看远端直播”和“本机推流”的信令流转；
 * - 缓冲早于 Offer/Answer 到达的 ICE 候选地址；
 * - 监听对方暂停（`a=inactive`）与恢复；
 * - 在频道切换时自动退出观看（与桌面端 TS6 行为一致）。
 */
class StreamSessionManager(
    private val transport: Ts6Transport,
    private val listener: Listener,
) {
    interface Listener {
        fun onStreamsChanged(streams: List<StreamInfo>) {}
        fun onOfferReceived(streamId: String, streamerId: Int, offerSdp: String, isRenegotiation: Boolean) {}
        fun onAnswerReceived(streamId: String, viewerId: Int, answerSdp: String) {}
        fun onIceCandidateReceived(streamId: String, fromClientId: Int, candidate: IceCandidateData) {}
        fun onIncomingJoinRequest(request: IncomingJoinRequest) {}
        fun onJoinDenied(streamId: String, reason: String) {}
        fun onStreamPausedChanged(streamId: String, paused: Boolean) {}
        fun onWatchingClosed(streamId: String, reason: String) {}
        fun onPublishedStreamStarted(streamId: String) {}
        fun onWarning(message: String) {}
    }

    private val activeStreams = LinkedHashMap<String, StreamInfo>()
    private val pendingIceByPeer = LinkedHashMap<String, MutableList<IceCandidateData>>()
    private val peerOfferReady = HashSet<String>()

    var watchingStreamId: String? = null
        private set
    var watchingStreamerId: Int = 0
        private set
    var publishedStreamId: String? = null
        private set

    fun listStreams(): List<StreamInfo> = activeStreams.values.toList()

    /** 当有用户设置了 `client_is_streaming=1` 时调用，向服务器查询其流详情。 */
    fun discoverClientStreams(clientId: Int) {
        if (!transport.isConnected || !transport.serverCapabilities.supportsP2pStreams) return
        val cmd = Ts6StreamProtocol.buildRequestStreamInfo(clientId, transport.nextReturnCode())
        transport.sendCommand(cmd)
    }

    /** 发起观看某个直播流。 */
    fun requestWatch(stream: StreamInfo, message: String = "") {
        ensureSupported()
        if (stream.transport != StreamTransport.P2P) {
            throw StreamTransportUnsupportedException()
        }
        watchingStreamId = stream.streamId
        watchingStreamerId = stream.ownerClientId
        val cmd = Ts6StreamProtocol.buildJoinRequest(
            streamId = stream.streamId,
            streamerClientId = stream.ownerClientId,
            message = message,
            remove = false,
            returnCode = transport.nextReturnCode(),
        )
        transport.sendCommand(cmd)
    }

    /** 发送观看端 SDP Answer。 */
    fun sendWatchAnswer(streamId: String, streamerId: Int, answerSdp: String, offerSdp: String) {
        val normalized = SdpNormalizer.syncSessionVersion(answerSdp, offerSdp)
        val cmd = Ts6StreamProtocol.buildAnswerSignal(streamId, streamerId, normalized, transport.nextReturnCode())
        transport.sendCommand(cmd)
        markPeerReady(streamId, streamerId)
    }

    /** 退出当前观看的流。 */
    fun leaveWatching(reason: String = "left") {
        val streamId = watchingStreamId ?: return
        val streamerId = watchingStreamerId
        if (transport.isConnected) {
            val cmd = Ts6StreamProtocol.buildJoinRequest(
                streamId = streamId,
                streamerClientId = streamerId,
                remove = true,
                returnCode = transport.nextReturnCode(),
            )
            transport.sendCommand(cmd)
        }
        clearWatchingState(streamId, reason)
    }

    /** 切换频道时调用：TS6 客户端在切频道时应自动退出正在观看的流。 */
    fun onChannelSwitched() {
        if (watchingStreamId != null) {
            leaveWatching("channel_switched")
        }
    }

    /** 发起本机推流（屏幕共享或摄像头）。 */
    fun startPublishing(name: String, source: StreamSource, bitrateKbps: Int = 2500, audio: Boolean = true) {
        ensureSupported()
        val cmd = Ts6StreamProtocol.buildSetupStream(
            name = name,
            source = source,
            bitrateKbps = bitrateKbps,
            audio = audio,
            returnCode = transport.nextReturnCode(),
        )
        transport.sendCommand(cmd)
    }

    /** 接受某个观看者的请求并发送 Offer SDP。 */
    fun acceptJoinRequest(streamId: String, viewerId: Int, offerSdp: String) {
        if (!SdpNormalizer.hasAudioSection(offerSdp)) {
            listener.onWarning("Offer 缺少 m=audio 段，TS6 桌面客户端可能会拒绝应答")
        }
        val cleaned = SdpNormalizer.stripVideoOrientationExt(
            SdpNormalizer.stripStrayPayloadLines(offerSdp),
        )
        val cmd = Ts6StreamProtocol.buildRespondJoinRequest(
            streamId = streamId,
            viewerClientId = viewerId,
            accept = true,
            offerSdp = cleaned,
            returnCode = transport.nextReturnCode(),
        )
        transport.sendCommand(cmd)
        markPeerReady(streamId, viewerId)
    }

    /** 拒绝某个观看者的请求。 */
    fun denyJoinRequest(streamId: String, viewerId: Int, reason: String = "") {
        val cmd = Ts6StreamProtocol.buildRespondJoinRequest(
            streamId = streamId,
            viewerClientId = viewerId,
            accept = false,
            message = reason,
            returnCode = transport.nextReturnCode(),
        )
        transport.sendCommand(cmd)
    }

    /** 发送 ICE 候选地址（自动转小写协议）。 */
    fun sendIceCandidate(streamId: String, targetClientId: Int, candidate: IceCandidateData) {
        val cmd = Ts6StreamProtocol.buildIceCandidateSignal(
            streamId = streamId,
            targetClientId = targetClientId,
            candidate = candidate,
            returnCode = transport.nextReturnCode(),
        )
        transport.sendCommand(cmd)
    }

    /** 停止本机推流。 */
    fun stopPublishing() {
        val id = publishedStreamId ?: return
        if (transport.isConnected) {
            transport.sendCommand(Ts6StreamProtocol.buildStopStream(id))
        }
        activeStreams.remove(id)
        publishedStreamId = null
        notifyStreamsChanged()
    }

    /** 处理来自服务器的一条原始通知。返回 true 表示已作为流协议消息消费。 */
    fun handleNotification(cmd: Ts6Command): Boolean {
        return when (cmd.name) {
            Ts6StreamProtocol.NOTIFY_STREAM_STARTED,
            Ts6StreamProtocol.NOTIFY_STREAM_INFO,
            Ts6StreamProtocol.NOTIFY_CLIENT_STREAM_INFO,
            -> {
                val ownerId = cmd.params["clid"]?.toIntOrNull() ?: 0
                val info = Ts6StreamProtocol.parseStreamInfo(cmd, transport.resolveNickname(ownerId))
                if (info != null) {
                    activeStreams[info.streamId] = info
                    if (info.ownerClientId == transport.myClientId && cmd.name == Ts6StreamProtocol.NOTIFY_STREAM_STARTED) {
                        publishedStreamId = info.streamId
                        listener.onPublishedStreamStarted(info.streamId)
                    }
                    notifyStreamsChanged()
                }
                true
            }
            Ts6StreamProtocol.NOTIFY_STREAM_STOPPED -> {
                val streamId = cmd.params["id"] ?: cmd.params["stream_id"]
                if (streamId != null) {
                    activeStreams.remove(streamId)
                    if (streamId == publishedStreamId) {
                        publishedStreamId = null
                    }
                    if (streamId == watchingStreamId) {
                        clearWatchingState(streamId, cmd.params["reason"]?.ifBlank { "stopped" } ?: "stopped")
                    }
                    notifyStreamsChanged()
                }
                true
            }
            Ts6StreamProtocol.NOTIFY_JOIN_REQUEST -> {
                val viewerId = cmd.params["clid"]?.toIntOrNull() ?: 0
                val req = Ts6StreamProtocol.parseJoinRequest(cmd, transport.resolveNickname(viewerId))
                if (req != null) {
                    listener.onIncomingJoinRequest(req)
                }
                true
            }
            Ts6StreamProtocol.NOTIFY_RESPOND_JOIN_REQUEST -> {
                val streamId = cmd.params["id"] ?: cmd.params["stream_id"].orEmpty()
                val streamerId = cmd.params["clid"]?.toIntOrNull() ?: watchingStreamerId
                val decision = cmd.params["decision"]?.toIntOrNull() ?: 0
                if (decision != 1) {
                    val reason = cmd.params["msg"].orEmpty().ifBlank { "主播拒绝了观看请求" }
                    listener.onJoinDenied(streamId, reason)
                    if (streamId == watchingStreamId) {
                        clearWatchingState(streamId, "denied")
                    }
                } else {
                    val offer = cmd.params["offer"].orEmpty()
                    if (offer.isNotBlank()) {
                        watchingStreamId = streamId
                        watchingStreamerId = streamerId
                        listener.onOfferReceived(streamId, streamerId, offer, isRenegotiation = false)
                        flushPendingIce(streamId, streamerId)
                    }
                }
                true
            }
            Ts6StreamProtocol.NOTIFY_STREAM_SIGNALING -> {
                val signal = Ts6StreamProtocol.parseSignal(cmd) ?: return true
                handleSignal(signal)
                true
            }
            else -> false
        }
    }

    private fun handleSignal(signal: StreamSignal) {
        when (signal.command) {
            "offer", "reconnectOffer" -> {
                val sdp = signal.sdp ?: return
                val paused = SdpNormalizer.isPausedOffer(sdp)
                activeStreams[signal.streamId]?.let { current ->
                    if (current.paused != paused) {
                        activeStreams[signal.streamId] = current.copy(paused = paused)
                        notifyStreamsChanged()
                        listener.onStreamPausedChanged(signal.streamId, paused)
                    }
                }
                listener.onOfferReceived(
                    signal.streamId,
                    signal.fromClientId,
                    sdp,
                    isRenegotiation = true,
                )
                flushPendingIce(signal.streamId, signal.fromClientId)
            }
            "answer" -> {
                val sdp = signal.sdp ?: return
                listener.onAnswerReceived(signal.streamId, signal.fromClientId, sdp)
                flushPendingIce(signal.streamId, signal.fromClientId)
            }
            "iceCandidate" -> {
                val candidate = signal.candidate ?: return
                val key = peerKey(signal.streamId, signal.fromClientId)
                if (peerOfferReady.contains(key)) {
                    listener.onIceCandidateReceived(signal.streamId, signal.fromClientId, candidate)
                } else {
                    pendingIceByPeer.getOrPut(key) { mutableListOf() }.add(candidate)
                }
            }
        }
    }

    private fun markPeerReady(streamId: String, clientId: Int) {
        val key = peerKey(streamId, clientId)
        peerOfferReady.add(key)
        flushPendingIce(streamId, clientId)
    }

    private fun flushPendingIce(streamId: String, clientId: Int) {
        val key = peerKey(streamId, clientId)
        peerOfferReady.add(key)
        val buffered = pendingIceByPeer.remove(key) ?: return
        for (ice in buffered) {
            listener.onIceCandidateReceived(streamId, clientId, ice)
        }
    }

    private fun clearWatchingState(streamId: String, reason: String) {
        watchingStreamId = null
        watchingStreamerId = 0
        pendingIceByPeer.keys.removeAll { it.startsWith("$streamId:") }
        peerOfferReady.removeAll { it.startsWith("$streamId:") }
        listener.onWatchingClosed(streamId, reason)
    }

    private fun ensureSupported() {
        if (!transport.serverCapabilities.supportsP2pStreams) {
            throw StreamsUnsupportedException()
        }
    }

    private fun notifyStreamsChanged() {
        listener.onStreamsChanged(listStreams())
    }

    private fun peerKey(streamId: String, clientId: Int): String = "$streamId:$clientId"
}

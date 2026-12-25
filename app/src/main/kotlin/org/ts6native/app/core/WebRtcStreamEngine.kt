package org.ts6native.app.core

import android.content.Context
import org.ts6native.proto.IceCandidateData
import org.ts6native.proto.SdpNormalizer
import org.ts6native.proto.Ts6StreamProtocol
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.VideoTrack

/** TURN 中继服务器配置（用于穿透手机 4G/5G 对称型 NAT）。 */
data class TurnConfig(
    val enabled: Boolean = false,
    val url: String = "",
    val username: String = "",
    val password: String = "",
)

/**
 * Android WebRTC 引擎封装：对接 TeamSpeak 6 P2P 视频直播/屏幕共享。
 *
 * 特点：
 * - 默认使用 TeamSpeak 官方 STUN（`turn.teamspeak.com:3478` / `turn2.teamspeak.com:3478`）；
 * - 启用硬件 H.264 编解码（`DefaultVideoDecoderFactory` / `DefaultVideoEncoderFactory`）；
 * - 自动应用 [SdpNormalizer] 修复与 TS6 桌面端的互通差异（`o=` 版本号、H.264 `640cXX`、小写协议名等）；
 * - 支持多路远端视频渲染到 `SurfaceViewRenderer`。
 */
class WebRtcStreamEngine(
    private val context: Context,
    private val onLocalAnswer: (streamId: String, streamerId: Int, answerSdp: String, offerSdp: String) -> Unit,
    private val onLocalIceCandidate: (streamId: String, targetClientId: Int, candidate: IceCandidateData) -> Unit,
    private val onRemoteVideoTrack: (streamId: String, track: VideoTrack?) -> Unit,
    private val onConnectionState: (streamId: String, state: String) -> Unit,
) {
    val eglBase: EglBase = EglBase.create()

    private val factory: PeerConnectionFactory by lazy {
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .setEnableInternalTracer(false)
                .createInitializationOptions(),
        )
        val decoderFactory = DefaultVideoDecoderFactory(eglBase.eglBaseContext)
        val encoderFactory = DefaultVideoEncoderFactory(eglBase.eglBaseContext, true, true)
        PeerConnectionFactory.builder()
            .setVideoDecoderFactory(decoderFactory)
            .setVideoEncoderFactory(encoderFactory)
            .createPeerConnectionFactory()
    }

    private data class PeerSession(
        val streamId: String,
        val peerClientId: Int,
        val pc: PeerConnection,
        var originalOfferSdp: String = "",
        var h264Profiles: Map<String, String> = emptyMap(),
    )

    private val sessions = LinkedHashMap<String, PeerSession>()

    @Volatile
    var turnConfig: TurnConfig = TurnConfig()

    /** 处理来自 TS6 主播的 Offer SDP，建立接收端 PeerConnection 并回发 Answer。 */
    @Synchronized
    fun handleIncomingOffer(
        streamId: String,
        streamerId: Int,
        rawOfferSdp: String,
        extraStunServers: List<String> = emptyList(),
    ) {
        val session = sessions[streamId] ?: createSession(streamId, streamerId, extraStunServers)
        session.originalOfferSdp = rawOfferSdp

        val hasAltCodec = SdpNormalizer.hasAlternativeVideoCodec(rawOfferSdp, listOf("VP8", "VP9", "AV1"))
        val mapping = SdpNormalizer.relabelIncomingH264Profile(
            sdp = rawOfferSdp,
            targetProfilePrefix = "42e0",
            hasAlternativeCodec = hasAltCodec,
        )
        session.h264Profiles = mapping.originalProfiles

        val videoCodecs = Regex("""a=rtpmap:\d+ (H264|VP8|VP9|AV1)/\d+""", RegexOption.IGNORE_CASE)
            .findAll(rawOfferSdp).map { it.groupValues[1] }.distinct().joinToString(",")
        val offerVer = Regex("""^o=\S+ \S+ (\d+) """, RegexOption.MULTILINE).find(rawOfferSdp)?.groupValues?.get(1) ?: "?"
        DiagLog.info("WebRTC", "应用远端 Offer（stream=$streamId, oVer=$offerVer, codecs=[$videoCodecs], h264映射=${mapping.originalProfiles.size}项）")
        val remoteDesc = SessionDescription(SessionDescription.Type.OFFER, mapping.sdp)
        session.pc.setRemoteDescription(
            simpleObserver("setRemoteOffer") {
                val constraints = MediaConstraints().apply {
                    mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
                    mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "true"))
                }
                session.pc.createAnswer(
                    object : SdpObserver {
                        override fun onCreateSuccess(answer: SessionDescription) {
                            session.pc.setLocalDescription(simpleObserver("setLocalAnswer") {})
                            val restored = SdpNormalizer.restoreH264Profiles(answer.description, session.h264Profiles)
                            val synced = SdpNormalizer.syncSessionVersion(restored, session.originalOfferSdp)
                            DiagLog.info("WebRTC", "已生成并回发 Answer（stream=$streamId）")
                            onLocalAnswer(streamId, streamerId, synced, session.originalOfferSdp)
                        }

                        override fun onSetSuccess() {}
                        override fun onCreateFailure(err: String?) {
                            DiagLog.error("WebRTC", "createAnswer 失败: $err")
                        }

                        override fun onSetFailure(err: String?) {}
                    },
                    constraints,
                )
            },
            remoteDesc,
        )
    }

    /** 添加远端 ICE 候选地址。 */
    @Synchronized
    fun addIceCandidate(streamId: String, candidate: IceCandidateData) {
        val session = sessions[streamId] ?: return
        val candType = Regex("""typ (\S+)""").find(candidate.candidate)?.groupValues?.get(1) ?: "?"
        val ice = IceCandidate(
            candidate.sdpMid ?: "0",
            candidate.sdpMLineIndex ?: 0,
            candidate.candidate,
        )
        val ok = session.pc.addIceCandidate(ice)
        DiagLog.info("WebRTC", "添加远端 ICE [$streamId] typ=$candType mid=${candidate.sdpMid} ok=$ok")
    }

    /** 关闭指定流的 PeerConnection。 */
    @Synchronized
    fun closeStream(streamId: String) {
        val session = sessions.remove(streamId) ?: return
        onRemoteVideoTrack(streamId, null)
        runCatching { session.pc.close() }
        runCatching { session.pc.dispose() }
        DiagLog.info("WebRTC", "已关闭流连接: $streamId")
    }

    /** 释放全部 WebRTC 资源。 */
    @Synchronized
    fun release() {
        val ids = sessions.keys.toList()
        ids.forEach { closeStream(it) }
        runCatching { factory.dispose() }
        runCatching { eglBase.release() }
    }

    private fun createSession(
        streamId: String,
        peerClientId: Int,
        extraStunServers: List<String>,
    ): PeerSession {
        val extraFallbackStun = listOf(
            "stun:stun.miwifi.com:3478",
            "stun:stun.qq.com:3478",
        )
        val stunServers = (Ts6StreamProtocol.DEFAULT_STUN_SERVERS + extraFallbackStun + extraStunServers)
            .distinct()
            .map { PeerConnection.IceServer.builder(it).createIceServer() }

        val iceServers = ArrayList<PeerConnection.IceServer>(stunServers)
        val turn = turnConfig
        if (turn.enabled && turn.url.isNotBlank()) {
            val builder = PeerConnection.IceServer.builder(turn.url.trim())
            if (turn.username.isNotBlank()) builder.setUsername(turn.username.trim())
            if (turn.password.isNotBlank()) builder.setPassword(turn.password.trim())
            iceServers.add(builder.createIceServer())
            DiagLog.info("WebRTC", "已启用 TURN 中继：${turn.url.trim()}")
        }

        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }

        val observer = object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}

            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                val label = state?.name ?: "UNKNOWN"
                DiagLog.info("WebRTC", "ICE 状态 [$streamId]: $label")
                onConnectionState(streamId, label)
            }

            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                DiagLog.info("WebRTC", "ICE 采集 [$streamId]: ${state?.name ?: "UNKNOWN"}")
            }

            override fun onIceCandidate(candidate: IceCandidate) {
                val candSummary = Regex("""(udp|tcp) \d+ (\S+ \d+ typ \S+)""", RegexOption.IGNORE_CASE)
                    .find(candidate.sdp)?.value ?: candidate.sdp.take(70)
                DiagLog.info("WebRTC", "本地 ICE [$streamId] mid=${candidate.sdpMid} $candSummary")
                val data = IceCandidateData(
                    candidate = SdpNormalizer.lowercaseCandidateProtocol(candidate.sdp),
                    sdpMid = candidate.sdpMid,
                    sdpMLineIndex = candidate.sdpMLineIndex,
                )
                onLocalIceCandidate(streamId, peerClientId, data)
            }

            override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
                DiagLog.info("WebRTC", "PC 连接状态 [$streamId]: ${newState?.name ?: "UNKNOWN"}")
            }

            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(dc: DataChannel?) {}
            override fun onRenegotiationNeeded() {}

            override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<out MediaStream>?) {
                when (val track = receiver?.track()) {
                    is VideoTrack -> {
                        DiagLog.info("WebRTC", "收到远端视频轨 [$streamId]")
                        onRemoteVideoTrack(streamId, track)
                    }
                    is AudioTrack -> {
                        DiagLog.info("WebRTC", "收到远端音频轨 [$streamId]")
                    }
                }
            }

            override fun onTrack(transceiver: RtpTransceiver?) {
                val track = transceiver?.receiver?.track()
                if (track is VideoTrack) {
                    DiagLog.info("WebRTC", "UnifiedPlan 视频轨就绪 [$streamId]")
                    onRemoteVideoTrack(streamId, track)
                }
            }
        }

        val pc = checkNotNull(factory.createPeerConnection(rtcConfig, observer)) {
            "无法创建 PeerConnection"
        }
        return PeerSession(streamId, peerClientId, pc).also { sessions[streamId] = it }
    }

    private fun simpleObserver(action: String, onSuccess: () -> Unit): SdpObserver =
        object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {}
            override fun onSetSuccess() = onSuccess()
            override fun onCreateFailure(err: String?) {
                DiagLog.error("WebRTC", "$action onCreateFailure: $err")
            }

            override fun onSetFailure(err: String?) {
                DiagLog.error("WebRTC", "$action onSetFailure: $err")
            }
        }
}

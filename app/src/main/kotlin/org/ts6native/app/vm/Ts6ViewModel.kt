package org.ts6native.app.vm

import android.app.Application
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.ts6native.app.core.AudioRoute
import org.ts6native.app.core.ConnStatus
import org.ts6native.app.core.DiagLog
import org.ts6native.app.core.FavoriteServer
import org.ts6native.app.core.FavoriteStore
import org.ts6native.app.core.RealTsClient
import org.ts6native.app.core.Ts6SessionService
import org.ts6native.app.core.Ts6WidgetProvider
import org.ts6native.app.core.TurnConfig
import org.ts6native.app.core.WebRtcStreamEngine
import org.ts6native.app.core.WidgetState
import org.ts6native.proto.IceCandidateData
import org.ts6native.proto.StreamInfo
import org.ts6native.proto.StreamSessionManager
import org.webrtc.VideoTrack

data class ChannelUiItem(
    val id: Int,
    val name: String,
    val depth: Int,
    val locked: Boolean = false,
    val users: List<UserUiItem> = emptyList(),
)

data class UserUiItem(
    val id: Int,
    val nickname: String,
    val inputMuted: Boolean = false,
    val outputMuted: Boolean = false,
)

data class ChatUiMessage(
    val sender: String,
    val text: String,
    val system: Boolean = false,
    val mine: Boolean = false,
)

data class Ts6UiState(
    val host: String = "",
    val port: String = "9987",
    val nickname: String = "Android_User",
    val password: String = "",
    val favorites: List<FavoriteServer> = emptyList(),
    val connStatus: ConnStatus = ConnStatus.IDLE,
    val statusMessage: String = "未连接",
    val myClientId: Int = 0,
    val currentChannelId: Int = 0,
    val channels: List<ChannelUiItem> = emptyList(),
    val messages: List<ChatUiMessage> = emptyList(),
    val talkingClientIds: Set<Int> = emptySet(),
    val streams: List<StreamInfo> = emptyList(),
    val watchingStream: StreamInfo? = null,
    val watchingIceState: String = "",
    val watchingFullscreen: Boolean = false,
    val micLevelDb: Float = -60f,
    val selfTalking: Boolean = false,
    val vadEnabled: Boolean = true,
    val vadThresholdDb: Float = -42f,
    val humanVoiceFilter: Boolean = true,
    val micGain: Float = 1.0f,
    val inputDeviceName: String = "未知",
    val micMuted: Boolean = false,
    val outputMuted: Boolean = false,
    val darkMode: Boolean = false,
    val audioRoute: AudioRoute = AudioRoute.SPEAKER,
    val turnEnabled: Boolean = false,
    val turnUrl: String = "",
    val turnUser: String = "",
    val turnPass: String = "",
    val passwordPromptChannel: ChannelUiItem? = null,
) {
    val connected: Boolean get() = connStatus == ConnStatus.CONNECTED
    val connecting: Boolean get() = connStatus == ConnStatus.CONNECTING
}

class Ts6ViewModel(app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("ts6_prefs", Context.MODE_PRIVATE)

    private val _uiState = MutableStateFlow(
        Ts6UiState(
            host = prefs.getString("host", "").orEmpty(),
            port = prefs.getString("port", "9987").orEmpty(),
            nickname = prefs.getString("nickname", "Android_User").orEmpty(),
            favorites = FavoriteStore.load(app),
            vadEnabled = prefs.getBoolean("vad_enabled", true),
            vadThresholdDb = prefs.getFloat("vad_threshold_db", -42f),
            humanVoiceFilter = prefs.getBoolean("human_voice_filter", true),
            micGain = prefs.getFloat("mic_gain", 1.0f),
            turnEnabled = prefs.getBoolean("turn_enabled", false),
            turnUrl = prefs.getString("turn_url", "").orEmpty(),
            turnUser = prefs.getString("turn_user", "").orEmpty(),
            turnPass = prefs.getString("turn_pass", "").orEmpty(),
            darkMode = prefs.getBoolean("dark_mode", false),
        ),
    )
    val uiState: StateFlow<Ts6UiState> = _uiState.asStateFlow()

    private val _remoteVideoTrack = MutableStateFlow<VideoTrack?>(null)
    val remoteVideoTrack: StateFlow<VideoTrack?> = _remoteVideoTrack.asStateFlow()

    private val tsClient: RealTsClient = RealTsClient(
        context = app.applicationContext,
        onStateChanged = { status, text ->
            _uiState.update {
                it.copy(
                    connStatus = status,
                    statusMessage = text,
                    inputDeviceName = if (status == ConnStatus.CONNECTED) getCurrentInputDevice() else "音频未启动",
                )
            }
            if (status == ConnStatus.CONNECTED) {
                startKeepAliveService()
                syncExternalSurfaces()
            } else if (status == ConnStatus.DISCONNECTED || status == ConnStatus.ERROR) {
                stopKeepAliveService()
                sessionManager.leaveWatching("disconnected")
                _uiState.update {
                    it.copy(
                        streams = emptyList(),
                        watchingStream = null,
                        watchingFullscreen = false,
                        talkingClientIds = emptySet(),
                    )
                }
                WidgetState.connected = false
                WidgetState.talkingSummary = "未连接"
                Ts6WidgetProvider.refreshAll(getApplication())
            }
        },
        onChannelsUpdated = { rows, myCid, myId ->
            val mapped = rows.map { row ->
                ChannelUiItem(
                    id = row.id,
                    name = row.name,
                    depth = row.depth,
                    locked = row.hasPassword,
                    users = row.users.map { u ->
                        UserUiItem(
                            id = u.id,
                            nickname = u.nickname,
                            inputMuted = u.inputMuted,
                            outputMuted = u.outputMuted,
                        )
                    },
                )
            }
            _uiState.update { it.copy(channels = mapped, currentChannelId = myCid, myClientId = myId) }
        },
        onChatMessage = { from, text, system, mine ->
            _uiState.update { st ->
                val updated = (st.messages + ChatUiMessage(from, text, system = system, mine = mine)).takeLast(300)
                st.copy(messages = updated)
            }
        },
        onTalkingChanged = { talkingSet ->
            _uiState.update { it.copy(talkingClientIds = talkingSet) }
            syncExternalSurfaces()
        },
        onMicTelemetry = { levelDb, selfTalking ->
            _uiState.update { it.copy(micLevelDb = levelDb, selfTalking = selfTalking) }
        },
        onRawNotification = { cmd ->
            sessionManager.handleNotification(cmd)
        },
    ).apply {
        initialVadEnabled = _uiState.value.vadEnabled
        initialVadThresholdDb = _uiState.value.vadThresholdDb
        initialHumanVoiceFilter = _uiState.value.humanVoiceFilter
        initialMicGain = _uiState.value.micGain
    }

    init {
        // 小组件在后台切换静音/闭耳/输出模式时，同步刷新 App UI 状态
        Ts6WidgetProvider.onControlCallback = {
            _uiState.update { st ->
                st.copy(
                    micMuted = WidgetState.micMuted,
                    outputMuted = WidgetState.outputMuted,
                    audioRoute = tsClient.currentRoute(),
                )
            }
            syncExternalSurfaces()
        }
    }

    private val sessionManager: StreamSessionManager = StreamSessionManager(
        transport = tsClient,
        listener = object : StreamSessionManager.Listener {
            override fun onStreamsChanged(streams: List<StreamInfo>) {
                _uiState.update { it.copy(streams = streams) }
            }

            override fun onOfferReceived(streamId: String, streamerId: Int, offerSdp: String, isRenegotiation: Boolean) {
                DiagLog.info("Stream", "收到远端 Offer（stream=$streamId, renegotiation=$isRenegotiation）")
                webRtcEngine.handleIncomingOffer(streamId, streamerId, offerSdp)
            }

            override fun onIceCandidateReceived(streamId: String, fromClientId: Int, candidate: IceCandidateData) {
                webRtcEngine.addIceCandidate(streamId, candidate)
            }

            override fun onJoinDenied(streamId: String, reason: String) {
                appendSystem("观看请求被拒绝：$reason")
                _uiState.update { it.copy(watchingStream = null, watchingIceState = "", watchingFullscreen = false) }
            }

            override fun onStreamPausedChanged(streamId: String, paused: Boolean) {
                appendSystem(if (paused) "主播已暂停画面" else "主播已恢复画面")
            }

            override fun onWatchingClosed(streamId: String, reason: String) {
                webRtcEngine.closeStream(streamId)
                _uiState.update { it.copy(watchingStream = null, watchingIceState = "", watchingFullscreen = false) }
                appendSystem("已退出观看直播（$reason）")
            }

            override fun onWarning(message: String) {
                DiagLog.warn("Stream", message)
            }
        },
    )

    val webRtcEngine: WebRtcStreamEngine = WebRtcStreamEngine(
        context = app.applicationContext,
        onLocalAnswer = { streamId, streamerId, answerSdp, offerSdp ->
            sessionManager.sendWatchAnswer(streamId, streamerId, answerSdp, offerSdp)
        },
        onLocalIceCandidate = { streamId, targetClientId, candidate ->
            sessionManager.sendIceCandidate(streamId, targetClientId, candidate)
        },
        onRemoteVideoTrack = { streamId, track ->
            if (_uiState.value.watchingStream?.streamId == streamId || track == null) {
                _remoteVideoTrack.value = track
            }
        },
        onConnectionState = { streamId, state ->
            if (_uiState.value.watchingStream?.streamId == streamId) {
                _uiState.update { it.copy(watchingIceState = state) }
            }
        },
    ).apply {
        turnConfig = TurnConfig(
            enabled = _uiState.value.turnEnabled,
            url = _uiState.value.turnUrl,
            username = _uiState.value.turnUser,
            password = _uiState.value.turnPass,
        )
    }

    private fun getCurrentInputDevice(): String = tsClient.currentInputName()

    private fun appendSystem(text: String) {
        _uiState.update { st ->
            st.copy(messages = (st.messages + ChatUiMessage("系统", text, system = true)).takeLast(300))
        }
    }

    private fun buildTalkingSummary(st: Ts6UiState): String {
        val names = st.channels
            .flatMap { it.users }
            .filter { st.talkingClientIds.contains(it.id) }
            .map { it.nickname }
            .distinct()
        return when {
            names.isNotEmpty() -> "正在说话：${names.joinToString(", ")}"
            st.outputMuted -> "已关闭音频输出（闭耳）"
            st.micMuted -> "已静音 · 当前无人说话"
            else -> "已连接 · 当前无人说话"
        }
    }

    private fun syncExternalSurfaces() {
        val st = _uiState.value
        val hostTitle = st.host.ifBlank { "TS6" }
        val summary = buildTalkingSummary(st)

        WidgetState.connected = st.connected
        WidgetState.serverHost = hostTitle
        WidgetState.talkingSummary = summary
        WidgetState.micMuted = st.micMuted
        WidgetState.outputMuted = st.outputMuted
        WidgetState.routeLabel = st.audioRoute.label

        if (st.connected) {
            Ts6SessionService.updateNotification(getApplication(), "GemiSpeak · $hostTitle", summary)
        }
        Ts6WidgetProvider.refreshAll(getApplication())
    }

    fun updateHost(v: String) = _uiState.update { it.copy(host = v) }
    fun updatePort(v: String) = _uiState.update { it.copy(port = v.filter(Char::isDigit).take(5)) }
    fun updateNickname(v: String) = _uiState.update { it.copy(nickname = v) }
    fun updatePassword(v: String) = _uiState.update { it.copy(password = v) }

    fun saveCurrentAsFavorite() {
        val st = _uiState.value
        val cleanHost = st.host.trim()
        if (cleanHost.isEmpty()) return
        val portNum = st.port.toIntOrNull() ?: 9987
        val updated = FavoriteStore.addOrUpdate(
            getApplication(),
            FavoriteServer(
                label = cleanHost,
                host = cleanHost,
                port = portNum,
                nickname = st.nickname.trim().ifBlank { "Android_User" },
                password = st.password,
            ),
        )
        _uiState.update { it.copy(favorites = updated) }
        DiagLog.info("Fav", "已收藏服务器：$cleanHost:$portNum")
    }

    fun removeFavorite(id: String) {
        val updated = FavoriteStore.remove(getApplication(), id)
        _uiState.update { it.copy(favorites = updated) }
    }

    fun connectFavorite(fav: FavoriteServer) {
        _uiState.update {
            it.copy(
                host = fav.host,
                port = fav.port.toString(),
                nickname = fav.nickname,
                password = fav.password,
            )
        }
        connect()
    }

    fun connectIfConfigured() {
        val st = _uiState.value
        if (!st.connected && !st.connecting && st.host.isNotBlank()) {
            connect()
        }
    }

    fun connect() {
        val st = _uiState.value
        val portNum = st.port.toIntOrNull() ?: 9987
        prefs.edit()
            .putString("host", st.host.trim())
            .putString("port", portNum.toString())
            .putString("nickname", st.nickname.trim())
            .apply()

        _uiState.update {
            it.copy(
                messages = emptyList(),
                channels = emptyList(),
                talkingClientIds = emptySet(),
                streams = emptyList(),
                watchingStream = null,
                watchingFullscreen = false,
            )
        }
        tsClient.connect(st.host, portNum, st.nickname, st.password)
    }

    fun disconnect() {
        sessionManager.leaveWatching("disconnect")
        tsClient.disconnect()
        stopKeepAliveService()
    }

    fun onChannelClick(channel: ChannelUiItem) {
        if (channel.id == _uiState.value.currentChannelId) return
        sessionManager.onChannelSwitched()
        if (channel.locked) {
            _uiState.update { it.copy(passwordPromptChannel = channel) }
        } else {
            tsClient.joinChannel(channel.id)
        }
    }

    fun joinLockedChannel(password: String) {
        val target = _uiState.value.passwordPromptChannel ?: return
        _uiState.update { it.copy(passwordPromptChannel = null) }
        tsClient.joinChannel(target.id, password)
    }

    fun dismissPasswordPrompt() {
        _uiState.update { it.copy(passwordPromptChannel = null) }
    }

    fun refreshStreams() {
        val myId = _uiState.value.myClientId
        val allUsers = _uiState.value.channels.flatMap { it.users }
        var count = 0
        for (u in allUsers) {
            if (u.id > 0 && u.id != myId) {
                sessionManager.discoverClientStreams(u.id)
                count++
            }
        }
        DiagLog.info("Stream", "已向 $count 个在线用户查询 TS6 直播流信息")
    }

    fun watchStream(stream: StreamInfo) {
        runCatching {
            sessionManager.requestWatch(stream)
            _uiState.update { it.copy(watchingStream = stream, watchingIceState = "CONNECTING") }
            DiagLog.info("Stream", "发起观看请求：${stream.name} (${stream.streamId})")
        }.onFailure { err ->
            DiagLog.error("Stream", "无法观看直播", err)
            appendSystem("无法观看直播：${err.message}")
        }
    }

    fun stopWatching() {
        sessionManager.leaveWatching("user_closed")
    }

    fun toggleFullscreen() = _uiState.update { it.copy(watchingFullscreen = !it.watchingFullscreen) }

    fun toggleDarkMode() {
        val next = !_uiState.value.darkMode
        prefs.edit().putBoolean("dark_mode", next).apply()
        _uiState.update { it.copy(darkMode = next) }
    }

    fun toggleMic() {
        val next = !_uiState.value.micMuted
        tsClient.setMuted(next)
        _uiState.update { it.copy(micMuted = next) }
        syncExternalSurfaces()
        DiagLog.info("Audio", if (next) "麦克风已静音（已同步服务器）" else "麦克风已取消静音（已同步服务器）")
    }

    fun toggleOutputMuted() {
        val next = !_uiState.value.outputMuted
        tsClient.setOutputMuted(next)
        _uiState.update { it.copy(outputMuted = next, micMuted = if (next) true else it.micMuted) }
        syncExternalSurfaces()
        DiagLog.info("Audio", if (next) "已关闭音频输出（闭耳）" else "已恢复音频输出")
    }

    fun setVadEnabled(enabled: Boolean) {
        tsClient.setVadEnabled(enabled)
        prefs.edit().putBoolean("vad_enabled", enabled).apply()
        _uiState.update { it.copy(vadEnabled = enabled) }
    }

    fun setVadThresholdDb(db: Float) {
        val clamped = db.coerceIn(-55f, -10f)
        tsClient.setVadThresholdDb(clamped)
        prefs.edit().putFloat("vad_threshold_db", clamped).apply()
        _uiState.update { it.copy(vadThresholdDb = clamped) }
    }

    fun setHumanVoiceFilter(enabled: Boolean) {
        tsClient.setHumanVoiceFilter(enabled)
        prefs.edit().putBoolean("human_voice_filter", enabled).apply()
        _uiState.update { it.copy(humanVoiceFilter = enabled) }
    }

    fun setMicGain(gain: Float) {
        val clamped = gain.coerceIn(0.5f, 4.0f)
        tsClient.setMicGain(clamped)
        prefs.edit().putFloat("mic_gain", clamped).apply()
        _uiState.update { it.copy(micGain = clamped) }
    }

    fun refreshInputDeviceName() {
        _uiState.update { it.copy(inputDeviceName = tsClient.currentInputName()) }
    }

    fun updateTurnConfig(enabled: Boolean, url: String, user: String, pass: String) {
        prefs.edit()
            .putBoolean("turn_enabled", enabled)
            .putString("turn_url", url.trim())
            .putString("turn_user", user.trim())
            .putString("turn_pass", pass.trim())
            .apply()
        webRtcEngine.turnConfig = TurnConfig(enabled, url.trim(), user.trim(), pass.trim())
        _uiState.update {
            it.copy(turnEnabled = enabled, turnUrl = url.trim(), turnUser = user.trim(), turnPass = pass.trim())
        }
        DiagLog.info("WebRTC", "已更新 TURN 设置：enabled=$enabled url=${url.trim()}")
    }

    fun cycleAudioRoute() {
        val routes = tsClient.availableRoutes()
        val cur = _uiState.value.audioRoute
        val idx = routes.indexOf(cur)
        val next = routes[(idx + 1) % routes.size]
        tsClient.setRoute(next)
        _uiState.update { it.copy(audioRoute = next, inputDeviceName = tsClient.currentInputName()) }
        syncExternalSurfaces()
    }

    fun sendChat(text: String) {
        tsClient.sendChannelMessage(text)
    }

    private fun startKeepAliveService() {
        val st = _uiState.value
        runCatching {
            val app = getApplication<Application>()
            val intent = Intent(app, Ts6SessionService::class.java)
                .putExtra(Ts6SessionService.EXTRA_TITLE, "GemiSpeak · ${st.host.ifBlank { "TeamSpeak" }}")
                .putExtra(Ts6SessionService.EXTRA_STATUS, buildTalkingSummary(st))
            ContextCompat.startForegroundService(app, intent)
        }
    }

    private fun stopKeepAliveService() {
        runCatching {
            val app = getApplication<Application>()
            app.stopService(Intent(app, Ts6SessionService::class.java))
        }
    }

    override fun onCleared() {
        super.onCleared()
        Ts6WidgetProvider.onControlCallback = null
        sessionManager.leaveWatching("cleared")
        webRtcEngine.release()
        tsClient.disconnect()
    }
}

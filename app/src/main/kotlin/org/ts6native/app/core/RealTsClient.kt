package org.ts6native.app.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.github.manevolent.ts3j.command.SingleCommand
import com.github.manevolent.ts3j.command.parameter.CommandSingleParameter
import com.github.manevolent.ts3j.event.ChannelCreateEvent
import com.github.manevolent.ts3j.event.ChannelDeletedEvent
import com.github.manevolent.ts3j.event.ChannelEditedEvent
import com.github.manevolent.ts3j.event.ChannelListEvent
import com.github.manevolent.ts3j.event.ClientJoinEvent
import com.github.manevolent.ts3j.event.ClientLeaveEvent
import com.github.manevolent.ts3j.event.ClientMovedEvent
import com.github.manevolent.ts3j.event.ConnectedEvent
import com.github.manevolent.ts3j.event.DisconnectedEvent
import com.github.manevolent.ts3j.event.TS3Listener
import com.github.manevolent.ts3j.event.TextMessageEvent
import com.github.manevolent.ts3j.protocol.ProtocolRole
import com.github.manevolent.ts3j.protocol.client.ClientConnectionState
import com.github.manevolent.ts3j.protocol.socket.client.AbstractTeamspeakClientSocket
import com.github.manevolent.ts3j.protocol.socket.client.LocalTeamspeakClientSocket
import org.ts6native.proto.ServerCapabilities
import org.ts6native.proto.Ts6Command
import org.ts6native.proto.Ts6Transport
import java.io.IOException
import java.net.InetSocketAddress
import java.net.UnknownHostException
import java.util.concurrent.Executors
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

enum class ConnStatus { IDLE, CONNECTING, CONNECTED, DISCONNECTED, ERROR }

data class TsChannelModel(
    val id: Int,
    var parentId: Int = 0,
    var name: String = "",
    var order: Int = 0,
    var hasPassword: Boolean = false,
)

data class TsUserModel(
    val id: Int,
    var nickname: String,
    var channelId: Int,
    var inputMuted: Boolean = false,
    var outputMuted: Boolean = false,
)

data class TsChannelFlatRow(
    val id: Int,
    val name: String,
    val depth: Int,
    val hasPassword: Boolean,
    val users: List<TsUserModel>,
)

/**
 * 真实 TeamSpeak 3 / 6 服务器连接引擎（基于 `ts3j.jar` + `AudioEngine` + `IdentityStore`）。
 *
 * 继承了 `ts3-android-client` 在真机和真实服务器上验证过的全部修复：
 * - 代际号防重连竞态（避免 `too many clones already connected`）
 * - 所有模型变更统一投递到主线程（避免 `ConcurrentModificationException`）
 * - 访客权限下完全依靠服务器推送事件构建频道树与用户列表
 * - 通过 `clid` + `identity uid` 双重判据丢弃自己消息的回显
 */
class RealTsClient(
    private val context: Context,
    private val onStateChanged: (ConnStatus, String) -> Unit,
    private val onChannelsUpdated: (List<TsChannelFlatRow>, Int, Int) -> Unit,
    private val onChatMessage: (from: String, text: String, system: Boolean, mine: Boolean) -> Unit,
    private val onTalkingChanged: (Set<Int>) -> Unit = {},
    private val onMicTelemetry: (levelDb: Float, selfTalking: Boolean) -> Unit = { _, _ -> },
    private val onRawNotification: (Ts6Command) -> Unit = {},
) : Ts6Transport {
    companion object {
        private const val CONNECT_TIMEOUT_MS = 20_000L
        private const val MAX_ATTEMPTS = 3
        private const val REMOTE_TALK_HOLD_MS = 400L
        private const val METER_TICK_MS = 100L
        private const val TAG = "TS"

        @Volatile
        var currentInstance: RealTsClient? = null
    }

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "Ts6Connect").apply { isDaemon = true }
    }
    /** 独立信令发送线程池：避免大量 ICE 候选排队阻塞断线登出（logout）。 */
    private val signalExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "Ts6Signal").apply { isDaemon = true }
    }
    private val manualStop = AtomicBoolean(false)

    init {
        currentInstance = this
    }

    @Volatile
    private var connectGeneration = 0

    @Volatile
    private var activeClient: LocalTeamspeakClientSocket? = null

    @Volatile
    private var socket: LocalTeamspeakClientSocket? = null

    @Volatile
    private var audio: AudioEngine? = null

    @Volatile
    private var lastServerError: String? = null

    @Volatile
    override var myClientId: Int = 0
        private set

    @Volatile
    var myChannelId: Int = 0
        private set

    @Volatile
    private var myUniqueId: String = ""

    @Volatile
    private var state: ConnStatus = ConnStatus.IDLE

    private val channels = LinkedHashMap<Int, TsChannelModel>()
    private val users = LinkedHashMap<Int, TsUserModel>()
    private val talkingUntilByClientId = java.util.concurrent.ConcurrentHashMap<Int, Long>()
    private var lastReportedTalking: Set<Int> = emptySet()
    private val rebuildLock = Any()
    private var rebuildScheduled = false
    private var meterRunning = false

    @Volatile
    var initialVadEnabled: Boolean = true
    @Volatile
    var initialVadThresholdDb: Float = -42f
    @Volatile
    var initialHumanVoiceFilter: Boolean = true
    @Volatile
    var initialMicGain: Float = 1.0f

    private val meterRunnable = object : Runnable {
        override fun run() {
            if (!meterRunning) return
            val now = System.currentTimeMillis()
            val eng = audio
            val selfTalking = eng?.isSelfTalking == true && eng.muted.not()
            val db = eng?.lastInputDb ?: -60f
            if (selfTalking && myClientId > 0) {
                talkingUntilByClientId[myClientId] = now + 220L
            }
            val active = HashSet<Int>()
            val it = talkingUntilByClientId.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (entry.value > now) {
                    active.add(entry.key)
                } else {
                    it.remove()
                }
            }
            if (active != lastReportedTalking) {
                lastReportedTalking = active
                onTalkingChanged(active)
            }
            onMicTelemetry(db, selfTalking)
            main.postDelayed(this, METER_TICK_MS)
        }
    }

    private val returnCodeSeq = AtomicInteger(0)

    override val isConnected: Boolean get() = state == ConnStatus.CONNECTED

    /** 默认开启 STREAM_P2P，真实连接时会在 TS6 服务器返回 initserver 或 stream 通知时确认。 */
    override val serverCapabilities: ServerCapabilities
        get() = ServerCapabilities(setOf("STREAM_P2P"))

    override fun nextReturnCode(): String = "ts6-${returnCodeSeq.incrementAndGet()}"

    override fun resolveNickname(clientId: Int): String = users[clientId]?.nickname ?: "User#$clientId"

    override fun sendCommand(command: Ts6Command) {
        val client = socket ?: return
        val isAnswer = command.params["json"]?.contains("\"cmd\":\"answer\"") == true
        signalExecutor.execute {
            try {
                // ts3j 的 executeCommand 会自动添加 return_code，重复传入会抛 return_code already set
                val params = command.params.entries
                    .filterNot { (k, _) -> k == "return_code" }
                    .map { (k, v) -> CommandSingleParameter(k, v) }
                val single = SingleCommand(command.name, ProtocolRole.CLIENT, params)
                val sizeBytes = command.utf8Size()
                if (isAnswer) {
                    DiagLog.info("TS6-TX", "${command.name} [answer] bytes=$sizeBytes")
                } else {
                    DiagLog.info("TS6-TX", "${command.name} (${params.size} params)")
                }
                val resp = client.executeCommand(single)
                if (isAnswer) {
                    runCatching { resp.get(5000L) }
                        .onSuccess { DiagLog.info("TS6-TX", "answer 已被服务器确认") }
                        .onFailure { DiagLog.warn("TS6-TX", "answer 确认异常: ${it.message}") }
                }
            } catch (t: Throwable) {
                DiagLog.error("TS6-TX", "发送命令 ${command.name} 失败", t)
            }
        }
    }

    fun connect(host: String, port: Int, nickname: String, password: String) {
        if (isConnected) {
            DiagLog.info(TAG, "已经在线，忽略重复连接请求")
            return
        }
        val cleanHost = host.trim()
        val cleanNick = nickname.trim()
        if (cleanHost.isEmpty()) {
            setState(ConnStatus.ERROR, "请输入服务器地址")
            return
        }
        if (cleanNick.length < 3) {
            setState(ConnStatus.ERROR, "昵称至少需要 3 个字符")
            return
        }

        val generation = ++connectGeneration
        manualStop.set(false)

        executor.execute {
            post {
                channels.clear()
                users.clear()
                myClientId = 0
                myChannelId = 0
                onChannelsUpdated(emptyList(), 0, 0)
            }

            DiagLog.info(TAG, "========== 开始连接 $cleanHost:$port ==========")
            val identity = try {
                IdentityStore.identity(appContext)
            } catch (t: Throwable) {
                DiagLog.error(TAG, "身份密钥生成失败", t)
                setState(ConnStatus.ERROR, "身份密钥生成失败：${t.message}")
                return@execute
            }
            myUniqueId = runCatching { identity.uid.toBase64() }.getOrDefault("")
            DiagLog.info(TAG, "身份 UID：$myUniqueId")

            var lastError = "未知错误"
            var attempt = 0
            while (!manualStop.get() && attempt < MAX_ATTEMPTS && !isStale(generation)) {
                attempt++
                setState(
                    ConnStatus.CONNECTING,
                    if (attempt == 1) "正在连接 $cleanHost:$port…" else "第 $attempt/$MAX_ATTEMPTS 次重试…",
                )

                var client: LocalTeamspeakClientSocket? = null
                try {
                    client = buildSocket(cleanNick)
                    val address = InetSocketAddress(cleanHost, port)
                    if (address.isUnresolved) {
                        throw UnknownHostException("无法解析主机名 $cleanHost")
                    }
                    DiagLog.info(TAG, "解析地址：${address.address?.hostAddress}:$port")

                    val startedAt = System.currentTimeMillis()
                    lastServerError = null

                    val connector = Thread({
                        try {
                            client.connect(address, password, CONNECT_TIMEOUT_MS)
                        } catch (t: Throwable) {
                            if (lastServerError == null) lastServerError = describe(t)
                        }
                    }, "Ts6ConnectWorker").apply { isDaemon = true }
                    connector.start()

                    val deadline = startedAt + CONNECT_TIMEOUT_MS
                    var ok = false
                    while (System.currentTimeMillis() < deadline) {
                        if (isStale(generation)) {
                            logout(client)
                            return@execute
                        }
                        when (client.state) {
                            ClientConnectionState.CONNECTED -> ok = true
                            ClientConnectionState.DISCONNECTED -> {
                                lastServerError?.let { throw IOException(it) }
                            }
                            else -> Unit
                        }
                        if (ok) break
                        Thread.sleep(100L)
                    }

                    if (!ok) {
                        throw TimeoutException("等待连接超时（${CONNECT_TIMEOUT_MS / 1000} 秒）")
                    }
                    if (isStale(generation)) {
                        logout(client)
                        return@execute
                    }

                    socket = client
                    DiagLog.info(TAG, "连接成功！耗时 ${System.currentTimeMillis() - startedAt} ms, clid=${client.clientId}")
                    attachAudio(client)
                    setState(ConnStatus.CONNECTED, "已连接 $cleanHost:$port")
                    return@execute
                } catch (t: Throwable) {
                    lastError = describe(t)
                    DiagLog.error(TAG, "第 $attempt 次连接失败：$lastError", t)
                    runCatching { client?.close() }
                    socket = null

                    if (attempt < MAX_ATTEMPTS && !manualStop.get() && !isStale(generation)) {
                        val ghost = lastError.contains("clone", ignoreCase = true)
                        val waitMs = if (ghost) 10_000L else 1_500L * attempt
                        setState(ConnStatus.CONNECTING, "第 $attempt 次失败：$lastError（${waitMs / 1000}s 后重试）")
                        runCatching { Thread.sleep(waitMs) }
                    }
                }
            }

            if (!isStale(generation) && !manualStop.get()) {
                setState(ConnStatus.ERROR, "连接失败：$lastError")
            }
        }
    }

    fun disconnect() {
        val client = detachForDisconnect()
        if (client != null) {
            // 使用独立线程立即登出，避免排在 connect/signal 队列后面
            Thread({ logout(client) }, "Ts6Logout").apply {
                isDaemon = true
                start()
            }
        }
        setState(ConnStatus.DISCONNECTED, "已断开")
    }

    /** 同步登出（供前台服务 onTaskRemoved 调用），最多等待 [timeoutMs] 让服务器立即释放身份。 */
    fun disconnectBlocking(timeoutMs: Long = 2_000L) {
        val client = detachForDisconnect()
        setState(ConnStatus.DISCONNECTED, "已断开")
        if (client == null) return
        val latch = java.util.concurrent.CountDownLatch(1)
        Thread({
            logout(client)
            latch.countDown()
        }, "Ts6LogoutSync").apply {
            isDaemon = true
            start()
        }
        runCatching { latch.await(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS) }
    }

    fun joinChannel(channelId: Int, password: String = "") {
        val client = socket ?: return
        executor.execute {
            try {
                DiagLog.info(TAG, "切换频道 → cid=$channelId")
                client.joinChannel(channelId, password)
            } catch (t: Throwable) {
                val why = describe(t)
                DiagLog.error(TAG, "切换频道失败", t)
                post { onChatMessage("系统", "切换频道失败：$why", true, false) }
            }
        }
    }

    fun sendChannelMessage(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        val client = socket
        if (client == null) {
            post { onChatMessage("系统", "发送失败：当前未连接", true, false) }
            return
        }
        val cid = currentChannelId()
        if (cid <= 0) {
            post { onChatMessage("系统", "发送失败：尚未拿到当前频道 ID，请稍候", true, false) }
            return
        }

        post { onChatMessage("我", clean, false, true) }
        executor.execute {
            try {
                DiagLog.info(TAG, "发送频道消息 → cid=$cid (${clean.length} 字)")
                client.sendChannelMessage(cid, clean)
            } catch (t: Throwable) {
                val why = describe(t)
                DiagLog.error(TAG, "发送消息失败", t)
                post { onChatMessage("系统", "发送失败：$why", true, false) }
            }
        }
    }

    fun setMuted(muted: Boolean) {
        audio?.updateMuted(muted)
        if (myClientId > 0) {
            users[myClientId]?.inputMuted = muted
            scheduleRebuild()
        }
        // 同步给 TS 服务器，让电脑端也能看到我们的闭麦图标
        if (isConnected) {
            sendCommand(Ts6Command.build("clientupdate", "client_input_muted" to if (muted) 1 else 0))
        }
    }

    fun setOutputMuted(muted: Boolean) {
        audio?.updateOutputMuted(muted)
        if (myClientId > 0) {
            users[myClientId]?.outputMuted = muted
            if (muted) users[myClientId]?.inputMuted = true
            scheduleRebuild()
        }
        if (isConnected) {
            sendCommand(
                Ts6Command.build(
                    "clientupdate",
                    "client_output_muted" to if (muted) 1 else 0,
                    "client_input_muted" to if (muted || audio?.muted == true) 1 else 0,
                ),
            )
        }
    }

    fun setVadEnabled(enabled: Boolean) {
        initialVadEnabled = enabled
        audio?.vadEnabled = enabled
    }

    fun setVadThresholdDb(db: Float) {
        initialVadThresholdDb = db
        audio?.vadThresholdDb = db
    }

    fun setHumanVoiceFilter(enabled: Boolean) {
        initialHumanVoiceFilter = enabled
        audio?.humanVoiceFilter = enabled
    }

    fun setMicGain(gain: Float) {
        initialMicGain = gain
        audio?.micGain = gain
    }

    fun setRoute(route: AudioRoute) {
        audio?.let { it.route = route }
    }

    fun availableRoutes(): List<AudioRoute> =
        audio?.availableRoutes() ?: listOf(AudioRoute.SPEAKER, AudioRoute.EARPIECE)

    fun currentInputName(): String = audio?.currentInputName() ?: "音频未启动"

    fun currentRoute(): AudioRoute = audio?.route ?: AudioRoute.SPEAKER

    private fun buildSocket(nickname: String): LocalTeamspeakClientSocket {
        val client = object : LocalTeamspeakClientSocket() {
            override fun process(socket: AbstractTeamspeakClientSocket, command: SingleCommand) {
                val name = command.name.orEmpty()
                if (name.startsWith("notify") && name.contains("stream", ignoreCase = true)) {
                    val map = LinkedHashMap<String, String>()
                    for (p in command.parameters) {
                        if (p is CommandSingleParameter) {
                            map[p.name] = p.value.orEmpty()
                        }
                    }
                    if (name == "notifystreamsignaling") {
                        val jsonPreview = map["json"].orEmpty().take(120)
                        DiagLog.info("TS6-RX", "$name $jsonPreview")
                    } else {
                        DiagLog.info("TS6-RX", "$name keys=${map.keys}")
                    }
                    post { onRawNotification(Ts6Command(name, map)) }
                    return
                }
                super.process(socket, command)
            }
        }
        activeClient = client
        client.setIdentity(IdentityStore.identity(appContext))
        client.setNickname(nickname)
        client.setExceptionHandler { t ->
            DiagLog.error(TAG, "ts3j 异常", t)
            lastServerError = describe(t)
        }

        client.addListener(object : TS3Listener {
            private fun stale(): Boolean = activeClient !== client
            private fun onMain(block: () -> Unit) {
                post { if (!stale()) block() }
            }

            override fun onConnected(e: ConnectedEvent) {
                val id = client.clientId
                onMain {
                    myClientId = id
                    refreshSelfChannel()
                    DiagLog.info(TAG, "握手完成：clid=$id, cid=$myChannelId")
                    scheduleRebuild()
                }
            }

            override fun onDisconnected(e: DisconnectedEvent) {
                if (stale()) return
                stopMeterTicker()
                audio?.stop()
                audio = null
                if (!manualStop.get()) {
                    setState(ConnStatus.DISCONNECTED, "已被断开（reason ${e.reasonId}）")
                }
            }

            override fun onChannelList(e: ChannelListEvent) {
                val map = LinkedHashMap(e.map)
                onMain { applyChannel(map) }
            }

            override fun onChannelCreate(e: ChannelCreateEvent) {
                val map = LinkedHashMap(e.map)
                onMain { applyChannel(map) }
            }

            override fun onChannelEdit(e: ChannelEditedEvent) {
                val map = LinkedHashMap(e.map)
                onMain { applyChannel(map) }
            }

            override fun onChannelDeleted(e: ChannelDeletedEvent) {
                val id = e.channelId
                onMain {
                    channels.remove(id)
                    scheduleRebuild()
                }
            }

            override fun onClientJoin(e: ClientJoinEvent) {
                val id = e.clientId
                val nick = e.clientNickname ?: "?"
                val cid = e.clientTargetId
                val inMute = e.isClientInputMuted
                val outMute = e.isClientOutputMuted
                onMain {
                    val user = users.getOrPut(id) { TsUserModel(id, nick, cid) }
                    user.nickname = nick
                    user.channelId = cid
                    user.inputMuted = inMute
                    user.outputMuted = outMute
                    refreshSelfChannel()
                    scheduleRebuild()
                }
            }

            override fun onClientLeave(e: ClientLeaveEvent) {
                val id = e.clientId
                onMain {
                    users.remove(id)
                    scheduleRebuild()
                }
            }

            override fun onClientMoved(e: ClientMovedEvent) {
                val id = e.clientId
                val target = e.targetChannelId
                onMain {
                    users[id]?.channelId = target
                    refreshSelfChannel()
                    scheduleRebuild()
                }
            }

            override fun onTextMessage(e: TextMessageEvent) {
                val from = e.invokerName ?: "?"
                val text = e.message ?: return
                val invokerId = e.invokerId
                val invokerUid = e.invokerUniqueId ?: ""
                onMain {
                    val selfByClid = invokerId != 0 && invokerId == myClientId
                    val selfByUid = invokerUid.isNotEmpty() && invokerUid == myUniqueId
                    if (selfByClid || selfByUid) return@onMain
                    onChatMessage(from, text, false, false)
                }
            }
        })
        return client
    }

    private fun attachAudio(client: LocalTeamspeakClientSocket) {
        DiagLog.info(TAG, "正在启动双向 Opus 语音引擎…")
        val engine = AudioEngine(appContext) { msg ->
            DiagLog.error(TAG, msg)
            post { onChatMessage("系统", msg, true, false) }
        }.apply {
            vadEnabled = initialVadEnabled
            vadThresholdDb = initialVadThresholdDb
            humanVoiceFilter = initialHumanVoiceFilter
            micGain = initialMicGain
        }
        if (engine.start()) {
            audio = engine
            client.setMicrophone(engine.microphone)
            startMeterTicker()
            DiagLog.info(TAG, "语音引擎已启动（48 kHz 单声道, 20 ms 帧, Concentus Opus）")
        } else {
            post { onChatMessage("系统", "语音不可用：麦克风启动失败（文字聊天仍可用）", true, false) }
        }
        client.setVoiceHandler { packet ->
            val senderId = packet.clientId
            if (senderId > 0) {
                talkingUntilByClientId[senderId] = System.currentTimeMillis() + REMOTE_TALK_HOLD_MS
            }
            audio?.onVoicePacket(packet)
        }
    }

    private fun startMeterTicker() {
        post {
            if (!meterRunning) {
                meterRunning = true
                main.post(meterRunnable)
            }
        }
    }

    private fun stopMeterTicker() {
        meterRunning = false
        main.removeCallbacks(meterRunnable)
        talkingUntilByClientId.clear()
        if (lastReportedTalking.isNotEmpty()) {
            lastReportedTalking = emptySet()
            post { onTalkingChanged(emptySet()) }
        }
        post { onMicTelemetry(-60f, false) }
    }

    private fun applyChannel(map: Map<String, String>) {
        val cid = map["cid"]?.toIntOrNull() ?: return
        val node = channels.getOrPut(cid) { TsChannelModel(cid) }
        map["cpid"]?.toIntOrNull()?.let { node.parentId = it }
        map["channel_name"]?.let { node.name = it }
        map["channel_order"]?.toIntOrNull()?.let { node.order = it }
        map["channel_flag_password"]?.let { node.hasPassword = it == "1" }
        scheduleRebuild()
    }

    private fun scheduleRebuild() {
        synchronized(rebuildLock) {
            if (rebuildScheduled) return
            rebuildScheduled = true
        }
        main.post {
            synchronized(rebuildLock) { rebuildScheduled = false }
            rebuildTree()
        }
    }

    private fun refreshSelfChannel() {
        val id = myClientId
        if (id > 0) users[id]?.let { myChannelId = it.channelId }
    }

    private fun currentChannelId(): Int {
        val id = myClientId
        if (id > 0) users[id]?.channelId?.let { return it }
        return myChannelId
    }

    private fun rebuildTree() {
        refreshSelfChannel()
        val childrenMap = HashMap<Int, MutableList<TsChannelModel>>()
        val roots = mutableListOf<TsChannelModel>()
        for (ch in channels.values) {
            if (ch.parentId != ch.id && channels.containsKey(ch.parentId)) {
                childrenMap.getOrPut(ch.parentId) { mutableListOf() }.add(ch)
            } else {
                roots.add(ch)
            }
        }
        val usersByCh = users.values.groupBy { it.channelId }

        val flat = ArrayList<TsChannelFlatRow>(channels.size)
        val seen = HashSet<Int>()
        fun walk(node: TsChannelModel, depth: Int) {
            if (!seen.add(node.id)) return
            val chUsers = usersByCh[node.id]?.sortedBy { it.nickname.lowercase() }.orEmpty()
            flat.add(TsChannelFlatRow(node.id, node.name, depth, node.hasPassword, chUsers))
            childrenMap[node.id]?.sortedBy { it.order }?.forEach { walk(it, depth + 1) }
        }
        roots.sortedBy { it.order }.forEach { walk(it, 0) }
        onChannelsUpdated(flat, currentChannelId(), myClientId)
    }

    private fun detachForDisconnect(): LocalTeamspeakClientSocket? {
        connectGeneration++
        manualStop.set(true)
        stopMeterTicker()
        audio?.stop()
        audio = null
        val client = socket
        socket = null
        activeClient = null
        return client
    }

    private fun logout(client: LocalTeamspeakClientSocket) {
        try {
            if (client.state == ClientConnectionState.CONNECTED) {
                DiagLog.info(TAG, "正在登出，释放服务器身份…")
                client.disconnect("client closed")
            }
        } catch (t: Throwable) {
            DiagLog.error(TAG, "登出异常", t)
        }
        runCatching { client.close() }
    }

    private fun isStale(gen: Int): Boolean = gen != connectGeneration

    private fun setState(newState: ConnStatus, text: String) {
        state = newState
        DiagLog.info(TAG, "状态 → $newState：$text")
        post { onStateChanged(newState, text) }
    }

    private fun post(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    private fun describe(t: Throwable): String {
        val parts = StringBuilder()
        var cur: Throwable? = t
        var depth = 0
        while (cur != null && depth < 5) {
            val msg = cur.message
            if (!msg.isNullOrBlank() && !parts.contains(msg)) {
                if (parts.isNotEmpty()) parts.append(" / ")
                parts.append(msg)
            }
            cur = cur.cause
            depth++
        }
        val text = parts.toString().ifBlank { t.javaClass.simpleName }
        return if (text.contains("too many clones", ignoreCase = true)) {
            "服务器上还挂着此身份的旧连接（too many clones already connected）"
        } else {
            text
        }
    }
}

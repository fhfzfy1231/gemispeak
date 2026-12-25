package org.ts6native.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.CallEnd
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.HeadsetOff
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.ScreenShare
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import org.ts6native.app.vm.ChannelUiItem
import org.ts6native.app.vm.Ts6UiState
import org.ts6native.proto.StreamInfo
import org.webrtc.EglBase
import org.webrtc.VideoTrack
import kotlin.math.roundToInt

private val TalkingBlue = Color(0xFF4D6BFE)
private val TalkingGreen = Color(0xFF16B8A6)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServerScreen(
    state: Ts6UiState,
    videoTrack: VideoTrack?,
    eglBase: EglBase,
    onChannelClick: (ChannelUiItem) -> Unit,
    onJoinLockedChannel: (String) -> Unit,
    onDismissPasswordPrompt: () -> Unit,
    onRefreshStreams: () -> Unit,
    onWatchStream: (StreamInfo) -> Unit,
    onStopWatching: () -> Unit,
    onToggleFullscreen: () -> Unit,
    onToggleMic: () -> Unit,
    onToggleOutputMuted: () -> Unit,
    onCycleAudioRoute: () -> Unit,
    onSetVadEnabled: (Boolean) -> Unit,
    onSetVadThresholdDb: (Float) -> Unit,
    onSetHumanVoiceFilter: (Boolean) -> Unit,
    onSetMicGain: (Float) -> Unit,
    onRefreshInputDevice: () -> Unit,
    onUpdateTurnConfig: (Boolean, String, String, String) -> Unit,
    onToggleDarkMode: () -> Unit,
    onSendChat: (String) -> Unit,
    onOpenLog: () -> Unit,
    onDisconnect: () -> Unit,
) {
    if (state.watchingStream != null && state.watchingFullscreen) {
        StreamPlayerView(
            stream = state.watchingStream,
            videoTrack = videoTrack,
            eglBase = eglBase,
            iceState = state.watchingIceState,
            fullscreen = true,
            onToggleFullscreen = onToggleFullscreen,
            onClose = onStopWatching,
        )
        return
    }
    var selectedTab by remember { mutableIntStateOf(0) }
    var draft by remember { mutableStateOf("") }
    var showVoiceSettings by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(state.host.ifBlank { "TeamSpeak" }, style = MaterialTheme.typography.titleMedium)
                        Text(
                            text = "已连接 · ${state.talkingClientIds.size} 人正在说话",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (state.talkingClientIds.isNotEmpty()) TalkingGreen else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    IconButton(onClick = onToggleDarkMode) {
                        Icon(
                            imageVector = if (state.darkMode) Icons.Default.LightMode else Icons.Default.DarkMode,
                            contentDescription = "切换深浅色主题",
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                    IconButton(onClick = onRefreshStreams) {
                        Icon(Icons.Default.LiveTv, contentDescription = "刷新 TS6 直播")
                    }
                    IconButton(onClick = {
                        onRefreshInputDevice()
                        showVoiceSettings = true
                    }) {
                        Icon(Icons.Default.Tune, contentDescription = "语音检测与阈值设置")
                    }
                    TextButton(onClick = onOpenLog) { Text("日志") }
                    IconButton(onClick = onDisconnect) {
                        Icon(Icons.Default.CallEnd, contentDescription = "断开", tint = MaterialTheme.colorScheme.error)
                    }
                },
            )
        },
        bottomBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                // 底部迷你电平条，随时能看到自己是否触发人声检测
                VoiceLevelBar(
                    levelDb = state.micLevelDb,
                    thresholdDb = state.vadThresholdDb,
                    active = state.selfTalking && !state.micMuted,
                    showThreshold = state.vadEnabled,
                    modifier = Modifier.fillMaxWidth().height(8.dp),
                )
                Spacer(Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Button(
                        onClick = onToggleMic,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(if (state.micMuted) Icons.Default.MicOff else Icons.Default.Mic, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text(if (state.micMuted) "已闭麦" else "闭麦", maxLines = 1)
                    }
                    Button(
                        onClick = onToggleOutputMuted,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(
                            if (state.outputMuted) Icons.Default.HeadsetOff else Icons.AutoMirrored.Filled.VolumeOff,
                            contentDescription = null,
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(if (state.outputMuted) "已闭耳" else "闭耳", maxLines = 1)
                    }
                    Button(
                        onClick = onCycleAudioRoute,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.VolumeUp, contentDescription = null)
                        Spacer(Modifier.width(4.dp))
                        Text(state.audioRoute.label.take(2), maxLines = 1)
                    }
                }
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            if (state.watchingStream != null) {
                StreamPlayerView(
                    stream = state.watchingStream,
                    videoTrack = videoTrack,
                    eglBase = eglBase,
                    iceState = state.watchingIceState,
                    fullscreen = false,
                    onToggleFullscreen = onToggleFullscreen,
                    onClose = onStopWatching,
                )
            } else if (state.streams.isNotEmpty()) {
                Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                    Text("频道内正在直播（点击观看）", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(4.dp))
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(state.streams, key = { it.streamId }) { stream ->
                            AssistChip(
                                onClick = { onWatchStream(stream) },
                                label = { Text("${stream.ownerNickname.ifBlank { "主播" }}: ${stream.name}") },
                                leadingIcon = { Icon(Icons.Default.PlayArrow, contentDescription = null) },
                            )
                        }
                    }
                }
            }

            TabRow(selectedTabIndex = selectedTab) {
                Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 }, text = { Text("频道") })
                Tab(selected = selectedTab == 1, onClick = { selectedTab = 1 }, text = { Text("聊天") })
            }

            if (selectedTab == 0) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(state.channels, key = { it.id }) { ch ->
                        val isCurrent = ch.id == state.currentChannelId
                        Card(
                            colors = CardDefaults.cardColors(
                                containerColor = if (isCurrent) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.surface,
                            ),
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = (ch.depth.coerceAtMost(6) * 16).dp)
                                .clickable { onChannelClick(ch) },
                        ) {
                            Column(modifier = Modifier.padding(12.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        text = if (isCurrent) "▸ ${ch.name}" else ch.name,
                                        fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                                        modifier = Modifier.weight(1f),
                                    )
                                    if (ch.locked) {
                                        Icon(
                                            Icons.Default.Lock,
                                            contentDescription = "加密频道",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                ch.users.forEach { user ->
                                    val isSelf = user.id == state.myClientId && state.myClientId > 0
                                    val effectiveInputMuted = user.inputMuted || (isSelf && state.micMuted)
                                    val effectiveOutputMuted = user.outputMuted || (isSelf && state.outputMuted)
                                    val isTalking = state.talkingClientIds.contains(user.id) && !effectiveInputMuted && !effectiveOutputMuted
                                    val isStreaming = state.streams.any { it.ownerClientId == user.id }
                                    Row(
                                        modifier = Modifier.padding(start = 10.dp, top = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        SpeakingDot(
                                            talking = isTalking,
                                            inputMuted = effectiveInputMuted,
                                            outputMuted = effectiveOutputMuted,
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text(
                                            text = user.nickname,
                                            fontWeight = if (isTalking) FontWeight.SemiBold else FontWeight.Normal,
                                            color = when {
                                                isTalking -> TalkingGreen
                                                effectiveInputMuted || effectiveOutputMuted -> MaterialTheme.colorScheme.onSurfaceVariant
                                                else -> MaterialTheme.colorScheme.onSurface
                                            },
                                            modifier = Modifier.weight(1f),
                                        )
                                        if (isStreaming) {
                                            Icon(
                                                Icons.Default.ScreenShare,
                                                contentDescription = "直播中",
                                                tint = TalkingBlue,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                Column(modifier = Modifier.fillMaxSize()) {
                    LazyColumn(
                        modifier = Modifier.weight(1f).padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(state.messages) { msg ->
                            Text(
                                text = if (msg.system) msg.text else "${msg.sender}: ${msg.text}",
                                color = when {
                                    msg.system -> MaterialTheme.colorScheme.onSurfaceVariant
                                    msg.mine -> MaterialTheme.colorScheme.primary
                                    else -> MaterialTheme.colorScheme.onSurface
                                },
                            )
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = draft,
                            onValueChange = { draft = it },
                            placeholder = { Text("发送频道消息...") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = {
                            onSendChat(draft)
                            draft = ""
                        }) { Text("发送") }
                    }
                }
            }
        }
    }

    if (showVoiceSettings) {
        var turnUrl by remember(state.turnUrl) { mutableStateOf(state.turnUrl) }
        var turnUser by remember(state.turnUser) { mutableStateOf(state.turnUser) }
        var turnPass by remember(state.turnPass) { mutableStateOf(state.turnPass) }
        AlertDialog(
            onDismissRequest = {
                onUpdateTurnConfig(state.turnEnabled, turnUrl, turnUser, turnPass)
                showVoiceSettings = false
            },
            title = { Text("语音检测与 TURN 中继设置") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = "当前麦克风：${state.inputDeviceName}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Text(
                        text = "实时电平：${state.micLevelDb.roundToInt()} dB" +
                            if (state.selfTalking) "（已触发发送）" else "",
                        style = MaterialTheme.typography.labelLarge,
                        color = if (state.selfTalking) TalkingGreen else MaterialTheme.colorScheme.onSurface,
                    )
                    VoiceLevelBar(
                        levelDb = state.micLevelDb,
                        thresholdDb = state.vadThresholdDb,
                        active = state.selfTalking && !state.micMuted,
                        showThreshold = state.vadEnabled,
                        modifier = Modifier.fillMaxWidth().height(16.dp),
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("语音激活检测（VAD）")
                        Switch(checked = state.vadEnabled, onCheckedChange = onSetVadEnabled)
                    }

                    if (state.vadEnabled) {
                        Text("触发阈值：${state.vadThresholdDb.roundToInt()} dB（越高越不容易误触）")
                        Slider(
                            value = state.vadThresholdDb,
                            onValueChange = onSetVadThresholdDb,
                            valueRange = -55f..-10f,
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("人声频率滤波（防震动/底噪）")
                            Switch(checked = state.humanVoiceFilter, onCheckedChange = onSetHumanVoiceFilter)
                        }
                    }

                    Text("麦克风增益：${"%.1f".format(state.micGain)}×")
                    Slider(
                        value = state.micGain,
                        onValueChange = onSetMicGain,
                        valueRange = 0.5f..4.0f,
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("启用 TURN 中继（流量看直播）")
                        Switch(
                            checked = state.turnEnabled,
                            onCheckedChange = { onUpdateTurnConfig(it, turnUrl, turnUser, turnPass) },
                        )
                    }
                    if (state.turnEnabled) {
                        OutlinedTextField(
                            value = turnUrl,
                            onValueChange = { turnUrl = it },
                            label = { Text("TURN 地址") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = turnUser,
                            onValueChange = { turnUser = it },
                            label = { Text("用户名") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = turnPass,
                            onValueChange = { turnPass = it },
                            label = { Text("密码") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    onUpdateTurnConfig(state.turnEnabled, turnUrl, turnUser, turnPass)
                    showVoiceSettings = false
                }) { Text("保存") }
            },
        )
    }

    state.passwordPromptChannel?.let { ch ->
        var chPwd by remember(ch.id) { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = onDismissPasswordPrompt,
            title = { Text("输入频道密码") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("频道「${ch.name}」需要密码：")
                    OutlinedTextField(
                        value = chPwd,
                        onValueChange = { chPwd = it },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { onJoinLockedChannel(chPwd) }) { Text("进入") }
            },
            dismissButton = {
                TextButton(onClick = onDismissPasswordPrompt) { Text("取消") }
            },
        )
    }
}

/**
 * TeamSpeak 风格说话指示圈：
 * - 说话中：实心亮青色圆（●）
 * - 未说话：空心描边圆（○）
 * - 静音：暗灰小圆点 / 静音色
 */
@Composable
private fun SpeakingDot(
    talking: Boolean,
    inputMuted: Boolean,
    outputMuted: Boolean,
) {
    val size = 12.dp
    when {
        talking -> {
            Box(
                modifier = Modifier
                    .size(size)
                    .clip(CircleShape)
                    .background(TalkingBlue),
            )
        }
        outputMuted || inputMuted -> {
            Box(
                modifier = Modifier
                    .size(size)
                    .clip(CircleShape)
                    .border(1.5.dp, Color(0xFFFF5C77), CircleShape),
            )
        }
        else -> {
            Box(
                modifier = Modifier
                    .size(size)
                    .clip(CircleShape)
                    .border(1.8.dp, TalkingBlue.copy(alpha = 0.75f), CircleShape),
            )
        }
    }
}

/**
 * 带阈值刻度线的实时音量电平条（-60 dB .. 0 dB）。
 */
@Composable
private fun VoiceLevelBar(
    levelDb: Float,
    thresholdDb: Float,
    active: Boolean,
    showThreshold: Boolean,
    modifier: Modifier = Modifier,
) {
    val levelFraction = ((levelDb + 60f) / 60f).coerceIn(0f, 1f)
    val thresholdFraction = ((thresholdDb + 60f) / 60f).coerceIn(0f, 1f)
    val barColor = if (active) TalkingGreen else MaterialTheme.colorScheme.outline
    val trackColor = MaterialTheme.colorScheme.surfaceVariant

    Canvas(
        modifier = modifier
            .clip(RoundedCornerShape(4.dp))
            .background(trackColor),
    ) {
        drawRect(
            color = barColor,
            topLeft = Offset.Zero,
            size = Size(width = size.width * levelFraction, height = size.height),
        )
        if (showThreshold) {
            val x = size.width * thresholdFraction
            drawLine(
                color = Color(0xFFFFC857),
                start = Offset(x, 0f),
                end = Offset(x, size.height),
                strokeWidth = 3f,
            )
        }
    }
}

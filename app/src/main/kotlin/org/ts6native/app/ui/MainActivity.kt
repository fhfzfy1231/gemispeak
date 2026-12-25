package org.ts6native.app.ui

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import org.ts6native.app.core.Ts6WidgetProvider
import org.ts6native.app.vm.Ts6ViewModel

class MainActivity : ComponentActivity() {
    private val viewModel by viewModels<Ts6ViewModel>()

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val perms = buildList {
            add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        permissionLauncher.launch(perms.toTypedArray())

        if (intent?.getBooleanExtra(Ts6WidgetProvider.EXTRA_AUTO_CONNECT, false) == true) {
            viewModel.connectIfConfigured()
        }

        setContent {
            val state by viewModel.uiState.collectAsState()
            val videoTrack by viewModel.remoteVideoTrack.collectAsState()
            var showLog by remember { mutableStateOf(false) }

            Ts6Theme(darkTheme = state.darkMode) {
                when {
                    showLog -> DiagLogScreen(onBack = { showLog = false })
                    !state.connected -> ConnectScreen(
                        state = state,
                        onHostChange = viewModel::updateHost,
                        onPortChange = viewModel::updatePort,
                        onNicknameChange = viewModel::updateNickname,
                        onPasswordChange = viewModel::updatePassword,
                        onConnect = viewModel::connect,
                        onDisconnect = viewModel::disconnect,
                        onSaveFavorite = viewModel::saveCurrentAsFavorite,
                        onConnectFavorite = viewModel::connectFavorite,
                        onRemoveFavorite = viewModel::removeFavorite,
                        onToggleDarkMode = viewModel::toggleDarkMode,
                        onOpenLog = { showLog = true },
                    )
                    else -> ServerScreen(
                        state = state,
                        videoTrack = videoTrack,
                        eglBase = viewModel.webRtcEngine.eglBase,
                        onChannelClick = viewModel::onChannelClick,
                        onJoinLockedChannel = viewModel::joinLockedChannel,
                        onDismissPasswordPrompt = viewModel::dismissPasswordPrompt,
                        onRefreshStreams = viewModel::refreshStreams,
                        onWatchStream = viewModel::watchStream,
                        onStopWatching = viewModel::stopWatching,
                        onToggleFullscreen = viewModel::toggleFullscreen,
                        onToggleMic = viewModel::toggleMic,
                        onToggleOutputMuted = viewModel::toggleOutputMuted,
                        onCycleAudioRoute = viewModel::cycleAudioRoute,
                        onSetVadEnabled = viewModel::setVadEnabled,
                        onSetVadThresholdDb = viewModel::setVadThresholdDb,
                        onSetHumanVoiceFilter = viewModel::setHumanVoiceFilter,
                        onSetMicGain = viewModel::setMicGain,
                        onRefreshInputDevice = viewModel::refreshInputDeviceName,
                        onUpdateTurnConfig = viewModel::updateTurnConfig,
                        onToggleDarkMode = viewModel::toggleDarkMode,
                        onSendChat = viewModel::sendChat,
                        onOpenLog = { showLog = true },
                        onDisconnect = viewModel::disconnect,
                    )
                }
            }
        }
    }
}

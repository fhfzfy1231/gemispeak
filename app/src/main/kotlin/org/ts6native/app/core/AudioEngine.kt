package org.ts6native.app.core

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import com.github.manevolent.ts3j.audio.Microphone
import com.github.manevolent.ts3j.enums.CodecType
import com.github.manevolent.ts3j.protocol.packet.PacketBody0Voice
import org.concentus.OpusApplication
import org.concentus.OpusDecoder
import org.concentus.OpusEncoder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/** 语音输出路由。 */
enum class AudioRoute(val label: String) {
    EARPIECE("听筒"),
    SPEAKER("扬声器"),
    BLUETOOTH("蓝牙耳机"),
    WIRED("有线耳机"),
}

/**
 * 双向 Opus 语音引擎（48 kHz 单声道，20 ms 帧，Concentus 纯 Java 编解码）。
 * 新增 TeamSpeak 风格：
 * - 实时 dBFS 音量电平计算（-60 dB .. 0 dB）
 * - 双门限迟滞 + 350 ms 释放保持的音量阈值（VAD）
 * - 简易过零率（ZCR）人声滤波，减少空调嗡嗡声/键盘敲击误触发
 */
class AudioEngine(
    private val context: Context,
    private val onError: (String) -> Unit,
) {
    companion object {
        const val SAMPLE_RATE = 48000
        const val FRAME_SIZE = 960
        private const val MAX_OPUS_BYTES = 1024
        private const val MAX_QUEUE = 25
        private const val BT_INPUT_WAIT_MS = 1_500L
        private const val ROUTE_INPUT_WAIT_MS = 3_000L
        private const val VAD_HOLD_MS = 350L
        private const val VAD_HYSTERESIS_DB = 3.0f
        private const val TAG = "Audio"
    }

    private val running = AtomicBoolean(false)
    private val lifecycleLock = Any()
    private val decoderLock = Any()
    private var stopped = true

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null

    private var encoder: OpusEncoder? = null
    private var decoder: OpusDecoder? = null

    private val txQueue = ConcurrentLinkedQueue<ByteArray>()
    private val playQueue = ConcurrentLinkedQueue<ShortArray>()

    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null
    private var silenceFrame: ByteArray = ByteArray(0)

    @Volatile
    var muted: Boolean = false

    @Volatile
    var outputMuted: Boolean = false

    /** true = 语音激活检测（低于阈值不发送）；false = 持续开麦发送。 */
    @Volatile
    var vadEnabled: Boolean = true

    /** 人声检测阈值（dBFS，默认 -42 dB，范围 -55..-10）。 */
    @Volatile
    var vadThresholdDb: Float = -42f
        set(value) {
            field = value.coerceIn(-55f, -10f)
        }

    /** 简易人声频率带滤波（基于过零率过滤极低频震动或高频底噪）。 */
    @Volatile
    var humanVoiceFilter: Boolean = true

    @Volatile
    var micGain: Float = 1.0f
        set(value) {
            field = if (value.isFinite()) value.coerceIn(0.25f, 8.0f) else 1.0f
        }

    @Volatile
    var audioSource: Int = MediaRecorder.AudioSource.VOICE_COMMUNICATION

    @Volatile
    var aecEnabled: Boolean = true

    @Volatile
    var lastInputRms: Int = 0
        private set

    @Volatile
    var lastInputPeak: Int = 0
        private set

    @Volatile
    var lastInputDb: Float = -60f
        private set

    @Volatile
    var isSelfTalking: Boolean = false
        private set

    @Volatile
    private var vadHoldUntilMs: Long = 0L

    @Volatile
    var route: AudioRoute = AudioRoute.SPEAKER
        set(value) {
            val changed = field != value
            field = value
            applyRoute()
            if (changed && !stopped) restartCaptureForRoute(value)
        }

    private val audioManager: AudioManager
        get() = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    val microphone: Microphone = object : Microphone {
        override fun isReady(): Boolean = running.get()
        override fun getCodec(): CodecType = CodecType.OPUS_VOICE
        override fun provide(): ByteArray {
            if (!running.get() || muted) return silenceFrame
            return txQueue.poll() ?: silenceFrame
        }
    }

    fun start(): Boolean = synchronized(lifecycleLock) {
        if (running.get()) return true
        stopped = false
        return try {
            val enc = OpusEncoder(SAMPLE_RATE, 1, OpusApplication.OPUS_APPLICATION_VOIP).apply {
                bitrate = 28000
                complexity = 5
                useVBR = true
            }
            encoder = enc
            decoder = OpusDecoder(SAMPLE_RATE, 1)
            silenceFrame = encodeSilence(enc)

            applyRoute()
            if (!startRecord()) {
                stopLocked()
                return false
            }
            if (!startPlayback()) {
                stopLocked()
                return false
            }

            running.set(true)
            startCaptureLoop()
            startPlaybackLoop()
            true
        } catch (t: Throwable) {
            DiagLog.error(TAG, "音频启动失败", t)
            onError("音频启动失败：${t.message}")
            stopLocked()
            false
        }
    }

    fun restartCapture() = synchronized(lifecycleLock) {
        if (stopped) return
        running.set(false)
        val thread = captureThread
        captureThread = null
        thread?.interrupt()
        runCatching { thread?.join(800L) }
        releaseRecord()
        if (!startRecord()) {
            onError("麦克风重新初始化失败")
            return
        }
        running.set(true)
        startCaptureLoop()
    }

    fun onVoicePacket(packet: PacketBody0Voice) {
        if (!running.get() || outputMuted) return
        val data = packet.codecData ?: return
        if (data.isEmpty()) return
        val codec = packet.codecType
        if (codec != CodecType.OPUS_VOICE && codec != CodecType.OPUS_MUSIC) return

        try {
            synchronized(decoderLock) {
                val dec = decoder ?: return
                val pcm = ShortArray(FRAME_SIZE * 6)
                val samples = dec.decode(data, 0, data.size, pcm, 0, FRAME_SIZE, false)
                if (samples > 0) {
                    playQueue.add(pcm.copyOf(samples))
                    while (playQueue.size > MAX_QUEUE) playQueue.poll()
                }
            }
        } catch (_: Throwable) {
        }
    }

    fun updateMuted(value: Boolean) {
        muted = value
        if (value) {
            txQueue.clear()
            isSelfTalking = false
            lastInputDb = -60f
            vadHoldUntilMs = 0L
        }
    }

    fun updateOutputMuted(value: Boolean) {
        outputMuted = value
        if (value) {
            playQueue.clear()
            updateMuted(true)
        }
    }

    fun currentInputName(): String =
        runCatching { audioRecord?.routedDevice }.getOrNull()?.let { deviceName(it) } ?: "未知"

    fun availableRoutes(): List<AudioRoute> {
        val routes = LinkedHashSet<AudioRoute>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                audioManager.availableCommunicationDevices.forEach { device ->
                    routeOf(device)?.let { routes.add(it) }
                }
            }
        } else {
            routes.add(AudioRoute.EARPIECE)
            routes.add(AudioRoute.SPEAKER)
            @Suppress("DEPRECATION")
            if (runCatching { audioManager.isBluetoothScoAvailableOffCall }.getOrDefault(false)) {
                routes.add(AudioRoute.BLUETOOTH)
            }
        }
        if (routes.isEmpty()) {
            routes.add(AudioRoute.SPEAKER)
            routes.add(AudioRoute.EARPIECE)
        }
        return routes.toList()
    }

    fun stop() = synchronized(lifecycleLock) { stopLocked() }

    private fun stopLocked() {
        if (stopped) return
        stopped = true
        running.set(false)
        isSelfTalking = false
        lastInputDb = -60f

        val capture = captureThread
        val playback = playbackThread
        captureThread = null
        playbackThread = null

        capture?.interrupt()
        playback?.interrupt()
        runCatching { capture?.join(800L) }
        runCatching { playback?.join(800L) }

        releaseRecord()
        runCatching {
            audioTrack?.let {
                if (it.playState == AudioTrack.PLAYSTATE_PLAYING) it.stop()
                it.release()
            }
        }
        audioTrack = null

        txQueue.clear()
        playQueue.clear()
        encoder = null
        decoder = null

        runCatching {
            @Suppress("DEPRECATION")
            audioManager.mode = AudioManager.MODE_NORMAL
        }
    }

    private fun encodeSilence(enc: OpusEncoder): ByteArray {
        val pcm = ShortArray(FRAME_SIZE)
        val out = ByteArray(MAX_OPUS_BYTES)
        val len = enc.encode(pcm, 0, FRAME_SIZE, out, 0, out.size)
        return if (len > 0) out.copyOf(len) else ByteArray(0)
    }

    private fun startRecord(): Boolean {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            onError("设备不支持 48 kHz 单声道录音")
            return false
        }

        val bufSize = max(minBuf, FRAME_SIZE * 2 * 4)
        val record = openRecord(audioSource, bufSize)
        val usable = if (record != null && record.state == AudioRecord.STATE_INITIALIZED) {
            record
        } else {
            runCatching { record?.release() }
            if (audioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION) {
                onError("麦克风初始化失败（请确认已授予录音权限）")
                return false
            }
            val fallback = openRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, bufSize)
            if (fallback == null || fallback.state != AudioRecord.STATE_INITIALIZED) {
                runCatching { fallback?.release() }
                onError("麦克风初始化失败")
                return false
            }
            fallback
        }

        val preferred = awaitPreferredInput(
            route,
            if (route == AudioRoute.BLUETOOTH) BT_INPUT_WAIT_MS else 0L,
        )
        if (preferred != null) {
            val accepted = runCatching { usable.setPreferredDevice(preferred) }.getOrDefault(false)
            DiagLog.info(TAG, "指定麦克风输入：${deviceName(preferred)}（${if (accepted) "已接受" else "被拒绝"}）")
        }

        usable.startRecording()
        audioRecord = usable

        val actualInput = runCatching { usable.routedDevice }.getOrNull()
        DiagLog.info(TAG, "麦克风实际使用：${actualInput?.let { deviceName(it) } ?: "未知"}")

        val headsetMic = actualInput != null && actualInput.type != AudioDeviceInfo.TYPE_BUILTIN_MIC
        runCatching {
            if (aecEnabled && !headsetMic && AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(usable.audioSessionId)?.apply { enabled = true }
            }
            if (aecEnabled && !headsetMic && NoiseSuppressor.isAvailable()) {
                noiseSuppressor = NoiseSuppressor.create(usable.audioSessionId)?.apply { enabled = true }
            }
        }
        return true
    }

    private fun openRecord(source: Int, bufferBytes: Int): AudioRecord? = try {
        AudioRecord(
            source,
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            bufferBytes,
        )
    } catch (t: Throwable) {
        DiagLog.error(TAG, "打开音源 $source 失败", t)
        null
    }

    private fun startPlayback(): Boolean {
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            onError("设备不支持 48 kHz 播放")
            return false
        }
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(max(minBuf, FRAME_SIZE * 2 * 4))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            onError("扬声器初始化失败")
            return false
        }
        track.play()
        audioTrack = track
        return true
    }

    private fun startCaptureLoop() {
        captureThread = Thread({
            val pcm = ShortArray(FRAME_SIZE)
            val out = ByteArray(MAX_OPUS_BYTES)
            var filled = 0
            while (running.get()) {
                val read = try {
                    audioRecord?.read(pcm, filled, FRAME_SIZE - filled) ?: -1
                } catch (_: Throwable) {
                    -1
                }
                if (read < 0) {
                    try {
                        Thread.sleep(5)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                    continue
                }
                filled += read
                if (filled < FRAME_SIZE) continue
                filled = 0

                if (muted) {
                    lastInputRms = 0
                    lastInputPeak = 0
                    lastInputDb = -60f
                    isSelfTalking = false
                    vadHoldUntilMs = 0L
                    continue
                }

                val gain = micGain
                var peak = 0
                var sumSq = 0.0
                var zeroCrossings = 0
                var prevSign = 0
                for (i in 0 until FRAME_SIZE) {
                    var v = if (gain == 1.0f) pcm[i].toFloat() else pcm[i] * gain
                    if (v > 32767f) v = 32767f else if (v < -32768f) v = -32768f
                    val s = v.toInt().toShort()
                    pcm[i] = s
                    val mag = abs(s.toInt())
                    if (mag > peak) peak = mag
                    sumSq += s.toDouble() * s.toDouble()

                    val sign = if (s >= 0) 1 else -1
                    if (i > 0 && sign != prevSign) zeroCrossings++
                    prevSign = sign
                }
                val rms = sqrt(sumSq / FRAME_SIZE).toInt()
                val db = if (rms <= 0) -60f else (20.0 * log10(rms / 32767.0)).toFloat().coerceIn(-60f, 0f)
                val zcr = zeroCrossings.toFloat() / FRAME_SIZE.toFloat()

                lastInputPeak = peak
                lastInputRms = rms
                lastInputDb = db

                val now = System.currentTimeMillis()
                val shouldTransmit = if (!vadEnabled) {
                    // 持续开麦模式：只要高于极低底噪就点亮说话圈，但始终发送
                    isSelfTalking = db > -52f
                    true
                } else {
                    val threshold = vadThresholdDb
                    val voiceLike = !humanVoiceFilter || (zcr in 0.015f..0.48f)
                    val openGate = db >= threshold && voiceLike
                    val keepGate = isSelfTalking && db >= (threshold - VAD_HYSTERESIS_DB)
                    if (openGate || keepGate) {
                        vadHoldUntilMs = now + VAD_HOLD_MS
                        isSelfTalking = true
                        true
                    } else if (now < vadHoldUntilMs) {
                        isSelfTalking = true
                        true
                    } else {
                        isSelfTalking = false
                        false
                    }
                }

                if (!shouldTransmit) continue

                try {
                    val len = encoder?.encode(pcm, 0, FRAME_SIZE, out, 0, out.size) ?: 0
                    if (len > 0) {
                        txQueue.add(out.copyOf(len))
                        while (txQueue.size > MAX_QUEUE) txQueue.poll()
                    }
                } catch (_: Throwable) {
                }
            }
        }, "Ts6Capture").apply {
            isDaemon = true
            start()
        }
    }

    private fun startPlaybackLoop() {
        playbackThread = Thread({
            while (running.get()) {
                val frame = playQueue.poll()
                if (frame == null) {
                    try {
                        Thread.sleep(5)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                    continue
                }
                try {
                    audioTrack?.write(frame, 0, frame.size)
                } catch (_: Throwable) {
                }
            }
        }, "Ts6Playback").apply {
            isDaemon = true
            start()
        }
    }

    private fun releaseRecord() {
        runCatching { echoCanceler?.release() }
        runCatching { noiseSuppressor?.release() }
        echoCanceler = null
        noiseSuppressor = null
        runCatching {
            audioRecord?.let {
                if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) it.stop()
                it.release()
            }
        }
        audioRecord = null
    }

    private fun preferredInputFor(target: AudioRoute): AudioDeviceInfo? {
        val wanted: IntArray = when (target) {
            AudioRoute.BLUETOOTH -> intArrayOf(
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
            )
            AudioRoute.WIRED -> intArrayOf(
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_DEVICE,
            )
            AudioRoute.SPEAKER, AudioRoute.EARPIECE -> return null
        }
        return runCatching { audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).toList() }
            .getOrDefault(emptyList())
            .firstOrNull { it.type in wanted }
    }

    private fun awaitPreferredInput(target: AudioRoute, timeoutMs: Long): AudioDeviceInfo? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            preferredInputFor(target)?.let { return it }
            if (System.currentTimeMillis() >= deadline) return null
            runCatching { Thread.sleep(100L) }
        }
    }

    private fun restartCaptureForRoute(target: AudioRoute) {
        if (target != AudioRoute.BLUETOOTH && target != AudioRoute.WIRED) {
            restartCapture()
            return
        }
        Thread({
            val deadline = System.currentTimeMillis() + ROUTE_INPUT_WAIT_MS
            while (System.currentTimeMillis() < deadline && !stopped) {
                if (preferredInputFor(target) != null) break
                runCatching { Thread.sleep(100L) }
            }
            if (!stopped) restartCapture()
        }, "Ts6RouteSwitch").apply {
            isDaemon = true
            start()
        }
    }

    private fun applyRoute() {
        runCatching {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val target = audioManager.availableCommunicationDevices.firstOrNull { routeOf(it) == route }
                if (target != null) {
                    val ok = audioManager.setCommunicationDevice(target)
                    DiagLog.info(TAG, "输出切换为 ${route.label}（${if (ok) "成功" else "被拒绝"}）")
                }
            } else {
                @Suppress("DEPRECATION")
                if (route == AudioRoute.BLUETOOTH) {
                    audioManager.isSpeakerphoneOn = false
                    audioManager.startBluetoothSco()
                    audioManager.isBluetoothScoOn = true
                } else {
                    runCatching { audioManager.stopBluetoothSco() }
                    audioManager.isBluetoothScoOn = false
                    audioManager.isSpeakerphoneOn = (route == AudioRoute.SPEAKER)
                }
            }
        }.onFailure { DiagLog.error(TAG, "切换输出失败", it) }
    }

    private fun routeOf(device: AudioDeviceInfo): AudioRoute? = when (device.type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> AudioRoute.SPEAKER
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> AudioRoute.EARPIECE
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET -> AudioRoute.BLUETOOTH
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_USB_HEADSET,
        -> AudioRoute.WIRED
        else -> null
    }

    private fun deviceName(device: AudioDeviceInfo): String = when (device.type) {
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "手机内置麦克风"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "蓝牙耳机麦克风（SCO）"
        AudioDeviceInfo.TYPE_BLE_HEADSET -> "蓝牙耳机麦克风（LE）"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳机麦克风"
        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "USB 麦克风"
        else -> "输入设备 type=${device.type}"
    }
}

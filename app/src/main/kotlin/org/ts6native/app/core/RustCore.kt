package org.ts6native.app.core

/**
 * Kotlin ↔ Rust JNI 桥接层（调用 `libts6_core.so`）。
 */
object RustCore {
    val isLoaded: Boolean = try {
        System.loadLibrary("ts6_core")
        true
    } catch (e: UnsatisfiedLinkError) {
        DiagLog.error("RustCore", "无法加载 libts6_core.so", e)
        false
    }

    fun version(): String = if (isLoaded) nativeVersion() else "libts6_core.so 未加载"

    fun lowercaseCandidate(candidate: String): String =
        if (isLoaded) nativeLowercaseCandidate(candidate) else candidate

    fun syncSessionVersion(answerSdp: String, offerSdp: String): String =
        if (isLoaded) nativeSyncSessionVersion(answerSdp, offerSdp) else answerSdp

    fun isPausedOffer(sdp: String): Boolean =
        if (isLoaded) nativeIsPausedOffer(sdp) else false

    fun hasAudioSection(sdp: String): Boolean =
        if (isLoaded) nativeHasAudioSection(sdp) else false

    fun buildJoinCommand(
        streamId: String,
        streamerId: Int,
        message: String = "",
        isRemove: Boolean = false,
        returnCode: String = "rc-1",
    ): String = if (isLoaded) {
        nativeBuildJoinCommand(streamId, streamerId, message, isRemove, returnCode)
    } else {
        ""
    }

    private external fun nativeVersion(): String
    private external fun nativeLowercaseCandidate(candidate: String): String
    private external fun nativeSyncSessionVersion(answerSdp: String, offerSdp: String): String
    private external fun nativeIsPausedOffer(sdp: String): Boolean
    private external fun nativeHasAudioSection(sdp: String): Boolean
    private external fun nativeBuildJoinCommand(
        streamId: String,
        streamerId: Int,
        message: String,
        isRemove: Boolean,
        returnCode: String,
    ): String
}

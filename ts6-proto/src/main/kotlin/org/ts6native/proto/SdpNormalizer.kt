package org.ts6native.proto

/**
 * TeamSpeak 6 WebRTC SDP / ICE 兼容性规范化工具（净室实现）。
 *
 * 主要解决桌面版 TeamSpeak 6 客户端与移动端 WebRTC（Chromium / libwebrtc）之间的互通差异：
 * 1. TS6 要求 Answer 的 `o=` 会话版本号与 Offer 一致，否则会静默丢弃；
 * 2. ICE candidate 行中的协议字段需小写（`udp` / `tcp`）；
 * 3. Offer 中若包含 `m=` 未列出的游离 payload 行，TS6 会拒收；
 * 4. 移动端 `urn:3gpp:video-orientation` 可能导致桌面端画面旋转异常，建议移除后在发送前自行旋转；
 * 5. TS6 桌面端偏好 H.264 Constrained High（`640cXX`），若移动端解码器未显式列出需做映射还原；
 * 6. 推流时若只有视频没有 `m=audio`，TS6 客户端不会回复 Answer；
 * 7. 暂停推流时 Offer 的所有媒体段均标记为 `a=inactive`。
 */
object SdpNormalizer {
    private val ORIGIN_VERSION_REGEX = Regex("""^o=\S+ \S+ (\d+) """, RegexOption.MULTILINE)
    private val CANDIDATE_PROTO_REGEX = Regex("""^(candidate:\S+ \d+ )(UDP|TCP)( )""")
    private val MEDIA_LINE_REGEX = Regex("""^m=\S+ \d+ \S+ (.*)$""")
    private val PAYLOAD_ATTR_REGEX = Regex("""^a=(?:rtcp-fb|fmtp|rtpmap):(\d+) """)
    private val H264_RTPMAP_REGEX = Regex("""^a=rtpmap:(\d+) H264/""", setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE))
    private val H264_FMTP_PROFILE_REGEX = Regex(
        """^(a=fmtp:(\d+) [^\r\n]*profile-level-id=)([0-9a-f]{4})([0-9a-f]{2})""",
        setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE),
    )

    data class ProfileMapping(
        val sdp: String,
        val originalProfiles: Map<String, String>,
    )

    /** 将 ICE candidate 协议名转为小写（UDP -> udp，TCP -> tcp）。 */
    fun lowercaseCandidateProtocol(candidate: String): String =
        CANDIDATE_PROTO_REGEX.replace(candidate) { m ->
            m.groupValues[1] + m.groupValues[2].lowercase() + m.groupValues[3]
        }

    /** 将 Answer 的 `o=` session version 与 Offer 对齐。 */
    fun syncSessionVersion(answerSdp: String, offerSdp: String): String {
        val offerVersion = ORIGIN_VERSION_REGEX.find(offerSdp)?.groupValues?.get(1) ?: return answerSdp
        return Regex("""^(o=\S+ \S+ )\d+ """, RegexOption.MULTILINE)
            .replaceFirst(answerSdp, "$1$offerVersion ")
    }

    /** 校验 SDP 是否包含 `m=audio` 段（TS6 客户端对纯视频 Offer 不会发送 Answer）。 */
    fun hasAudioSection(sdp: String): Boolean =
        sdp.lineSequence().any { it.startsWith("m=audio ") }

    /** 检测 Offer 是否表示“暂停推流”（所有媒体段都包含 `a=inactive`）。 */
    fun isPausedOffer(sdp: String): Boolean {
        val sections = sdp.split(Regex("""\r?\n(?=m=)""")).drop(1)
        if (sections.isEmpty()) return false
        return sections.all { section ->
            section.lineSequence().any { it.trim() == "a=inactive" }
        }
    }

    /** 移除 `m=` 行未声明的游离 `rtpmap`/`fmtp`/`rtcp-fb` 行。 */
    fun stripStrayPayloadLines(sdp: String): String {
        val eol = if (sdp.contains("\r\n")) "\r\n" else "\n"
        var allowedPayloads: Set<String>? = null
        return sdp.split(Regex("\r?\n")).filter { line ->
            val mediaMatch = MEDIA_LINE_REGEX.find(line)
            if (mediaMatch != null) {
                allowedPayloads = mediaMatch.groupValues[1].trim().split(Regex("\\s+")).toSet()
                return@filter true
            }
            val pt = PAYLOAD_ATTR_REGEX.find(line)?.groupValues?.get(1)
            !(allowedPayloads != null && pt != null && pt !in allowedPayloads!!)
        }.joinToString(eol)
    }

    /** 移除 `urn:3gpp:video-orientation` 扩展，避免手机画面在桌面端横竖屏错位。 */
    fun stripVideoOrientationExt(sdp: String): String {
        val eol = if (sdp.contains("\r\n")) "\r\n" else "\n"
        return sdp.split(Regex("\r?\n"))
            .filterNot { it.startsWith("a=extmap:") && it.contains("urn:3gpp:video-orientation") }
            .joinToString(eol)
    }

    /**
     * 当接收端没有 VP8/VP9/AV1 可用解码器时，将 TS6 Offer 中的 H.264 `640cXX`
     * 临时映射为移动端通用 profile（例如 `42e0`），并在 Answer 中还原。
     */
    fun relabelIncomingH264Profile(
        sdp: String,
        targetProfilePrefix: String = "42e0",
        hasAlternativeCodec: Boolean = false,
    ): ProfileMapping {
        if (hasAlternativeCodec) return ProfileMapping(sdp, emptyMap())
        val original = LinkedHashMap<String, String>()
        val updated = H264_FMTP_PROFILE_REGEX.replace(sdp) { m ->
            val pt = m.groupValues[2]
            val prefix = m.groupValues[3].lowercase()
            val level = m.groupValues[4].lowercase()
            if (prefix == "640c") {
                original[pt] = "$prefix$level"
                "${m.groupValues[1]}${targetProfilePrefix.lowercase()}$level"
            } else {
                m.value
            }
        }
        return ProfileMapping(updated, original)
    }

    /** 将推流 Offer 中的 H.264 profile 标记为 TS6 偏好的 `640cXX`。 */
    fun relabelOutgoingH264ForTs6(sdp: String): ProfileMapping {
        val h264Pts = H264_RTPMAP_REGEX.findAll(sdp).map { it.groupValues[1] }.toSet()
        val original = LinkedHashMap<String, String>()
        val updated = H264_FMTP_PROFILE_REGEX.replace(sdp) { m ->
            val pt = m.groupValues[2]
            val prefix = m.groupValues[3].lowercase()
            val level = m.groupValues[4].lowercase()
            if (pt in h264Pts && prefix != "640c") {
                original[pt] = "$prefix$level"
                "${m.groupValues[1]}640c$level"
            } else {
                m.value
            }
        }
        return ProfileMapping(updated, original)
    }

    /** 根据映射表还原 Answer 中的原始 H.264 `profile-level-id`。 */
    fun restoreH264Profiles(sdp: String, originalProfiles: Map<String, String>): String {
        if (originalProfiles.isEmpty()) return sdp
        return H264_FMTP_PROFILE_REGEX.replace(sdp) { m ->
            val pt = m.groupValues[2]
            val orig = originalProfiles[pt]
            if (orig != null) "${m.groupValues[1]}$orig" else m.value
        }
    }

    /** 判断 SDP 中是否包含除 H.264 外的其他视频编码（VP8/VP9/AV1）。 */
    fun hasAlternativeVideoCodec(sdp: String, supportedCodecs: Collection<String>): Boolean =
        listOf("AV1", "VP9", "VP8").any { codec ->
            supportedCodecs.any { it.equals(codec, ignoreCase = true) } &&
                Regex("""^a=rtpmap:\d+ $codec/""", setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE))
                    .containsMatchIn(sdp)
        }
}

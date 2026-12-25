package org.ts6native.proto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SdpNormalizerTest {
    @Test
    fun lowercasesCandidateProtocol() {
        val udp = "candidate:1234 1 UDP 2122260223 192.168.1.10 54321 typ host"
        val tcp = "candidate:5678 1 TCP 1518280447 10.0.0.2 9 typ host tcptype active"
        assertEquals(
            "candidate:1234 1 udp 2122260223 192.168.1.10 54321 typ host",
            SdpNormalizer.lowercaseCandidateProtocol(udp),
        )
        assertEquals(
            "candidate:5678 1 tcp 1518280447 10.0.0.2 9 typ host tcptype active",
            SdpNormalizer.lowercaseCandidateProtocol(tcp),
        )
    }

    @Test
    fun syncsAnswerSessionVersionToOffer() {
        val offer = "v=0\r\no=- 100 42 IN IP4 127.0.0.1\r\ns=-\r\n"
        val answer = "v=0\r\no=- 999 2 IN IP4 127.0.0.1\r\ns=-\r\n"
        val synced = SdpNormalizer.syncSessionVersion(answer, offer)
        assertTrue(synced.contains("o=- 999 42 IN IP4 127.0.0.1"))
    }

    @Test
    fun detectsPausedOfferWhenAllSectionsInactive() {
        val paused = """
            v=0
            m=audio 9 UDP/TLS/RTP/SAVPF 111
            a=inactive
            m=video 9 UDP/TLS/RTP/SAVPF 96
            a=inactive
        """.trimIndent()
        val active = """
            v=0
            m=audio 9 UDP/TLS/RTP/SAVPF 111
            a=sendonly
            m=video 9 UDP/TLS/RTP/SAVPF 96
            a=inactive
        """.trimIndent()
        assertTrue(SdpNormalizer.isPausedOffer(paused))
        assertFalse(SdpNormalizer.isPausedOffer(active))
    }

    @Test
    fun stripsStrayPayloadLinesAndVideoOrientation() {
        val sdp = """
            v=0
            m=video 9 UDP/TLS/RTP/SAVPF 96
            a=extmap:4 urn:3gpp:video-orientation
            a=rtpmap:96 H264/90000
            a=rtpmap:97 VP8/90000
            a=fmtp:97 x-google-start-bitrate=300
        """.trimIndent()
        val cleaned = SdpNormalizer.stripVideoOrientationExt(SdpNormalizer.stripStrayPayloadLines(sdp))
        assertTrue(cleaned.contains("a=rtpmap:96 H264/90000"))
        assertFalse(cleaned.contains("a=rtpmap:97"))
        assertFalse(cleaned.contains("a=fmtp:97"))
        assertFalse(cleaned.contains("urn:3gpp:video-orientation"))
    }

    @Test
    fun relabelsAndRestoresH264Profile() {
        val offer = """
            v=0
            m=video 9 UDP/TLS/RTP/SAVPF 102
            a=rtpmap:102 H264/90000
            a=fmtp:102 level-asymmetry-allowed=1;packetization-mode=1;profile-level-id=640c1f
        """.trimIndent()
        val mapping = SdpNormalizer.relabelIncomingH264Profile(offer, targetProfilePrefix = "42e0")
        assertTrue(mapping.sdp.contains("profile-level-id=42e01f"))
        val restored = SdpNormalizer.restoreH264Profiles(mapping.sdp, mapping.originalProfiles)
        assertTrue(restored.contains("profile-level-id=640c1f"))
    }
}

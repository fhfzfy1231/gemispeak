package org.ts6native.proto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamSessionManagerTest {
    private class FakeTransport(
        override val serverCapabilities: ServerCapabilities = ServerCapabilities(setOf("STREAM_P2P")),
    ) : Ts6Transport {
        override val isConnected: Boolean = true
        override val myClientId: Int = 7
        val sent = mutableListOf<Ts6Command>()
        private var seq = 0

        override fun sendCommand(command: Ts6Command) {
            sent.add(command)
        }

        override fun nextReturnCode(): String = "rc-${++seq}"
        override fun resolveNickname(clientId: Int): String = "Peer$clientId"
    }

    @Test(expected = StreamsUnsupportedException::class)
    fun refusesWatchOnTs3Server() {
        val transport = FakeTransport(ServerCapabilities(emptySet()))
        val manager = StreamSessionManager(transport, object : StreamSessionManager.Listener {})
        manager.requestWatch(StreamInfo("s1", ownerClientId = 2))
    }

    @Test
    fun buffersIceUntilOfferArrives() {
        val transport = FakeTransport()
        val events = mutableListOf<String>()
        val manager = StreamSessionManager(
            transport,
            object : StreamSessionManager.Listener {
                override fun onOfferReceived(streamId: String, streamerId: Int, offerSdp: String, isRenegotiation: Boolean) {
                    events.add("offer:$streamId")
                }

                override fun onIceCandidateReceived(streamId: String, fromClientId: Int, candidate: IceCandidateData) {
                    events.add("ice:${candidate.candidate}")
                }
            },
        )

        val iceCmd = Ts6Command.build(
            Ts6StreamProtocol.NOTIFY_STREAM_SIGNALING,
            "id" to "stream-9",
            "clid" to 12,
            "json" to MiniJson.stringify(
                mapOf(
                    "cmd" to "iceCandidate",
                    "args" to mapOf("sdp" to "candidate:1 1 udp 100 1.2.3.4 4000 typ host", "mid" to "0", "mLine" to 0),
                ),
            ),
        )
        manager.handleNotification(iceCmd)
        assertTrue(events.isEmpty())

        val respondCmd = Ts6Command.build(
            Ts6StreamProtocol.NOTIFY_RESPOND_JOIN_REQUEST,
            "id" to "stream-9",
            "clid" to 12,
            "decision" to 1,
            "offer" to "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\n",
        )
        manager.handleNotification(respondCmd)
        assertEquals(2, events.size)
        assertEquals("offer:stream-9", events[0])
        assertTrue(events[1].startsWith("ice:candidate:1 1 udp"))
    }
}

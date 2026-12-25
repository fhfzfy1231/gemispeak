package org.ts6native.proto

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class Ts6StreamProtocolTest {
    @Test
    fun roundTripsCommandEscape() {
        val cmd = Ts6Command.build("setupstream", "name" to "My Screen | 1080p/60", "type" to 2)
        val encoded = cmd.encode()
        val decoded = Ts6Command.parse(encoded)
        assertEquals("setupstream", decoded.name)
        assertEquals("My Screen | 1080p/60", decoded.params["name"])
        assertEquals("2", decoded.params["type"])
    }

    @Test
    fun buildsAndParsesIceSignal() {
        val cmd = Ts6StreamProtocol.buildIceCandidateSignal(
            streamId = "s-1",
            targetClientId = 42,
            candidate = IceCandidateData("candidate:1 1 UDP 123 1.2.3.4 5555 typ host", "0", 0),
            returnCode = "rc1",
        )
        val decoded = Ts6Command.parse(cmd.encode())
        val signal = Ts6StreamProtocol.parseSignal(decoded)
        assertNotNull(signal)
        assertEquals("iceCandidate", signal!!.command)
        assertEquals("s-1", signal.streamId)
        assertEquals(42, signal.fromClientId)
        assertEquals("candidate:1 1 udp 123 1.2.3.4 5555 typ host", signal.candidate?.candidate)
    }

    @Test(expected = StreamPayloadTooLargeException::class)
    fun rejectsOversizedSignalingCommand() {
        val hugeSdp = "a".repeat(Ts6Command.MAX_COMMAND_BYTES + 100)
        Ts6StreamProtocol.buildAnswerSignal("s-1", 10, hugeSdp, "rc2")
    }
}

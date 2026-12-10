package io.github.topgun1111.niceprint

import org.junit.Assert.*
import org.junit.Test

class PcShareRelayTest {
    @Test fun relayRoundTripUsesPcSharePrinterIdAndPeer() {
        val relay = PcShareRelay("100.64.1.5", 8765, "wifi:192.168.1.25:631/ipp/print")
        assertEquals(relay, PcShareRelay.parse(relay.address))
        assertEquals("ipp://192.168.1.25:631/ipp/print", relay.printerUri.toString())
        assertEquals("/p/ipp", relay.transport.path)
        assertEquals("id=wifi:192.168.1.25:631/ipp/print", relay.transport.query)
        assertEquals(relay.address, IppClient.fromAddress(relay.address).connectionAddress)
    }
    @Test fun rejectsPublicRelayAndArbitraryPrinterIds() {
        assertTrue(runCatching { PcShareRelay("8.8.8.8", 8765, "wifi:192.168.1.25:631/ipp/print") }.isFailure)
        assertTrue(runCatching { PcShareRelay("192.168.1.2", 8765, "wifi:8.8.8.8:631/ipp/print") }.isFailure)
        assertTrue(runCatching { PcShareRelay("192.168.1.2", 8765, "http://192.168.1.25") }.isFailure)
    }
}

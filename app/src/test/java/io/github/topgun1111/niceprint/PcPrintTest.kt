package io.github.topgun1111.niceprint

import org.junit.Assert.*
import org.junit.Test

class PcPrintTest {
    @Test fun windowsReceivesTheFinalLayoutOnlyOnce() {
        val job = Job(emptyList(), Options(mode = Mode.BOOKLET, paper = Paper.LETTER), copies = 3)
        val fields = PcPrint.printOptions(job, "Brother & printer", "7", "job-1").toMap()
        assertEquals("Brother & printer", fields["printer"])
        assertEquals("7", fields["tray"])
        assertEquals("3", fields["copies"])
        assertEquals("noscale", fields["fit"])
        assertEquals("short", fields["duplex"])
        assertEquals("Letter", fields["paper"])
        assertEquals("job-1", fields["key"])
        assertFalse(fields.containsKey("booklet"))
        assertFalse(fields.containsKey("nup"))
    }

    @Test fun discoveryUsesOnlyTheConnectedLocalSubnet() {
        assertEquals("100.64.1.5", privateIpv4(" 100.64.1.5 "))
        assertNull(privateIpv4("255.255.255.255"))
        assertNull(privateIpv4("8.8.8.8"))
        assertNull(privateIpv4("192.168.1.1:8799"))
        assertTrue(PrinterLanSearch.neighbors("100.64.1.5", 24).isEmpty())
        assertEquals(listOf("192.168.1.6"), PrinterLanSearch.neighbors("192.168.1.5", 30))
        val found = PrinterLanSearch.neighbors("192.168.30.11", 16)
        assertEquals(253, found.size)
        assertTrue(found.all { it.startsWith("192.168.30.") && it != "192.168.30.11" })
    }
}

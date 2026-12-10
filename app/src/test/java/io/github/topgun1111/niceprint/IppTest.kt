package io.github.topgun1111.niceprint

import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress

class IppTest {
    @Test fun attributesAndNestedCollectionsRoundTrip() {
        val dimensions = IppValue.collection(IppAttribute("x-dimension", IppValue.number(21000)),
            IppAttribute("y-dimension", IppValue.number(29700)))
        val details = IppValue.collection(IppAttribute("media-size", dimensions),
            IppAttribute("media-source", IppValue.text(0x44, "tray-2")))
        val input = listOf(IppGroup(4, listOf(IppAttribute("media-col-database", details),
            IppAttribute("media-source-supported", listOf(IppValue.text(0x44, "tray-1"), IppValue.text(0x44, "tray-2"))))))
        val response = IppWire.decode(IppWire.encode(0, 42, input))
        assertEquals(42, response.requestId)
        val group = response.groups.single()
        assertEquals(listOf("tray-1", "tray-2"), group.get("media-source-supported").map(IppValue::text))
        val collection = group.get("media-col-database").single().members
        assertEquals("tray-2", collection.single { it.name == "media-source" }.values.single().text())
        assertEquals(29700, collection.first().values.single().members.last().values.single().number())
    }

    @Test fun cleartextOnlyAllowsLocalNumericEndpoint() {
        assertEquals("ipp://192.168.0.5:631/ipp/print", IppClient("ipp://192.168.0.5").endpoint.toString())
        assertThrows(IllegalArgumentException::class.java) { IppClient("ipp://example.com") }
        assertThrows(IllegalArgumentException::class.java) { IppClient("ipp://8.8.8.8") }
        assertThrows(IllegalArgumentException::class.java) { IppClient("ipps://user:password@example.com") }
        assertEquals("ipps://printer.example:631/ipp/print", IppClient("ipps://printer.example").endpoint.toString())
    }

    @Test fun readsCapabilitiesAndReturnsPrintJobId() {
        val server = com.sun.net.httpserver.HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val requests = mutableListOf<IppResponse>()
        server.createContext("/ipp/print") { exchange ->
            val request = IppWire.decode(exchange.requestBody.use { it.readBytes() })
            synchronized(requests) { requests.add(request) }
            fun keyword(key: String, value: String) = IppAttribute(key, IppValue.text(0x44, value))
            val group = when (request.status) {
                0x000b -> IppGroup(4, listOf(
                    IppAttribute("printer-name", IppValue.text(0x42, "Test Printer")),
                    keyword("document-format-supported", "application/pdf"),
                    keyword("media-source-supported", "tray-2"),
                    keyword("media-supported", Paper.A4.ippName),
                    keyword("job-creation-attributes-supported", "media-col")
                ))
                0x0002 -> IppGroup(2, listOf(IppAttribute("job-id", IppValue.number(23))))
                else -> error("Unexpected operation")
            }
            val bytes = IppWire.encode(0, request.requestId, listOf(group))
            exchange.responseHeaders.set("Content-Type", "application/ipp")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val file = java.io.File.createTempFile("fixture", ".pdf").apply { writeText("%PDF-fixture") }
        try {
            val client = IppClient("ipp://127.0.0.1:${server.address.port}")
            val profile = client.info()
            assertEquals("Test Printer", profile.name)
            assertEquals(listOf("tray-2"), profile.trays)
            assertEquals(23, client.print(file, Job(emptyList(), Options()), profile, "tray-2"))
            val sent = synchronized(requests) { requests.last().groups.single { it.tag == 2 } }
            assertEquals("tray-2", sent.get("media-col").single().members.single { it.name == "media-source" }.values.single().text())
        } finally {
            file.delete()
            server.stop(0)
        }
    }
}

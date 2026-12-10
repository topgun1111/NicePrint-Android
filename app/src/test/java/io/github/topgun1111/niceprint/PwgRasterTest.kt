package io.github.topgun1111.niceprint

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PwgRasterTest {
    @Test fun a4RasterHeaderUsesPhysicalMediaDimensions() {
        val mode = RasterMode(RasterResolution(300, 300), false, "flipped")
        val width = mode.width(Paper.A4)
        val height = mode.height(Paper.A4)
        assertEquals(2480, width)
        assertEquals(3508, height)
        val (cross, feed) = PwgRaster.orientation(mode.sheetBack, duplexBack = true, tumble = false)
        val header = PwgRaster.header(Paper.A4, mode, true, false, width, height, 2, cross, feed)
        assertEquals(1796, header.size)
        assertEquals("PwgRaster", header.copyOf(9).toString(Charsets.US_ASCII))
        val fields = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
        assertEquals(3 * width, fields.getInt(392))
        assertEquals(19, fields.getInt(400))
        assertEquals(1, fields.getInt(456))
        assertEquals(-1, fields.getInt(460))
        assertEquals(-1 to 1, PwgRaster.orientation("flipped", duplexBack = true, tumble = true))
    }

    @Test fun rasterLineKeepsBothRunsAndLiteralPixels() {
        val pixels = byteArrayOf(0, 0, 0, 7, 8, 9, 9, 10)
        val output = ByteArrayOutputStream()
        PwgRaster.writeLine(pixels, 1, 4, output)
        assertArrayEquals(byteArrayOf(3, 2, 0, -1, 7, 8, 1, 9, 0, 10), output.toByteArray())
    }
}

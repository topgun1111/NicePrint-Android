package io.github.topgun1111.niceprint

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

internal data class RasterResolution(val x: Int, val y: Int)
internal data class RasterMode(val resolution: RasterResolution, val gray: Boolean, val sheetBack: String) {
    fun width(paper: Paper) = (paper.ippDimensions.first.toLong() * resolution.x / 2540.0).roundToInt()
    fun height(paper: Paper) = (paper.ippDimensions.second.toLong() * resolution.y / 2540.0).roundToInt()
}

internal object PwgRaster {
    fun write(job: Job, mode: RasterMode, output: OutputStream, plan: (Int) -> Side) {
        val paper = job.options.paper
        val width = mode.width(paper)
        val height = mode.height(paper)
        require(width.toLong() * height <= 12_000_000) { "Printer raster resolution exceeds the device memory limit." }
        val duplex = job.options.usesDuplex
        val tumble = duplex && (job.options.shortEdge || job.options.mode == Mode.BOOKLET)
        output.write(byteArrayOf(0x52, 0x61, 0x53, 0x32))
        for (index in 0 until job.layout.sideCount) {
            val back = duplex && index % 2 != 0
            val (cross, feed) = orientation(mode.sheetBack, back, tumble)
            val side = plan(index)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bitmap)
                if (cross < 0 || feed < 0) {
                    canvas.translate(if (cross < 0) width.toFloat() else 0f, if (feed < 0) height.toFloat() else 0f)
                    canvas.scale(cross.toFloat(), feed.toFloat())
                }
                canvas.scale(width.toFloat() / paper.width, height.toFloat() / paper.height)
                if (side.size.w > side.size.h) {
                    canvas.translate(paper.width.toFloat(), 0f)
                    canvas.rotate(90f)
                }
                val density = maxOf(mode.resolution.x, mode.resolution.y) / 72f
                drawSide(canvas, job, side, density, true)
                output.write(header(paper, mode, duplex, tumble, width, height, job.layout.sideCount, cross, feed))
                lines(bitmap, mode.gray, output)
            } finally {
                bitmap.recycle()
            }
        }
    }

    internal fun orientation(back: String, duplexBack: Boolean, tumble: Boolean): Pair<Int, Int> = when {
        !duplexBack -> 1 to 1
        back == "flipped" -> if (tumble) -1 to 1 else 1 to -1
        back == "manual-tumble" && tumble -> -1 to -1
        back == "rotated" && !tumble -> -1 to -1
        else -> 1 to 1
    }

    internal fun header(paper: Paper, mode: RasterMode, duplex: Boolean, tumble: Boolean, width: Int,
                        height: Int, pages: Int, cross: Int, feed: Int): ByteArray {
        val colors = if (mode.gray) 1 else 3
        return ByteBuffer.allocate(1796).order(ByteOrder.BIG_ENDIAN).apply {
            put("PwgRaster".toByteArray(Charsets.US_ASCII))
            putInt(272, if (duplex) 1 else 0)
            putInt(276, mode.resolution.x)
            putInt(280, mode.resolution.y)
            putInt(352, paper.width)
            putInt(356, paper.height)
            putInt(368, if (tumble) 1 else 0)
            putInt(372, width)
            putInt(376, height)
            putInt(384, 8)
            putInt(388, 8 * colors)
            putInt(392, width * colors)
            putInt(400, if (mode.gray) 18 else 19)
            putInt(420, colors)
            putInt(452, pages)
            putInt(456, cross)
            putInt(460, feed)
            putInt(480, 0x00ffffff)
            position(1732)
            put(paper.ippName.toByteArray(Charsets.US_ASCII))
        }.array()
    }

    private fun lines(bitmap: Bitmap, gray: Boolean, output: OutputStream) {
        val width = bitmap.width
        val components = if (gray) 1 else 3
        val pixels = IntArray(width)
        var previous = ByteArray(width * components)
        var current = ByteArray(width * components)
        var repeat = 0
        for (line in 0 until bitmap.height) {
            bitmap.getPixels(pixels, 0, width, 0, line, width, 1)
            for (x in pixels.indices) {
                val color = pixels[x]
                val red = Color.red(color)
                val green = Color.green(color)
                val blue = Color.blue(color)
                if (gray) current[x] = ((red * 54 + green * 183 + blue * 19 + 128) shr 8).toByte()
                else {
                    current[x * 3] = red.toByte()
                    current[x * 3 + 1] = green.toByte()
                    current[x * 3 + 2] = blue.toByte()
                }
            }
            if (repeat > 0 && repeat < 256 && previous.contentEquals(current)) {
                repeat++
            } else {
                if (repeat > 0) writeLine(previous, components, repeat, output)
                val reusable = previous
                previous = current
                current = reusable
                repeat = 1
            }
        }
        if (repeat > 0) writeLine(previous, components, repeat, output)
    }

    internal fun writeLine(row: ByteArray, components: Int, repeat: Int, output: OutputStream) {
        output.write(repeat - 1)
        fun same(first: Int, second: Int): Boolean {
            for (offset in 0 until components) if (row[first + offset] != row[second + offset]) return false
            return true
        }
        var start = 0
        while (start < row.size) {
            var count = 1
            if (start + components < row.size && same(start, start + components)) {
                while (count < 128 && start + count * components < row.size &&
                    same(start, start + count * components)) count++
                output.write(count - 1)
                output.write(row, start, components)
            } else {
                while (count < 128 && start + count * components < row.size) {
                    val next = start + count * components
                    if (next + components < row.size && same(next, next + components)) break
                    count++
                }
                output.write(if (count == 1) 0 else 257 - count)
                output.write(row, start, count * components)
            }
            start += count * components
        }
    }
}

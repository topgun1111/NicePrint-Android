package io.github.topgun1111.niceprint

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.math.roundToInt

internal object Snapshots {
    private val extensions = setOf(".pdf", ".png", ".jpg", ".jpeg", ".bmp", ".webp")
    private val paperKinds = mapOf(Paper.A4 to 9, Paper.LETTER to 1, Paper.A3 to 8, Paper.LEGAL to 5)

    fun save(job: Job, folder: File, firstSide: Side = job.layout.plan(0),
             printer: String? = null, tray: String? = null,
             plan: (Int) -> Side = { job.layout.plan(it) }): File {
        folder.mkdirs()
        val files = job.pages.map(Page::file).distinct()
        val suffixes = files.map { if (it.extension == "webp") ".png" else "." + it.extension }
        require(suffixes.all { it in extensions }) { "Invalid snapshot file type" }
        val settings = job.options
        fun grid(grid: Grid) = JSONObject().put("Columns", grid.columns).put("Rows", grid.rows)
        val layout = JSONObject().put("Mode", settings.mode.ordinal).put("Orientation", settings.orientation.ordinal)
            .put("Duplex", settings.duplex).put("Gutter", 0).put("Binding", 0)
            .put("Borders", settings.borders).put("Enlarge", settings.enlarge)
            .put("Grayscale", settings.grayscale).put("Lighten", settings.lighten).put("PageTags", settings.tags)
            .put("FrontGrid", grid(settings.front)).put("BackGrid", grid(settings.back))
        val paper = settings.paper
        val media = paper.ippDimensions
        val sheet = JSONObject().put("Name", paper.name).put("RawKind", paperKinds.getValue(paper))
            .put("Width", (media.first / 25.4).roundToInt()).put("Height", (media.second / 25.4).roundToInt())
        val desktopSettings = JSONObject().put("Layout", layout).put("Copies", job.copies)
            .put("Sides", if (!settings.usesDuplex) 0 else if (settings.shortEdge) 2 else 1)
            .put("Paper", sheet).put("Printer", printer ?: JSONObject.NULL)
            .put("Tray", tray?.let { JSONObject().put("Name", it).put("RawKind", 0) } ?: JSONObject.NULL)
        val pages = JSONArray()
        job.pages.forEach { page ->
            val item = JSONObject().put("Asset", files.indexOf(page.file)).put("JobName", page.name)
                .put("SourceIndex", page.number).put("Note", page.note).put("QuarterTurns", page.turns)
            if (page.rotationLocked) item.put("RotationLocked", true)
            page.placement?.let {
                item.put("Placement", JSONObject().put("X", it.x).put("Y", it.y)
                    .put("Width", it.w).put("Height", it.h))
            }
            page.fillRestore?.let { restore ->
                val state = JSONObject().put("Turns", restore.turns).put("RotationLocked", restore.rotationLocked)
                restore.placement?.let {
                    state.put("Placement", JSONObject().put("X", it.x).put("Y", it.y)
                        .put("Width", it.w).put("Height", it.h))
                }
                item.put("NicePrintFillRestore", state)
            }
            pages.put(item)
        }
        val manifest = JSONObject().put("Version", 1).put("Settings", desktopSettings)
            .put("Extensions", JSONArray(suffixes)).put("Pages", pages)
        // Preserve the actual printer-specific slot geometry for exact historical previews.
        // Optional fields are ignored by the existing desktop snapshot reader.
        val savedSides = JSONArray()
        for (sideIndex in 0 until job.layout.sideCount) {
            val side = if (sideIndex == 0) firstSide else plan(sideIndex)
            val slots = JSONArray()
            side.slots.forEach { slot ->
                slots.put(JSONArray(listOf(slot.index, slot.box.x, slot.box.y, slot.box.w, slot.box.h, slot.autoTurn)))
            }
            savedSides.put(JSONObject().put("W", side.size.w).put("H", side.size.h)
                .put("Columns", side.grid.columns).put("Rows", side.grid.rows).put("Slots", slots))
        }
        manifest.put("NicePrintSides", savedSides)
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", java.util.Locale.ROOT).format(java.util.Date())
        val final = File(folder, "Print-" + stamp + "-" + UUID.randomUUID().toString().take(8) + ".niceprint")
        val temporary = File(folder, final.name + ".tmp")
        try {
            val preview = previewBitmap(job, firstSide, 1800)
            try {
                ZipOutputStream(temporary.outputStream().buffered()).use { zip ->
                    val cover = Bitmap.createScaledBitmap(preview, 224, (224f * preview.height / preview.width).toInt().coerceAtLeast(1), true)
                    val bytes = try { bmp(cover) } finally { if (cover !== preview) cover.recycle() }
                    val thumbnail = ZipEntry("thumbnail.bmp").apply {
                        method = ZipEntry.STORED
                        size = bytes.size.toLong()
                        compressedSize = size
                        crc = CRC32().apply { update(bytes) }.value
                    }
                    zip.putNextEntry(thumbnail)
                    zip.write(bytes)
                    zip.closeEntry()
                    zip.putNextEntry(ZipEntry("preview.jpg"))
                    check(preview.compress(Bitmap.CompressFormat.JPEG, 94, zip))
                    zip.closeEntry()
                zip.putNextEntry(ZipEntry("job.json"))
                zip.write(manifest.toString().toByteArray())
                zip.closeEntry()
                files.forEachIndexed { index, file ->
                    zip.putNextEntry(ZipEntry("source-" + index + suffixes[index]))
                    if (file.extension == "webp") {
                        val image = checkNotNull(BitmapFactory.decodeFile(file.path)) { "Could not read the snapshot image." }
                        try { check(image.compress(Bitmap.CompressFormat.PNG, 100, zip)) }
                        finally { image.recycle() }
                    } else {
                        file.inputStream().use { it.copyTo(zip) }
                    }
                    zip.closeEntry()
                }
                }
            } finally { preview.recycle() }
            check(temporary.renameTo(final)) { "Could not finish saving snapshot" }
            return final
        } finally {
            temporary.delete()
        }
    }

    fun load(file: File, workspace: File): Job {
        val target = File(workspace, UUID.randomUUID().toString()).apply { mkdirs() }
        try {
            return ZipFile(file).use { zip ->
                val data = manifest(zip)
                require(data.getInt("Version") == 1) { "Unsupported snapshot version" }
                val suffixes = data.getJSONArray("Extensions")
                require(suffixes.length() in 1..1000) { "Invalid snapshot source count" }
                var remaining = 512L * 1024 * 1024
                val sources = (0 until suffixes.length()).map { index ->
                    val suffix = suffixes.getString(index)
                    require(suffix in extensions) { "Unsupported snapshot source type" }
                    val relative = "source-" + index + suffix
                    val entry = checkNotNull(zip.getEntry(relative)) { "Snapshot source is missing" }
                    require(entry.size in 1..remaining) { "Snapshot sources exceed the import limit" }
                    remaining -= entry.size
                    val asset = File(target, relative)
                    zip.getInputStream(entry).use { copyBounded(it, asset, entry.size) }
                    openPages(asset, relative)
                }
                val storedPages = data.getJSONArray("Pages")
                require(storedPages.length() in 1..20_000) { "Invalid snapshot page count" }
                val pages = (0 until storedPages.length()).map { index ->
                    val entry = storedPages.getJSONObject(index)
                    val current = sources[entry.getInt("Asset")][entry.getInt("SourceIndex")]
                    fun readPlacement(parent: JSONObject): Box? = parent.optJSONObject("Placement")?.let {
                        val box = Box(it.getDouble("X").toFloat(), it.getDouble("Y").toFloat(),
                            it.getDouble("Width").toFloat(), it.getDouble("Height").toFloat())
                        require(box.x >= 0 && box.y >= 0 && box.w > 0 && box.h > 0 &&
                            box.x + box.w <= 1.001f && box.y + box.h <= 1.001f) { "Invalid snapshot placement" }
                        box
                    }
                    val placement = readPlacement(entry)
                    val restore = entry.optJSONObject("NicePrintFillRestore")?.let { saved ->
                        val oldTurns = saved.getInt("Turns")
                        require(oldTurns in 0..3)
                        FillRestore(readPlacement(saved), oldTurns, saved.optBoolean("RotationLocked"))
                    }
                    val turns = entry.getInt("QuarterTurns")
                    val note = entry.getString("Note")
                    require(turns in 0..3 && note.length <= 120)
                    current.copy(name = entry.getString("JobName"), note = note, turns = turns, placement = placement,
                        rotationLocked = entry.optBoolean("RotationLocked"), fillRestore = restore)
                }
                val saved = data.getJSONObject("Settings")
                val layout = saved.getJSONObject("Layout")
                fun grid(key: String, fallback: Grid) = layout.optJSONObject(key)?.let {
                    Grid(it.getInt("Columns"), it.getInt("Rows"))
                } ?: fallback
                val rawPaper = saved.optJSONObject("Paper")?.optInt("RawKind")
                val options = Options(
                    mode = Mode.entries[layout.getInt("Mode")],
                    orientation = Orientation.entries[layout.getInt("Orientation")],
                    paper = paperKinds.entries.firstOrNull { it.value == rawPaper }?.key ?: Paper.A4,
                    duplex = layout.getBoolean("Duplex"), shortEdge = saved.optInt("Sides") == 2,
                    front = grid("FrontGrid", Grid(2, 1)), back = grid("BackGrid", Grid(1, 1)),
                    borders = layout.optBoolean("Borders"), enlarge = layout.optBoolean("Enlarge", true),
                    grayscale = layout.optBoolean("Grayscale"), lighten = layout.optBoolean("Lighten"),
                    tags = layout.optBoolean("PageTags")
                )
                Job(pages, options, saved.optInt("Copies", 1).coerceIn(1, 99))
            }
        } catch (error: Exception) {
            target.deleteRecursively()
            throw error
        }
    }

    private fun manifest(zip: ZipFile): JSONObject {
        val entry = checkNotNull(zip.getEntry("job.json")) { "Snapshot manifest is missing" }
        require(entry.size in 1..8_000_000) { "Invalid snapshot manifest size" }
        return zip.getInputStream(entry).use { stream ->
            val bytes = ByteArray(entry.size.toInt())
            java.io.DataInputStream(stream).readFully(bytes)
            require(stream.read() == -1) { "Snapshot manifest exceeds its declared size" }
            JSONObject(bytes.toString(Charsets.UTF_8))
        }
    }

    data class Info(val sides: Int, val pages: Int, val printer: String?)

    fun info(file: File): Info = ZipFile(file).use { zip ->
        val data = manifest(zip)
        val count = data.getJSONArray("Pages").length()
        val settings = data.getJSONObject("Settings")
        val layout = settings.getJSONObject("Layout")
        fun grid(key: String, fallback: Grid) = layout.optJSONObject(key)?.let {
            Grid(it.getInt("Columns"), it.getInt("Rows"))
        } ?: fallback
        val options = Options(mode = Mode.entries[layout.getInt("Mode")],
            duplex = layout.optBoolean("Duplex"), front = grid("FrontGrid", Grid(2, 1)),
            back = grid("BackGrid", Grid(1, 1)))
        require(count in 1..20_000)
        val sideCount = Layout(List(count) { PageGeometry(Size(1, 1)) }, options).sideCount
        Info(sideCount, count, settings.optString("Printer").takeUnless { it.isBlank() || it == "null" })
    }

    private fun savedPlan(file: File, index: Int, job: Job): Side? = ZipFile(file).use { zip ->
        val stored = manifest(zip).optJSONArray("NicePrintSides")?.optJSONObject(index) ?: return@use null
        val size = Size(stored.getInt("W"), stored.getInt("H"))
        require(size.w in 1..2000 && size.h in 1..2000)
        val grid = Grid(stored.getInt("Columns"), stored.getInt("Rows"))
        val items = stored.getJSONArray("Slots")
        require(items.length() <= grid.capacity)
        val slots = (0 until items.length()).map { i ->
            val row = items.getJSONArray(i)
            val box = Box(row.getDouble(1).toFloat(), row.getDouble(2).toFloat(),
                row.getDouble(3).toFloat(), row.getDouble(4).toFloat())
            val page = row.getInt(0)
            val turn = row.getInt(5)
            require(page in -1 until job.pages.size && turn in 0..3 &&
                box.x >= 0 && box.y >= 0 && box.w > 0 && box.h > 0 &&
                box.x + box.w <= size.w + 1f && box.y + box.h <= size.h + 1f)
            Slot(page, box, turn)
        }
        Side(size, slots, grid)
    }

    // New snapshots embed an HD cover; older ones are re-rendered from their sources.
    // Other sides are rendered on demand rather than keeping duplicate page images.
    fun galleryPreview(file: File, cache: File, index: Int = 0, edge: Int = 1800): Bitmap {
        if (index == 0) {
            val embedded = runCatching {
                ZipFile(file).use { zip ->
                    val entry = zip.getEntry("preview.jpg") ?: return@use null
                    require(entry.size in 1..8_000_000)
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    zip.getInputStream(entry).use { BitmapFactory.decodeStream(it, null, bounds) }
                    require(bounds.outWidth in 1..2048 && bounds.outHeight in 1..2048)
                    var sample = 1
                    while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= edge) sample *= 2
                    zip.getInputStream(entry).use {
                        BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
                    }
                }
            }.getOrNull()
            if (embedded != null) return embedded
        }
        val root = java.nio.file.Files.createTempDirectory(cache.toPath(), "snapshot-gallery-").toFile()
        try {
            val job = load(file, root)
            require(index in 0 until job.layout.sideCount)
            return previewBitmap(job, savedPlan(file, index, job) ?: job.layout.plan(index), edge)
        } finally { root.deleteRecursively() }
    }

    private fun copyBounded(input: InputStream, file: File, expected: Long) {
        file.outputStream().buffered().use { output ->
            var size = 0L
            val buffer = ByteArray(65536)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                size += count
                require(size <= expected) { "Snapshot entry exceeds declared size" }
                output.write(buffer, 0, count)
            }
            require(size == expected) { "Snapshot entry is truncated" }
        }
    }

    fun thumbnail(file: File): Bitmap? = runCatching {
        ZipFile(file).use { zip ->
            val entry = zip.getEntry("thumbnail.bmp") ?: return@use null
            if (entry.size !in 1..2_000_000) return@use null
            zip.getInputStream(entry).use(BitmapFactory::decodeStream)
        }
    }.getOrNull()

    private fun bmp(bitmap: Bitmap): ByteArray {
        val width = bitmap.width
        val height = bitmap.height
        val stride = (width * 3 + 3) and 3.inv()
        val result = ByteBuffer.allocate(54 + stride * height).order(ByteOrder.LITTLE_ENDIAN)
        result.put('B'.code.toByte()).put('M'.code.toByte()).putInt(result.capacity()).putInt(0).putInt(54)
            .putInt(40).putInt(width).putInt(height).putShort(1).putShort(24).putInt(0)
            .putInt(stride * height).putInt(0).putInt(0).putInt(0).putInt(0)
        val pixels = IntArray(width)
        for (y in height - 1 downTo 0) {
            bitmap.getPixels(pixels, 0, width, 0, y, width, 1)
            pixels.forEach { result.put(it.toByte()).put((it shr 8).toByte()).put((it shr 16).toByte()) }
            repeat(stride - width * 3) { result.put(0.toByte()) }
        }
        return result.array()
    }
}

package io.github.topgun1111.niceprint

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.pdf.PdfDocument
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.OutputStream
import java.util.UUID
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

internal data class FillRestore(val placement: Box?, val turns: Int, val rotationLocked: Boolean)

internal data class Page(
    val file: File, val name: String, val number: Int, val size: Size, val pdf: Boolean,
    val turns: Int = 0, val note: String = "", val placement: Box? = null, val rotationLocked: Boolean = false,
    val fillRestore: FillRestore? = null
) {
    val geometry = PageGeometry(size, photo = !pdf, turns = turns, hasNote = note.isNotBlank(),
        placement = placement, rotationLocked = rotationLocked)

    val isFilled get() = placement == Box(0f, 0f, 1f, 1f)

    fun filledFrom(autoTurn: Int): Page = if (isFilled) this else copy(
        turns = Math.floorMod(turns + autoTurn, 4), placement = Box(0f, 0f, 1f, 1f),
        rotationLocked = true, fillRestore = FillRestore(placement, turns, rotationLocked))

    fun restoredFill(): Page {
        val previous = fillRestore
        return if (isFilled && previous != null) copy(placement = previous.placement,
            turns = previous.turns, rotationLocked = previous.rotationLocked, fillRestore = null)
        else if (isFilled) copy(placement = null, fillRestore = null)
        else this
    }

    // A manual turn is relative to what the user saw, including a previous automatic turn.
    fun rotatedFrom(autoTurn: Int, direction: Int): Page = copy(
        turns = Math.floorMod(turns + autoTurn + direction, 4), placement = null, rotationLocked = true, fillRestore = null)
}

internal data class Job(val pages: List<Page>, val options: Options, val copies: Int = 1) {
    val layout = Layout(pages.map { it.geometry }, options)
}

internal fun displayName(resolver: ContentResolver, uri: Uri): String =
    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    } ?: uri.lastPathSegment ?: "Document"

internal fun importPages(resolver: ContentResolver, uri: Uri, dir: File): List<Page> {
    val name = displayName(resolver, uri)
    val pending = File(dir, UUID.randomUUID().toString() + ".import")
    var portable: File? = null
    try {
        checkNotNull(resolver.openInputStream(uri)) { "Cannot open " + name }.use { source ->
            pending.outputStream().buffered().use { destination -> copyDocument(source, destination) }
        }
        val type = portableExtension(pending)
        val target = File(dir, pending.nameWithoutExtension + (type ?: ".png"))
        portable = target
        if (type != null) check(pending.renameTo(target)) { "Could not stage imported document." }
        else normalizeImage(pending, target)
        return openPages(target, name)
    } catch (error: Exception) {
        portable?.delete()
        throw error
    } finally {
        pending.delete()
    }
}

private fun portableExtension(file: File): String? {
    val header = ByteArray(8)
    val count = file.inputStream().use { it.read(header) }
    return when {
        count >= 5 && header.copyOf(5).contentEquals("%PDF-".toByteArray()) -> ".pdf"
        count == 8 && header.contentEquals(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)) -> ".png"
        count >= 3 && header[0] == (-1).toByte() && header[1] == (-40).toByte() && header[2] == (-1).toByte() -> ".jpg"
        count >= 2 && header[0] == 66.toByte() && header[1] == 77.toByte() -> ".bmp"
        else -> null
    }
}

private fun normalizeImage(source: File, destination: File) {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(source.path, bounds)
    require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Unsupported image or PDF." }
    var sample = 1
    val pixels = bounds.outWidth.toLong() * bounds.outHeight
    while (pixels / sample / sample > 16_000_000) sample *= 2
    val image = checkNotNull(BitmapFactory.decodeFile(source.path, BitmapFactory.Options().apply {
        inSampleSize = sample
    })) { "Could not decode the image." }
    try {
        destination.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    } finally {
        image.recycle()
    }
}

internal fun openPages(file: File, name: String): List<Page> {
    val pdf = file.inputStream().use {
        val header = ByteArray(5)
        it.read(header) == header.size && header.decodeToString() == "%PDF-"
    }
    if (pdf) return renderPdf(file) { renderer ->
        require(renderer.pageCount > 0) { "PDF is empty" }
        (0 until renderer.pageCount).map { index ->
            renderer.openPage(index).use { page ->
                Page(file, name, index, Size(page.width, page.height), true)
            }
        }
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Unsupported image or PDF" }
    // Images without print-size metadata are treated as 96 dpi, matching the desktop preview.
    return listOf(Page(file, name, 0, Size(max(1, (bounds.outWidth * .75f).roundToInt()),
        max(1, (bounds.outHeight * .75f).roundToInt())), false))
}

private fun <T> renderPdf(file: File, block: (PdfRenderer) -> T): T {
    val descriptor = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    val renderer = try {
        PdfRenderer(descriptor)
    } catch (error: Exception) {
        descriptor.close()
        throw error
    }
    return renderer.use(block)
}

internal fun imageFor(page: Page, width: Int, height: Int, printing: Boolean): Bitmap {
    val naturalWidth = if (page.turns % 2 == 0) width else height
    val naturalHeight = if (page.turns % 2 == 0) height else width
    return if (page.pdf) {
        renderPdf(page.file) { renderer ->
            renderer.openPage(page.number).use { source ->
                val image = Bitmap.createBitmap(naturalWidth, naturalHeight, Bitmap.Config.ARGB_8888)
                image.eraseColor(Color.WHITE)
                val scale = Matrix().apply {
                    setScale(naturalWidth.toFloat() / source.width, naturalHeight.toFloat() / source.height)
                }
                source.render(image, null, scale,
                    if (printing) PdfRenderer.Page.RENDER_MODE_FOR_PRINT else PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                image
            }
        }
    } else {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(page.file.path, bounds)
        var sample = 1
        while (bounds.outWidth / sample / 2 >= naturalWidth && bounds.outHeight / sample / 2 >= naturalHeight) sample *= 2
        checkNotNull(BitmapFactory.decodeFile(page.file.path, BitmapFactory.Options().apply { inSampleSize = sample })) {
            "Cannot decode " + page.name
        }
    }
}

internal fun drawSide(canvas: Canvas, job: Job, side: Side, density: Float, printing: Boolean,
                      cancelled: () -> Boolean = { false }) {
    canvas.drawColor(Color.WHITE)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    val options = job.options
    val effects = options.mode != Mode.BYPASS
    val colors = ColorMatrix()
    if (options.grayscale) colors.setSaturation(0f)
    if (options.lighten) colors.postConcat(ColorMatrix(floatArrayOf(
        .75f, 0f, 0f, 0f, 64f, 0f, .75f, 0f, 0f, 64f, 0f, 0f, .75f, 0f, 64f, 0f, 0f, 0f, 1f, 0f
    )))
    for ((index, slot, autoTurn) in side.slots) {
        if (cancelled()) throw android.os.OperationCanceledException()
        if (index < 0) continue
        val source = job.pages[index]
        val page = if (autoTurn == 0) source else source.copy(turns = (source.turns + autoTurn) % 4)
        val rect = page.geometry.content(slot, options)
        val bounds = slot.rect()
        canvas.save()
        canvas.clipRect(bounds)
        val image = imageFor(page, (rect.w * density).roundToInt().coerceIn(1, 3000),
            (rect.h * density).roundToInt().coerceIn(1, 3000), printing)
        try {
            canvas.save()
            val cx = rect.x + rect.w / 2
            val cy = rect.y + rect.h / 2
            canvas.rotate((page.turns * 90).toFloat(), cx, cy)
            val width = if (page.turns % 2 == 0) rect.w else rect.h
            val height = if (page.turns % 2 == 0) rect.h else rect.w
            paint.colorFilter = if (effects && (options.grayscale || options.lighten)) ColorMatrixColorFilter(colors) else null
            canvas.drawBitmap(image, null, RectF(cx - width / 2, cy - height / 2, cx + width / 2, cy + height / 2), paint)
            paint.colorFilter = null
            canvas.restore()
        } finally {
            image.recycle()
        }
        if (effects && options.borders) {
            paint.color = Color.DKGRAY
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = .65f
            canvas.drawRect(rect.rect(), paint)
            paint.style = Paint.Style.FILL
        }
        if (effects && (options.tags || page.note.isNotBlank())) {
            paint.color = Color.DKGRAY
            paint.textSize = 9f
            val label = listOfNotNull(if (options.tags) "${index + 1}" else null, page.note.ifBlank { null }).joinToString("  ")
            canvas.drawText(label, slot.x + 2, slot.y + slot.h - 3, paint)
        }
        canvas.restore()
    }
}

internal fun Box.rect() = RectF(x, y, x + w, y + h)

internal fun previewBitmap(job: Job, side: Side, maxEdge: Int = 1200): Bitmap {
    val scale = if (maxEdge == 1200) min(2f, 1200f / max(side.size.w, side.size.h))
        else maxEdge.coerceIn(240, 2048).toFloat() / max(side.size.w, side.size.h)
    val bitmap = Bitmap.createBitmap((side.size.w * scale).roundToInt(), (side.size.h * scale).roundToInt(), Bitmap.Config.ARGB_8888)
    try {
        val canvas = Canvas(bitmap)
        canvas.scale(scale, scale)
        drawSide(canvas, job, side, scale, false) { Thread.currentThread().isInterrupted }
        return bitmap
    } catch (error: Throwable) {
        bitmap.recycle()
        throw error
    }
}

internal fun writePdf(job: Job, output: OutputStream, sides: Sequence<Int>, plan: (Int) -> Side,
                      cancelled: () -> Boolean = { false }) {
    val document = PdfDocument()
    try {
        for ((outputPage, index) in sides.withIndex()) {
            if (cancelled()) throw android.os.OperationCanceledException()
            val side = plan(index)
            val page = document.startPage(PdfDocument.PageInfo.Builder(side.size.w, side.size.h, outputPage + 1).create())
            try {
                drawSide(page.canvas, job, side, 300f / 72, true, cancelled)
            } finally {
                document.finishPage(page)
            }
        }
        if (cancelled()) throw android.os.OperationCanceledException()
        document.writeTo(output)
    } finally {
        document.close()
    }
}

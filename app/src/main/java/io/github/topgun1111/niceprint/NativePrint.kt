package io.github.topgun1111.niceprint

import android.graphics.Bitmap
import android.graphics.Canvas
import java.io.File
import kotlin.math.roundToInt

internal fun wifiPrint(target: IppClient, profile: IppProfile, job: Job, tray: String?, directory: File,
                       plan: (Int) -> Side): List<Int> {
    val raster = if ("application/pdf" in profile.formats || profile.formats.isEmpty()) null else profile.raster(job.options)
    val format = when {
        "application/pdf" in profile.formats || profile.formats.isEmpty() -> "application/pdf"
        raster != null -> "image/pwg-raster"
        "image/jpeg" in profile.formats && !job.options.usesDuplex -> "image/jpeg"
        "image/jpeg" in profile.formats -> error("This printer's JPEG route is one-sided. Use PC Print for duplex.")
        else -> error("This printer does not offer a compatible format. Use PC Print for this printer.")
    }
    if (format == "image/jpeg") {
        val file = File.createTempFile("wifi-", ".jpg", directory)
        val submitted = mutableListOf<Int>()
        var transfers = 0
        try {
            repeat(job.copies) {
                for (side in 0 until job.layout.sideCount) {
                    val sheet = plan(side)
                    val dpi = 200f / 72
                    val bitmap = Bitmap.createBitmap((sheet.size.w * dpi).roundToInt(), (sheet.size.h * dpi).roundToInt(),
                        Bitmap.Config.ARGB_8888)
                    try {
                        val canvas = Canvas(bitmap)
                        canvas.scale(dpi, dpi)
                        drawSide(canvas, job, sheet, dpi, true)
                        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.JPEG, 94, it)) }
                    } finally { bitmap.recycle() }
                    target.print(file, job.copy(copies = 1), profile, tray, format)?.let(submitted::add)
                    transfers++
                }
            }
            return submitted
        } catch (error: Exception) {
            if (transfers == 0) throw error
            throw IllegalStateException("$transfers sides were submitted before printing stopped. Check the printer queue.", error)
        } finally { file.delete() }
    }
    val file = File.createTempFile("wifi-", if (raster == null) ".pdf" else ".pwg", directory)
    return try {
        file.outputStream().buffered().use { out ->
            if (raster == null) writePdf(job, out, (0 until job.layout.sideCount).asSequence(), plan)
            else PwgRaster.write(job, raster, out, plan)
        }
        listOfNotNull(target.print(file, job, profile, tray, format))
    } finally { file.delete() }
}

internal fun pcMargins(profile: PcPrinter?): Margins? = profile?.let {
    maxOf(18f, it.hardMargin).let { points -> Margins(points, points, points, points) }
}

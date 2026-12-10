package io.github.topgun1111.niceprint

import android.os.Bundle
import android.os.CancellationSignal
import android.os.OperationCanceledException
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import java.io.FileOutputStream
import java.util.concurrent.Executor
import kotlin.math.roundToInt

internal class Printer(private val job: Job, private val worker: Executor) : PrintDocumentAdapter() {
    private var settings: PrintAttributes? = null

    override fun onLayout(old: PrintAttributes?, new: PrintAttributes, signal: CancellationSignal,
                          callback: LayoutResultCallback, extras: Bundle?) {
        if (signal.isCanceled) {
            callback.onLayoutCancelled()
            return
        }
        settings = new
        val info = PrintDocumentInfo.Builder(OUTBOUND_DOCUMENT)
            .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
            .setPageCount(job.layout.sideCount).build()
        callback.onLayoutFinished(info, old != new)
    }

    override fun onWrite(pages: Array<out PageRange>, target: ParcelFileDescriptor, signal: CancellationSignal,
                         callback: WriteResultCallback) {
        val selected = pages.mapNotNull {
            val end = minOf(it.end, job.layout.sideCount - 1)
            if (it.start <= end) PageRange(it.start, end) else null
        }
        val attributes = settings
        worker.execute {
            try {
                ParcelFileDescriptor.AutoCloseOutputStream(target).use { output ->
                    require(selected.isNotEmpty()) { "No printable page was selected" }
                    writePdf(job, output, selected.asSequence().flatMap { (it.start..it.end).asSequence() },
                        { index -> plan(index, attributes) }, { signal.isCanceled })
                }
                if (signal.isCanceled) callback.onWriteCancelled()
                else callback.onWriteFinished(selected.toTypedArray())
            } catch (_: OperationCanceledException) {
                callback.onWriteCancelled()
            } catch (error: Exception) {
                if (signal.isCanceled) callback.onWriteCancelled() else callback.onWriteFailed(error.message)
            }
        }
    }

    fun plan(index: Int, attributes: PrintAttributes?): Side {
        val media = attributes?.mediaSize ?: return job.layout.plan(index)
        val size = Size((media.widthMils * .072f).roundToInt(), (media.heightMils * .072f).roundToInt())
        val margins = attributes.minMargins?.let {
            Margins(it.leftMils * .072f, it.topMils * .072f, it.rightMils * .072f, it.bottomMils * .072f)
        } ?: Margins(18f, 18f, 18f, 18f)
        return job.layout.plan(index, margins = margins, forcedLandscape = !media.isPortrait, fixedSize = size)
    }
}

internal fun printDefaults(job: Job): PrintAttributes {
    val base = when (job.options.paper) {
        Paper.A4 -> PrintAttributes.MediaSize.ISO_A4
        Paper.A3 -> PrintAttributes.MediaSize.ISO_A3
        Paper.LETTER -> PrintAttributes.MediaSize.NA_LETTER
        Paper.LEGAL -> PrintAttributes.MediaSize.NA_LEGAL
    }
    val size = job.layout.plan(0).size
    val media = if (size.w > size.h) base.asLandscape() else base.asPortrait()
    val duplex = when {
        !job.options.usesDuplex -> PrintAttributes.DUPLEX_MODE_NONE
        job.options.shortEdge || job.options.mode == Mode.BOOKLET -> PrintAttributes.DUPLEX_MODE_SHORT_EDGE
        else -> PrintAttributes.DUPLEX_MODE_LONG_EDGE
    }
    return PrintAttributes.Builder().setMediaSize(media).setDuplexMode(duplex).build()
}

internal fun observedPrintJob(job: Job, attributes: PrintAttributes?, copies: Int): Job {
    val media = attributes?.mediaSize ?: return job.copy(copies = copies)
    val portrait = media.asPortrait()
    val paper = when (portrait.id) {
        PrintAttributes.MediaSize.ISO_A4.id -> Paper.A4
        PrintAttributes.MediaSize.ISO_A3.id -> Paper.A3
        PrintAttributes.MediaSize.NA_LETTER.id -> Paper.LETTER
        PrintAttributes.MediaSize.NA_LEGAL.id -> Paper.LEGAL
        else -> Paper.entries.firstOrNull {
            val size = it.ippDimensions
            kotlin.math.abs(size.first / 2.54 - portrait.widthMils) <= 3 &&
                kotlin.math.abs(size.second / 2.54 - portrait.heightMils) <= 3
        } ?: job.options.paper
    }
    val mode = attributes.duplexMode
    return job.copy(options = job.options.copy(
        paper = paper,
        orientation = if (media.isPortrait) Orientation.PORTRAIT else Orientation.LANDSCAPE,
        duplex = if (mode == 0) job.options.duplex else mode != PrintAttributes.DUPLEX_MODE_NONE,
        shortEdge = if (mode == 0) job.options.shortEdge else mode == PrintAttributes.DUPLEX_MODE_SHORT_EDGE
    ), copies = copies)
}

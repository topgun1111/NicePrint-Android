package io.github.topgun1111.niceprint

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.print.PrintAttributes
import android.print.PrinterCapabilitiesInfo
import android.print.PrinterId
import android.print.PrinterInfo
import android.printservice.PrintJob
import android.printservice.PrintService
import android.printservice.PrinterDiscoverySession
import android.util.AtomicFile
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

internal const val CAPTURE_ACTION = "io.github.topgun1111.niceprint.CAPTURE_READY"
internal const val OUTBOUND_DOCUMENT = "NicePrint-Output.pdf"

internal data class Capture(val pdf: File, val marker: File, val title: String)
internal class CaptureInbox(context: Context) {
    private val directory = File(context.filesDir, "workspace/capture").apply { mkdirs() }

    fun pending(): List<Capture> = directory.listFiles { file -> file.extension == "pending" }.orEmpty()
        .sortedWith(compareBy<File> { it.lastModified() }.thenBy { it.name })
        .mapNotNull { marker ->
            val pdf = File(directory, marker.nameWithoutExtension + ".pdf")
            if (!pdf.isFile) null
            else Capture(pdf, marker, runCatching { marker.readText().take(160) }.getOrDefault("Captured print"))
        }

    fun acknowledge(capture: Capture) = synchronized(lock) {
        val done = File(directory, capture.marker.nameWithoutExtension + ".done")
        if (capture.marker.exists()) {
            atomicWrite(done) { }
            if (capture.marker.delete()) capture.pdf.delete()
        }
    }

    fun stage(id: String, title: String, source: InputStream, cancelled: () -> Boolean): Capture = synchronized(lock) {
        val key = MessageDigest.getInstance("SHA-256").digest(id.toByteArray()).joinToString("") { "%02x".format(it) }
        val pdf = File(directory, "$key.pdf")
        val marker = File(directory, "$key.pending")
        if (File(directory, "$key.done").isFile) {
            marker.delete()
            pdf.delete()
            return@synchronized Capture(pdf, marker, title)
        }
        if (!pdf.isFile) {
            val header = ByteArray(5)
            java.io.DataInputStream(source).readFully(header)
            require(header.contentEquals("%PDF-".toByteArray())) { "The captured job is not a PDF" }
            atomicWrite(pdf) {
                it.write(header)
                copyDocument(source, it, cancelled)
                check(!cancelled()) { "Print capture cancelled" }
            }
        }
        check(!cancelled()) { "Print capture cancelled" }
        atomicWrite(marker) { it.write(title.take(160).ifBlank { "Captured print" }.toByteArray()) }
        Capture(pdf, marker, title)
    }

    companion object {
        const val NOTIFICATION_ID = 103
        private val lock = Any()
    }
}

internal fun atomicWrite(file: File, writer: (OutputStream) -> Unit) {
    val atomic = AtomicFile(file)
    val stream = atomic.startWrite()
    try {
        writer(stream)
        atomic.finishWrite(stream)
    } catch (error: Throwable) {
        atomic.failWrite(stream)
        throw error
    }
}

internal fun copyDocument(input: InputStream, output: OutputStream, cancelled: () -> Boolean = { false }) {
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        check(!cancelled()) { "Transfer cancelled" }
        val count = input.read(buffer)
        if (count < 0) return
        total += count
        require(total <= 512L * 1024 * 1024) { "Document exceeds the 512 MB limit" }
        output.write(buffer, 0, count)
    }
}

class CaptureService : PrintService() {
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private data class Active(val cancelled: AtomicBoolean, val descriptor: ParcelFileDescriptor)
    private val active = mutableMapOf<String, Active>()

    override fun onCreatePrinterDiscoverySession(): PrinterDiscoverySession {
        val id = generatePrinterId("workspace")
        return object : PrinterDiscoverySession() {
            fun publish() {
                val capabilities = PrinterCapabilitiesInfo.Builder(id)
                    .addMediaSize(PrintAttributes.MediaSize.ISO_A4, true)
                    .addMediaSize(PrintAttributes.MediaSize.NA_LETTER, false)
                    .addMediaSize(PrintAttributes.MediaSize.ISO_A3, false)
                    .addMediaSize(PrintAttributes.MediaSize.NA_LEGAL, false)
                    .addResolution(PrintAttributes.Resolution("300", "300 dpi", 300, 300), true)
                    .setMinMargins(PrintAttributes.Margins.NO_MARGINS)
                    .setColorModes(PrintAttributes.COLOR_MODE_COLOR or PrintAttributes.COLOR_MODE_MONOCHROME,
                        PrintAttributes.COLOR_MODE_COLOR)
                    .build()
                addPrinters(listOf(PrinterInfo.Builder(id, "NicePrint", PrinterInfo.STATUS_IDLE)
                    .setDescription("Open in the NicePrint workspace").setCapabilities(capabilities).build()))
            }

            override fun onStartPrinterDiscovery(priorityList: List<PrinterId>) = publish()
            override fun onValidatePrinters(printerIds: List<PrinterId>) = publish()
            override fun onStartPrinterStateTracking(printerId: PrinterId) = publish()
            override fun onStopPrinterStateTracking(printerId: PrinterId) = Unit
            override fun onStopPrinterDiscovery() = Unit
            override fun onDestroy() = Unit
        }
    }

    override fun onConnected() {
        super.onConnected()
        activePrintJobs.filter { it.isQueued || it.isStarted }.forEach(::onPrintJobQueued)
    }

    override fun onPrintJobQueued(job: PrintJob) {
        val id = job.id.toString()
        if (id in active) return
        val document = job.document
        if (document.info.name == OUTBOUND_DOCUMENT) {
            job.fail("Choose a physical printer or Save as PDF for NicePrint output.")
            return
        }
        val descriptor = document.data ?: run { job.fail("Could not open the print document."); return }
        if (!job.isStarted && !job.start()) {
            descriptor.close()
            return
        }
        val state = Active(AtomicBoolean(false), descriptor)
        active[id] = state
        val info = job.info
        worker.execute {
            val result = runCatching {
                ParcelFileDescriptor.AutoCloseInputStream(descriptor).use {
                    CaptureInbox(this).stage(id, info.label, it, state.cancelled::get)
                }
            }
            main.post {
                active.remove(id)
                when {
                    state.cancelled.get() -> {
                        result.getOrNull()?.marker?.delete()
                        job.cancel()
                    }
                    result.isSuccess -> {
                        job.complete()
                        sendBroadcast(Intent(CAPTURE_ACTION).setPackage(packageName))
                        notifyCapture()
                    }
                    else -> job.fail(result.exceptionOrNull()?.message ?: "Could not save the captured job.")
                }
            }
        }
    }

    override fun onRequestCancelPrintJob(job: PrintJob) {
        active[job.id.toString()]?.let {
            it.cancelled.set(true)
            runCatching { it.descriptor.close() }
        }
        job.cancel()
    }

    override fun onDestroy() {
        active.values.forEach { runCatching { it.descriptor.close() } }
        worker.shutdown()
        super.onDestroy()
    }

    private fun notifyCapture() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val manager = getSystemService(NotificationManager::class.java)
        val channel = "captured_prints"
        manager.createNotificationChannel(NotificationChannel(channel, "Captured print jobs", NotificationManager.IMPORTANCE_DEFAULT))
        val open = Intent(this, MainActivity::class.java).setAction(CAPTURE_ACTION)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        val action = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        manager.notify(CaptureInbox.NOTIFICATION_ID, Notification.Builder(this, channel)
            .setSmallIcon(android.R.drawable.ic_menu_save)
            .setContentTitle("Print job ready")
            .setContentText("Open NicePrint to edit or print the captured pages.")
            .setContentIntent(action).setAutoCancel(true).build())
    }
}

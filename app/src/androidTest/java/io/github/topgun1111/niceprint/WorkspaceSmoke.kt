package io.github.topgun1111.niceprint

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import java.io.File
import java.util.UUID
import java.util.zip.ZipFile

class WorkspaceSmoke : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val results = Bundle()
        try {
            smoke()
            results.putString("stream", "\nNICEPRINT_SMOKE_OK\n")
            finish(Activity.RESULT_OK, results)
        } catch (error: Throwable) {
            results.putString("stream", "\n" + error.stackTraceToString() + "\n")
            finish(Activity.RESULT_CANCELED, results)
        }
    }

    private fun smoke() {
        val context = targetContext
        val screen = startActivitySync(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        waitForIdleSync()
        check(screen.window.decorView.isShown) { "Workspace did not open." }
        runOnMainSync {
            val toolbar = checkNotNull(screen.window.decorView.findViewWithTag<android.widget.LinearLayout>("Primary editor toolbar"))
            val actions = (0 until toolbar.childCount).mapNotNull { toolbar.getChildAt(it).contentDescription?.toString() }
            check(actions == listOf("Menu", "Print", "Save as PDF or PNG", "Add files",
                "Previous printed side", "Next printed side", "Rotate paper",
                "Fit whole paper", "Snapshot manager", "Printer maintenance")) { "Unexpected toolbar actions: " + actions }
        }
        val root = File(context.cacheDir, "smoke-" + UUID.randomUUID()).apply { mkdirs() }
        try {
            checkAutoRotation(root)
            checkManualRotation(screen, root)
            checkMoveButtons(screen, root)
            val servers = org.json.JSONArray("""[{"ip":"100.70.0.11","ok":true},{"ip":"192.168.1.20","ok":false},{"ip":"8.8.8.8","ok":true}]""")
            val peers = org.json.JSONArray("""[{"ip":"192.168.1.20","ips":["100.70.0.11","100.70.0.12","100.70.0.13"]}]""")
            check(PcSharePeers.candidates(servers, peers, org.json.JSONArray("""["100.70.0.13"]""")) ==
                listOf("100.70.0.11", "192.168.1.20", "100.70.0.12"))
            val independent = PcPrinterDiscovery(context)
            independent.remember("100.70.0.11", explicit = true)
            check("100.70.0.11" in PcPrinterDiscovery(context).saved())
            independent.remove("100.70.0.11")
            independent.remember("100.70.0.11")
            check("100.70.0.11" !in PcPrinterDiscovery(context).saved())
            independent.remember("100.70.0.11", explicit = true)
            check("100.70.0.11" in independent.saved())
            independent.remove("100.70.0.11")
            val pdf = File(root, "fixture.pdf")
            val red = fixture(root, "red.png", Color.RED)
            val blue = fixture(root, "blue.png", Color.BLUE)
            val sourceJob = Job(openPages(red, "Red"), Options())
            pdf.outputStream().use { writePdf(sourceJob, it, sequenceOf(0), { sourceJob.layout.plan(it) }) }
            val input = openPages(pdf, "PDF") + openPages(blue, "Image")
            val job = Job(input.mapIndexed { index, page -> if (index == 0) page.copy(note = "Fixture") else page },
                Options(mode = Mode.ACROSS, borders = true))
            val side = job.layout.plan(0)
            check(side.size.w > side.size.h)
            val bitmap = previewBitmap(job, side)
            try {
                check(sample(bitmap, Color.RED) && sample(bitmap, Color.BLUE)) { "The preview lost a source." }
            } finally { bitmap.recycle() }
            val output = File(root, "output.pdf")
            output.outputStream().use { writePdf(job, it, sequenceOf(0), { job.layout.plan(it) }) }
            val outputPage = openPages(output, "Output").single()
            check(outputPage.size.w > outputPage.size.h)
            val printed = imageFor(outputPage, 420, 300, false)
            try {
                check(sample(printed, Color.RED) && sample(printed, Color.BLUE)) { "The exported PDF lost a source." }
            } finally { printed.recycle() }

            val history = File(context.filesDir, "snapshots")
            val snapshot = Snapshots.save(job, history)
            try {
                ZipFile(snapshot).use {
                    val thumbnail = it.entries().nextElement()
                    check(thumbnail.name == "thumbnail.bmp" && thumbnail.method == java.util.zip.ZipEntry.STORED)
                }
                val storage = SnapshotStorage(context)
                val stored = storage.entries().first { it.name == snapshot.name }
                check(stored.privateFile == snapshot)
                check(storage.input(stored).use { SnapshotStorage.digest(it) }.contentEquals(snapshot.inputStream().use { SnapshotStorage.digest(it) }))
                check(storage.withFile(stored) { it == snapshot })
                check(storage.migrate() == 0 && snapshot.isFile) // no user folder grant on the emulator
                val info = Snapshots.info(snapshot)
                check(info.pages == job.pages.size && info.sides == job.layout.sideCount)
                val hd = Snapshots.galleryPreview(snapshot, root)
                try { check(maxOf(hd.width, hd.height) == 1800 && sample(hd, Color.RED) && sample(hd, Color.BLUE)) }
                finally { hd.recycle() }
                val original = job.pages.last().copy(placement = Box(.1f, .2f, .7f, .6f), turns = 1, rotationLocked = true)
                val filled = original.filledFrom(0)
                check(filled.filledFrom(0) == filled && filled.restoredFill() == original)
                val fillFile = Snapshots.save(Job(listOf(filled), Options()), history)
                try {
                    val loaded = Snapshots.load(fillFile, root).pages.single()
                    check(loaded.isFilled && loaded.restoredFill().placement == original.placement)
                    check(loaded.restoredFill().turns == original.turns)
                } finally { fillFile.delete() }
                val galleryJob = Job(job.pages + job.pages, job.options)
                val multi = Snapshots.save(galleryJob, history, plan = { galleryJob.layout.plan(it, margins = Margins(30f, 30f, 30f, 30f)) },
                    firstSide = galleryJob.layout.plan(0, margins = Margins(30f, 30f, 30f, 30f)))
                try {
                    check(Snapshots.info(multi).sides > 1)
                    val second = Snapshots.galleryPreview(multi, root, 1)
                    try { check(maxOf(second.width, second.height) == 1800) } finally { second.recycle() }
                } finally { multi.delete() }
                val reopened = Snapshots.load(snapshot, root)
                check(reopened.pages.map(Page::note) == listOf("Fixture", ""))
                check(reopened.options == job.options)
                val uri = android.provider.DocumentsContract.buildDocumentUri(context.packageName + ".snapshots", snapshot.name)
                val cover = android.provider.DocumentsContract.getDocumentThumbnail(context.contentResolver, uri,
                    android.graphics.Point(150, 150), null)
                check(cover != null && cover.width > 0)
                cover.recycle()
                val editor = EditorSession(context)
                try {
                    val copy = File(editor.files, "editor-copy.pdf")
                    output.copyTo(copy)
                    check(editor.clear() && !copy.exists() && output.isFile && snapshot.isFile)
                } finally { editor.close() }
                check(!editor.files.exists())

                val server = PcPrint("10.0.2.2")
                val pc = server.info("Brother Test")
                check(pc.selected == "Brother Test" && pc.trays.single().id == "2")
                val queued = server.print(output, job, pc.selected, "2")
                check(!queued.printed)
                check(server.queue().waiting.single().id == 7)
                check(server.cancel(7) == "Print job cancelled.")
                check(server.screen().contains("Fixture queued"))

                val captureInbox = CaptureInbox(context)
                val id = UUID.randomUUID().toString()
                val capture = output.inputStream().use { captureInbox.stage(id, "Smoke Print", it) { false } }
                try {
                    val retry = output.inputStream().use { captureInbox.stage(id, "Smoke Print", it) { false } }
                    check(retry.pdf == capture.pdf)
                    check(captureInbox.pending().count { it.pdf == retry.pdf } == 1)
                    check(openPages(capture.pdf, capture.title).size == 1)
                    captureInbox.acknowledge(capture)
                    check(!capture.pdf.exists() && !capture.marker.exists())
                    output.inputStream().use { captureInbox.stage(id, "Smoke Print", it) { false } }
                    check(captureInbox.pending().none { it.pdf == capture.pdf })
                } finally {
                    capture.marker.delete()
                    capture.pdf.delete()
                    File(capture.marker.parentFile, capture.marker.nameWithoutExtension + ".done").delete()
                }
            } finally { snapshot.delete() }
        } finally {
            root.deleteRecursively()
            val files = File(context.cacheDir, "editors").listFiles().orEmpty()
            runOnMainSync { screen.finish() }
            repeat(50) { if (files.any(File::exists)) Thread.sleep(100) }
            check(files.none(File::exists)) { "Closing the editor left imported files." }
        }
    }

    private fun checkManualRotation(screen: Activity, root: File) {
        val source = Bitmap.createBitmap(300, 200, Bitmap.Config.ARGB_8888)
        val photo = File(root, "manual-turn.png")
        try {
            val canvas = android.graphics.Canvas(source)
            canvas.drawColor(Color.RED)
            val paint = android.graphics.Paint().apply { color = Color.BLUE }
            canvas.drawRect(150f, 0f, 300f, 200f, paint)
            photo.outputStream().use { check(source.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { source.recycle() }
        val page = openPages(photo, "Manual turn").single()
        val settings = Options(mode = Mode.ONE, orientation = Orientation.PORTRAIT)
        val turned = page.rotatedFrom(0, 1)
        check(turned.turns == 1 && turned.rotationLocked)
        check(turned.rotatedFrom(0, -1).turns == 0)
        check(page.rotatedFrom(1, -1).turns == 0)
        val job = Job(listOf(turned), settings)
        val plan = job.layout.plan(0)
        val image = previewBitmap(job, plan)
        try {
            check(Color.red(image.getPixel(image.width / 2, image.height * 2 / 5)) > 180)
            check(Color.blue(image.getPixel(image.width / 2, image.height * 3 / 5)) > 180)
        } finally { image.recycle() }

        // Exercise the actual visible buttons and shared activity rotation path.
        val activity = screen as MainActivity
        val cls = MainActivity::class.java
        val pages = cls.getDeclaredField("pages").apply { isAccessible = true }
        val options = cls.getDeclaredField("options").apply { isAccessible = true }
        val rebuild = cls.getDeclaredMethod("rebuild", Boolean::class.javaPrimitiveType!!).apply { isAccessible = true }
        runOnMainSync {
            val originalOptions = options.get(activity)
            try {
                pages.set(activity, listOf(page))
                options.set(activity, settings)
                rebuild.invoke(activity, false)
                val rootView = activity.window.decorView
                val right = checkNotNull(rootView.findViewWithTag<android.view.View>("Rotate selected image right"))
                val left = checkNotNull(rootView.findViewWithTag<android.view.View>("Rotate selected image left"))
                check(right.isShown && left.isShown)
                check(right.performClick())
                check((pages.get(activity) as List<*>).single().let { it as Page }.turns == 1)
                check(left.performClick())
                check((pages.get(activity) as List<*>).single().let { it as Page }.turns == 0)
                check(left.performClick())
                check((pages.get(activity) as List<*>).single().let { it as Page }.turns == 3)
            } finally {
                pages.set(activity, emptyList<Page>())
                options.set(activity, originalOptions)
                rebuild.invoke(activity, false)
            }
        }
    }

    private fun checkMoveButtons(screen: Activity, root: File) {
        val page = openPages(fixture(root, "move.png", Color.RED), "Move").single()
        val initial = List(4) { page.copy(name = "Image " + it) }
        val activity = screen as MainActivity
        val cls = MainActivity::class.java
        val pages = cls.getDeclaredField("pages").apply { isAccessible = true }
        val options = cls.getDeclaredField("options").apply { isAccessible = true }
        val selection = cls.getDeclaredField("selected").apply { isAccessible = true }
        val sideIndex = cls.getDeclaredField("index").apply { isAccessible = true }
        val rebuild = cls.getDeclaredMethod("rebuild", Boolean::class.javaPrimitiveType!!).apply { isAccessible = true }
        runOnMainSync {
            val previous = options.get(activity)
            try {
                pages.set(activity, initial)
                options.set(activity, Options(mode = Mode.CUSTOM, orientation = Orientation.PORTRAIT, front = Grid(2, 2)))
                selection.setInt(activity, 0)
                rebuild.invoke(activity, false)
                fun button(direction: String): android.view.View =
                    checkNotNull(activity.window.decorView.findViewWithTag("Move selected image " + direction))
                fun selected() = selection.getInt(activity)
                fun verify(position: Int) {
                    check(selected() == position)
                    check((pages.get(activity) as List<*>)[position] == initial[0])
                }
                check(button("right").isShown && button("down").isShown)
                check(!button("left").isEnabled && !button("up").isEnabled)
                check(button("right").isEnabled && button("right").performClick())
                verify(1)
                check(button("down").isEnabled && button("down").performClick())
                verify(3)
                check(button("left").isEnabled && button("left").performClick())
                verify(2)
                check(button("up").isEnabled && button("up").performClick())
                verify(0)
                check(!button("left").isEnabled && !button("up").isEnabled)

                // Four images, two landscape images per side: the left image on
                // side two swaps with the left image on side one, and vice versa.
                pages.set(activity, initial)
                options.set(activity, Options(mode = Mode.TWO, orientation = Orientation.LANDSCAPE))
                selection.setInt(activity, 2)
                sideIndex.setInt(activity, 1)
                rebuild.invoke(activity, false)
                fun order() = (pages.get(activity) as List<*>).map { (it as Page).name }
                check(button("up").isEnabled && !button("down").isEnabled)
                check(button("up").performClick())
                check(sideIndex.getInt(activity) == 0 && selected() == 0)
                check(order() == listOf("Image 2", "Image 1", "Image 0", "Image 3"))
                check(button("down").isEnabled && !button("up").isEnabled)
                check(button("down").performClick())
                check(sideIndex.getInt(activity) == 1 && selected() == 2)
                check(order() == initial.map { it.name })
                selection.setInt(activity, 3)
                rebuild.invoke(activity, false)
                check(button("up").isEnabled && button("up").performClick())
                check(sideIndex.getInt(activity) == 0 && selected() == 1)
                check(order() == listOf("Image 0", "Image 3", "Image 2", "Image 1"))
                check(button("down").isEnabled && button("down").performClick())
                check(order() == initial.map { it.name })
                sideIndex.setInt(activity, 0)
                selection.setInt(activity, 0)
                rebuild.invoke(activity, false)
                fun first() = (pages.get(activity) as List<*>).first() as Page
                val fill = checkNotNull(activity.window.decorView.findViewWithTag<android.view.View>("Stretch selected image to fill"))
                check(fill.isShown && fill.isEnabled && fill.performClick())
                check(first().placement == Box(0f, 0f, 1f, 1f))
                check((fill as android.widget.TextView).text.toString().contains("Restore"))
                check(fill.performClick())
                check(first() == initial[0])
                check(fill.text.toString().contains("Fill"))
                val before = initial[0].copy(placement = Box(.1f, .2f, .7f, .6f), turns = 1, rotationLocked = true)
                pages.set(activity, listOf(before) + initial.drop(1))
                rebuild.invoke(activity, false)
                check(fill.performClick())
                check(first().isFilled)
                check(fill.performClick())
                check(first() == before)
                check(fill.performClick())
                check(fill.performLongClick())
                check(first().placement == null && first().fillRestore == null)
            } finally {
                pages.set(activity, emptyList<Page>())
                options.set(activity, previous)
                selection.setInt(activity, -1)
                rebuild.invoke(activity, false)
            }
        }
    }

    private fun checkAutoRotation(root: File) {
        val photo = File(root, "wide.png")
        val source = Bitmap.createBitmap(300, 200, Bitmap.Config.ARGB_8888)
        try {
            val canvas = android.graphics.Canvas(source)
            canvas.drawColor(Color.RED)
            val paint = android.graphics.Paint().apply { color = Color.BLUE }
            canvas.drawRect(150f, 0f, 300f, 200f, paint)
            photo.outputStream().use { check(source.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { source.recycle() }

        val pages = openPages(photo, "Wide photo")
        val job = Job(pages + pages, Options(mode = Mode.ACROSS, orientation = Orientation.PORTRAIT))
        val side = job.layout.plan(0)
        check(side.slots.map { it.autoTurn } == listOf(1, 1))
        val preview = previewBitmap(job, side)
        try { checkTurnedColors(preview) } finally { preview.recycle() }

        val pdf = File(root, "turned.pdf")
        pdf.outputStream().use { writePdf(job, it, sequenceOf(0), { sideIndex -> job.layout.plan(sideIndex) }) }
        val printed = imageFor(openPages(pdf, "Turned").single(), side.size.w, side.size.h, false)
        try { checkTurnedColors(printed) } finally { printed.recycle() }
    }

    private fun checkTurnedColors(image: Bitmap) {
        for (x in listOf(image.width / 4, image.width * 3 / 4)) {
            val top = image.getPixel(x, image.height * 2 / 5)
            val bottom = image.getPixel(x, image.height * 3 / 5)
            check(Color.red(top) > 180 && Color.blue(top) < 70)
            check(Color.blue(bottom) > 180 && Color.red(bottom) < 70)
        }
    }

    private fun fixture(dir: File, name: String, color: Int): File {
        val image = Bitmap.createBitmap(200, 300, Bitmap.Config.ARGB_8888)
        return File(dir, name).also { path ->
            try {
                image.eraseColor(color)
                path.outputStream().use { check(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            } finally { image.recycle() }
        }
    }

    private fun sample(image: Bitmap, reference: Int): Boolean {
        for (y in 0 until image.height step 5) for (x in 0 until image.width step 5) {
            val pixel = image.getPixel(x, y)
            if (reference == Color.RED && Color.red(pixel) > 180 && Color.blue(pixel) < 70) return true
            if (reference == Color.BLUE && Color.blue(pixel) > 180 && Color.red(pixel) < 70) return true
        }
        return false
    }
}

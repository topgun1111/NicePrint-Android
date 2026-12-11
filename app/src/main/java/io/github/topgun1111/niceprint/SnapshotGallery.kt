package io.github.topgun1111.niceprint

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.*
import android.util.LruCache
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Future

/** Full-screen, recycled gallery. Original snapshots are never automatically removed. */
internal class SnapshotGallery(
    private val activity: Activity,
    private val storage: SnapshotStorage,
    private val onOpen: (SnapshotStorage.Entry) -> Unit,
    private val onExport: (SnapshotStorage.Entry) -> Unit,
    private val onChooseFolder: () -> Unit,
    private val onClosed: () -> Unit
) {
    private val dialog = Dialog(activity, android.R.style.Theme_Material_Light_NoActionBar)
    private val worker = Executors.newFixedThreadPool(2)
    private val detailWorker = Executors.newSingleThreadExecutor()
    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private var entries = emptyList<SnapshotStorage.Entry>()
    private var detail: SnapshotStorage.Entry? = null
    private var generation = 0
    private var detailTask: Future<*>? = null
    private var closed = false
    private var firstVisible = 0
    private var grid: GridView? = null

    private fun dp(n: Int) = (activity.resources.displayMetrics.density * n + .5f).toInt()
    private fun column() = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    private fun label(value: String, size: Float = 14f) = TextView(activity).apply {
        text = value; textSize = size; setTextColor(Color.rgb(28, 28, 28)); gravity = Gravity.CENTER_VERTICAL
    }
    private fun button(value: String, action: () -> Unit) = Button(activity).apply {
        text = value; isAllCaps = false; setOnClickListener { action() }
    }
    private fun date(file: SnapshotStorage.Entry): String = java.text.DateFormat.getDateTimeInstance(
        java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(java.util.Date(file.modified))
    private fun key(file: SnapshotStorage.Entry) = file.id + ":" + file.modified + ":" + file.size

    fun show() {
        dialog.setOnDismissListener {
            closed = true; generation++
            detailTask?.cancel(true)
            worker.shutdownNow(); detailWorker.shutdownNow(); cache.evictAll()
            onClosed()
        }
        dialog.setOnKeyListener { _, code, event ->
            if (code == KeyEvent.KEYCODE_BACK && detail != null) {
                if (event.action == KeyEvent.ACTION_UP) showGrid()
                true
            } else false
        }
        showGrid()
        dialog.show()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.WHITE))
        dialog.window?.setLayout(-1, -1)
    }

    fun dismiss() = dialog.dismiss()

    private fun showGrid() {
        detail = null; generation++
        detailTask?.cancel(true); detailTask = null
        entries = storage.entries()
        val root = column().apply { setBackgroundColor(Color.rgb(246, 246, 246)) }
        val title = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        title.addView(button("‹ Editor") { dismiss() })
        title.addView(label("Snapshot manager", 20f), LinearLayout.LayoutParams(0, -2, 1f))
        title.addView(button("Folder") { dismiss(); onChooseFolder() })
        root.addView(title)
        root.addView(label(storage.location(), 12f).apply { setPadding(dp(12), dp(4), dp(12), 0) })
        root.addView(label(entries.size.toString() + " saved print jobs · newest first", 13f).apply {
            setPadding(dp(12), dp(5), dp(12), dp(8))
        })
        if (entries.isEmpty()) {
            root.addView(label("No saved print jobs yet.\nSuccessful print submissions and PDF exports appear here.", 16f).apply {
                gravity = Gravity.CENTER; setPadding(dp(24), dp(20), dp(24), dp(20))
            }, LinearLayout.LayoutParams(-1, 0, 1f))
            grid = null
        } else {
            val gallery = GridView(activity).apply {
                tag = "Snapshot gallery grid"
                numColumns = GridView.AUTO_FIT
                columnWidth = dp(160)
                stretchMode = GridView.STRETCH_COLUMN_WIDTH
                horizontalSpacing = dp(8); verticalSpacing = dp(8)
                setPadding(dp(8), dp(4), dp(8), dp(8))
                clipToPadding = false
                adapter = CoverAdapter()
                setOnItemClickListener { _, _, position, _ ->
                    firstVisible = firstVisiblePosition
                    showDetail(entries[position])
                }
            }
            grid = gallery
            root.addView(gallery, LinearLayout.LayoutParams(-1, 0, 1f))
            gallery.setSelection(firstVisible.coerceIn(0, entries.lastIndex))
        }
        dialog.setContentView(root)
    }

    private class Cell(val root: LinearLayout, val image: ImageView, val title: TextView) {
        var key = ""
        var task: Future<*>? = null
    }

    private inner class CoverAdapter : BaseAdapter() {
        override fun getCount() = entries.size
        override fun getItem(position: Int) = entries[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val cell = (convertView?.tag as? Cell) ?: run {
                val layout = column().apply {
                    setBackgroundColor(Color.WHITE); setPadding(dp(5), dp(5), dp(5), dp(5))
                }
                val image = ImageView(activity).apply {
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setBackgroundColor(Color.rgb(231, 231, 231))
                }
                val title = label("", 12f).apply { gravity = Gravity.CENTER; maxLines = 2 }
                layout.addView(image, LinearLayout.LayoutParams(-1, dp(188)))
                layout.addView(title, LinearLayout.LayoutParams(-1, dp(42)))
                Cell(layout, image, title).also { layout.tag = it }
            }
            cell.task?.cancel(true)
            val file = getItem(position)
            val id = key(file)
            val token = generation
            cell.key = id
            cell.title.text = date(file)
            cell.image.contentDescription = "Preview of " + date(file)
            cell.image.setImageBitmap(cache.get(id))
            if (cache.get(id) == null && !closed) {
                cell.task = worker.submit {
                    if (Thread.currentThread().isInterrupted) return@submit
                    val bitmap = runCatching { storage.withFile(file) { Snapshots.galleryPreview(it, activity.cacheDir, edge = 720) } }.getOrNull()
                    activity.runOnUiThread {
                        if (closed || generation != token || cell.key != id) {
                            bitmap?.recycle()
                        } else if (bitmap != null) {
                            cache.put(id, bitmap); cell.image.setImageBitmap(bitmap)
                        } else {
                            cell.title.text = date(file) + "\nPreview unavailable"
                        }
                    }
                }
            }
            return cell.root
        }
    }

    private fun showDetail(file: SnapshotStorage.Entry) {
        detail = file
        generation++
        val token = generation
        detailTask?.cancel(true)
        val root = column().apply { setBackgroundColor(Color.WHITE) }
        val title = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        title.addView(button("‹ Gallery") { showGrid() })
        title.addView(label(date(file), 15f), LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(title)
        val description = label("Loading snapshot…", 13f).apply {
            setPadding(dp(12), dp(4), dp(12), dp(6))
        }
        root.addView(description)
        val paper = PaperView(activity).apply { panOnly = true }
        root.addView(paper, LinearLayout.LayoutParams(-1, 0, 1f))
        val navigation = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }
        var index = 0
        var total = 0
        lateinit var previous: Button
        lateinit var next: Button
        val position = label("", 14f).apply { gravity = Gravity.CENTER }
        var request = 0
        fun render() {
            if (total <= 0) return
            val side = index
            val number = ++request
            detailTask?.cancel(true)
            previous.isEnabled = index > 0
            next.isEnabled = index + 1 < total
            position.text = "Side " + (index + 1) + " / " + total
            paper.setZoom(1f)
            description.text = "Loading HD preview…"
            detailTask = detailWorker.submit {
                val result = runCatching { storage.withFile(file) { Snapshots.galleryPreview(it, activity.cacheDir, side, 1800) } }
                activity.runOnUiThread {
                    if (closed || generation != token || request != number) {
                        result.getOrNull()?.recycle()
                    } else result.fold({ bitmap ->
                        paper.show(bitmap, Size(bitmap.width, bitmap.height))
                        description.text = "Pinch to zoom · swipe for another side"
                    }, { description.text = "Preview unavailable: " + (it.message ?: "Read failed") })
                }
            }
        }
        fun move(delta: Int) {
            val target = index + delta
            if (target in 0 until total) { index = target; render() }
        }
        previous = button("‹") { move(-1) }.apply { isEnabled = false }
        next = button("›") { move(1) }.apply { isEnabled = false }
        navigation.addView(previous); navigation.addView(position, LinearLayout.LayoutParams(0, -2, 1f))
        navigation.addView(next)
        root.addView(navigation)
        paper.onSide = ::move
        val actions = LinearLayout(activity)
        actions.addView(button("Open / reprint") { dismiss(); onOpen(file) }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(button("Export") { dismiss(); onExport(file) }, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(button("Delete") {
            AlertDialog.Builder(activity).setTitle("Delete this saved print job?")
                .setMessage("This removes only the selected snapshot, not your original images.")
                .setNegativeButton("Cancel", null).setPositiveButton("Delete") { _, _ ->
                    if (runCatching { storage.delete(file) }.getOrDefault(false)) {
                        cache.remove(key(file)); SnapshotProvider.invalidate(activity); showGrid()
                    } else Toast.makeText(activity, "Could not delete snapshot", Toast.LENGTH_SHORT).show()
                }.show()
        }, LinearLayout.LayoutParams(0, -2, 1f))
        root.addView(actions)
        dialog.setContentView(root)
        detailTask = detailWorker.submit {
            val info = runCatching { storage.withFile(file, Snapshots::info) }
            activity.runOnUiThread {
                if (!closed && generation == token) info.fold({
                    total = it.sides
                    title.getChildAt(1).let { view ->
                        (view as TextView).text = date(file) + "\n" + it.pages + " pages · " + (it.printer ?: "Saved job")
                    }
                    render()
                }, { description.text = "Cannot read this snapshot: " + (it.message ?: "Read failed") })
            }
        }
    }
}

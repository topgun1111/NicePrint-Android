package io.github.topgun1111.niceprint

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.print.PrintJob
import android.print.PrintManager
import android.text.InputFilter
import android.view.Gravity
import android.view.View
import android.widget.*
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.roundToInt

class MainActivity : Activity() {
    private val disk = Executors.newSingleThreadExecutor()
    private val rendering = Executors.newSingleThreadExecutor()
    private var previewTask: Future<*>? = null
    private var prefetchTask: Future<*>? = null
    private val thumbnailWorker = Executors.newSingleThreadExecutor()
    private val thumbnails = android.util.LruCache<Triple<File, Int, Int>, Bitmap>(72)
    private var draftPage: Page? = null
    private var noteDraft: String? = null
    private var renderGeneration = 0
    private val previews = android.util.LruCache<Int, Bitmap>(4)
    private val workspace by lazy { File(filesDir, "workspace").apply { mkdirs() } }
    private val workspaceStore by lazy { WorkspaceStore(workspace) }
    private val captureInbox by lazy { CaptureInbox(this) }
    private var capturePending = false
    private val captureReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) = checkCapture()
    }
    private val history by lazy { File(filesDir, "snapshots").apply { mkdirs() } }
    private val prefs by lazy { getSharedPreferences("layout", MODE_PRIVATE) }
    private lateinit var paper: PaperView
    private lateinit var status: TextView
    private lateinit var summary: TextView
    private lateinit var panels: LinearLayout
    private lateinit var tabContents: FrameLayout
    private lateinit var tabs: LinearLayout
    private lateinit var middle: LinearLayout
    private var tab = 0
    private var panelOpen = true
    private var options = Options()
    private var copies = 1
    private var pages = emptyList<Page>()
    private var job = Job(pages, options)
    private var index = 0
    private var selected = -1
    private var removed: Pair<Int, Page>? = null
    private var busy = false
    private var currentStatus = "Ready"
    private var waitingExport: (() -> Unit)? = null
    private var sideToExport = 0
    private var exportJob: Job? = null
    private var snapshotToExport: File? = null
    private var backgroundPrints = mutableSetOf<android.print.PrintJobId>()
    private var pendingImports = ArrayDeque<Uri>()
    private var wide = false
    private var printer: IppClient? = null
    private var printerProfile: IppProfile? = null
    private var tray: String? = null
    private var directOutput = false

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        options = Options(
            mode = Mode.entries.getOrElse(prefs.getInt("mode", 1)) { Mode.ONE },
            paper = Paper.entries.getOrElse(prefs.getInt("paper", 0)) { Paper.A4 },
            orientation = Orientation.entries.getOrElse(prefs.getInt("orientation", 0)) { Orientation.AUTO },
            duplex = prefs.getBoolean("duplex", false),
            shortEdge = prefs.getBoolean("shortEdge", false),
            front = Grid(prefs.getInt("frontColumns", 2), prefs.getInt("frontRows", 1)),
            back = Grid(prefs.getInt("backColumns", 1), prefs.getInt("backRows", 1))
        )
        job = Job(pages, options)
        createUi()
        directOutput = prefs.getBoolean("directPrinter", false)
        busy = true
        disk.execute {
            val restored = runCatching { workspaceStore.load() }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                busy = false
                restored.getOrNull()?.let {
                    pages = it.job.pages
                    options = it.job.options
                    copies = it.job.copies
                    index = it.side
                    selected = it.selection.takeIf(pages.indices::contains) ?: -1
                    tab = it.tab.coerceIn(0, 2)
                    paper.setZoom(it.zoom)
                    rebuild(persist = false)
                }
                if (restored.isFailure) showStatus("The saved workspace could not be restored.")
                if (state == null) receive(intent)
                nextTask()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = android.content.IntentFilter(CAPTURE_ACTION)
        if (android.os.Build.VERSION.SDK_INT >= 33) registerReceiver(captureReceiver, filter, RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag", "DEPRECATION") registerReceiver(captureReceiver, filter)
        checkCapture()
    }

    override fun onStop() {
        unregisterReceiver(captureReceiver)
        if (!busy) persistWorkspace()
        super.onStop()
    }

    override fun onConfigurationChanged(config: Configuration) {
        super.onConfigurationChanged(config)
        arrange()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
        if (intent.action == CAPTURE_ACTION) checkCapture()
    }

    override fun onDestroy() {
        previewTask?.cancel(true)
        prefetchTask?.cancel(true)
        thumbnailWorker.shutdownNow()
        rendering.shutdownNow()
        disk.shutdown()
        super.onDestroy()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density + .5f).toInt()
    private fun label(text: String, size: Float = 13f) = TextView(this).apply {
        this.text = text
        textSize = size
        setTextColor(Color.rgb(32, 32, 32))
        gravity = Gravity.CENTER_VERTICAL
    }
    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

    private fun createUi() {
        val root = column()
        val toolbar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        fun tool(icon: String, name: String, action: (View) -> Unit) {
            toolbar.addView(label(icon, 20f).apply {
                gravity = Gravity.CENTER
                contentDescription = name
                tooltipText = name
                isFocusable = true
                background = selectable()
                setOnClickListener(action)
            }, LinearLayout.LayoutParams(dp(44), dp(44)))
        }
        fun rule() {
            toolbar.addView(View(this).apply { setBackgroundColor(Color.rgb(168, 168, 168)) },
                LinearLayout.LayoutParams(dp(1), dp(20)))
        }
        tool("☰", "Menu", ::mainMenu)
        rule()
        tool("⎙", "Print") { print() }
        tool("⇩", "Save as PDF or PNG") { exportMenu(it) }
        tool("+", "Add files") { open() }
        rule()
        tool("‹", "Previous printed side") { moveSide(-1) }
        tool("›", "Next printed side") { moveSide(1) }
        rule()
        tool("+", "Zoom in") { paper.setZoom(paper.zoom * 1.25f) }
        tool("−", "Zoom out") { paper.setZoom(paper.zoom / 1.25f) }
        tool("▦", "Choose layout") { choose("Layout", Mode.entries.map(Mode::label), options.mode.ordinal) {
            change(options.copy(mode = Mode.entries[it]))
        } }
        tool("□", "Fit whole paper") { paper.setZoom(1f) }
        rule()
        tool("↻", "Rotate paper") {
            val landscape = job.layout.sideCount > 0 && job.layout.plan(index).size.let { it.w > it.h }
            change(options.copy(orientation = if (landscape) Orientation.PORTRAIT else Orientation.LANDSCAPE))
        }
        tool("⚙", "Printer maintenance", ::printerMaintenance)
        tool("≡", "Print queue") { printQueue() }
        tool("↑", "Check for updates") { checkUpdates() }
        root.addView(HorizontalScrollView(this).apply {
            setBackgroundColor(Color.rgb(203, 203, 203))
            isHorizontalScrollBarEnabled = false
            addView(toolbar)
        }, LinearLayout.LayoutParams(-1, dp(44)))
        middle = LinearLayout(this)
        panels = column().apply { setBackgroundColor(Color.rgb(248, 248, 248)) }
        tabs = LinearLayout(this)
        panels.addView(tabs, LinearLayout.LayoutParams(-1, dp(40)))
        tabContents = FrameLayout(this)
        panels.addView(tabContents, LinearLayout.LayoutParams(-1, 0, 1f))
        paper = PaperView(this).apply {
            onPageTap = { select(it, false) }
            onPageMenu = { pageMenu(it) }
            onSide = ::moveSide
            onZoom = ::updateFooter
            onPlacement = { page, rect -> edit(page) { it.copy(placement = rect) } }
            onInteractionFinished = { if (!busy) nextTask() }
        }
        root.addView(middle, LinearLayout.LayoutParams(-1, 0, 1f))
        val footer = column().apply {
            setPadding(dp(8), dp(2), dp(8), dp(3))
            setBackgroundColor(Color.rgb(245, 245, 245))
        }
        summary = label("", 12f)
        status = label("", 12f)
        status.accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        footer.addView(summary)
        footer.addView(status)
        root.addView(footer)
        setContentView(root)
        arrange()
        updateFooter()
    }

    private fun arrange() {
        wide = resources.configuration.screenWidthDp >= 660
        middle.removeAllViews()
        middle.orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        if (wide) {
            middle.addView(panels, LinearLayout.LayoutParams(dp(240), -1))
            middle.addView(paper, LinearLayout.LayoutParams(0, -1, 1f))
        } else {
            middle.addView(paper, LinearLayout.LayoutParams(-1, 0, if (panelOpen) 2f else 1f))
            middle.addView(panels, if (panelOpen) LinearLayout.LayoutParams(-1, 0, 1f) else LinearLayout.LayoutParams(-1, dp(40)))
        }
        tabContents.visibility = if (wide || panelOpen) View.VISIBLE else View.GONE
        refreshPanel()
    }

    private fun selectable() = android.util.TypedValue().let {
        theme.resolveAttribute(android.R.attr.selectableItemBackground, it, true)
        getDrawable(it.resourceId)
    }

    private fun refreshPanel() {
        tabs.removeAllViews()
        for ((position, title) in listOf("Layout", "Jobs", "Notes").withIndex()) {
            tabs.addView(label(title).apply {
                gravity = Gravity.CENTER
                val active = tab == position && (panelOpen || wide)
                setBackgroundColor(if (active) Color.WHITE else Color.rgb(229, 229, 229))
                isSelected = active
                setOnClickListener {
                    val toggle = tab == position
                    tab = position
                    if (wide) refreshPanel()
                    else {
                        panelOpen = if (toggle) !panelOpen else true
                        arrange()
                    }
                }
            }, LinearLayout.LayoutParams(0, -1, 1f))
        }
        tabContents.removeAllViews()
        if (tab == 1) {
            jobsPanel()
            return
        }
        val content = column().apply { setPadding(dp(6), dp(2), dp(6), dp(6)) }
        tabContents.addView(ScrollView(this).apply { addView(content) })
        if (tab == 0) layoutPanel(content) else notesPanel(content)
    }

    private fun row(panel: LinearLayout, text: String, action: () -> Unit) {
        panel.addView(label(text).apply {
            minHeight = dp(38)
            setPadding(dp(7), 0, dp(7), 0)
            background = selectable()
            setOnClickListener { action() }
        }, LinearLayout.LayoutParams(-1, -2))
    }

    private fun toggle(panel: LinearLayout, name: String, value: Boolean, action: (Boolean) -> Unit) {
        panel.addView(CheckBox(this).apply {
            text = name
            textSize = 13f
            minimumHeight = dp(40)
            isChecked = value
            setOnCheckedChangeListener { _, new -> action(new) }
        })
    }

    private fun layoutPanel(panel: LinearLayout) {
        val profile = printerProfile
        val output = when {
            !directOutput -> "Android print dialog"
            profile != null -> profile.name
            else -> "Network printer"
        }
        row(panel, "Printer  ·  $output") { printerMenu() }
        if (directOutput && profile != null) {
            row(panel, "Paper source  ·  ${tray ?: "Printer default"}") { chooseTray() }
        }
        row(panel, "Copies  ·  " + copies) {
            val input = EditText(this).apply {
                inputType = android.text.InputType.TYPE_CLASS_NUMBER
                setText(copies.toString())
                selectAll()
            }
            AlertDialog.Builder(this).setTitle("Copies in PDF or network print").setView(input).setNegativeButton("Cancel", null)
                .setPositiveButton("Apply") { _, _ ->
                    copies = input.text.toString().toIntOrNull()?.coerceIn(1, 99) ?: copies
                    rebuild()
                }.show()
        }
        panel.addView(label(if (pages.isEmpty()) "No documents" else "${pages.map(Page::file).distinct().size} documents  ·  ${pages.size} pages"))
        val modes = RadioGroup(this)
        for (mode in Mode.entries.sortedBy { if (it == Mode.BYPASS) Mode.entries.size else it.ordinal }) {
            modes.addView(RadioButton(this).apply {
                id = View.generateViewId()
                text = mode.label
                textSize = 13f
                isChecked = mode == options.mode
                minimumHeight = dp(38)
                setOnClickListener { change(options.copy(mode = mode)) }
            })
        }
        panel.addView(modes)
        row(panel, "Paper  ·  " + options.paper.name) {
            val supported = printerProfile?.papers?.takeIf { directOutput && it.isNotEmpty() } ?: Paper.entries
            choose("Paper", supported.map { it.name }, supported.indexOf(options.paper)) {
                change(options.copy(paper = supported[it]))
            }
        }
        row(panel, "Orientation  ·  " + readable(options.orientation.name)) {
            choose("Orientation", Orientation.entries.map { readable(it.name) }, options.orientation.ordinal) {
                change(options.copy(orientation = Orientation.entries[it]))
            }
        }
        toggle(panel, "Double-sided", options.usesDuplex) { change(options.copy(duplex = it)) }
        toggle(panel, "Short-edge flip", options.shortEdge || options.mode == Mode.BOOKLET) { change(options.copy(shortEdge = it)) }
        if (options.mode == Mode.CUSTOM) {
            row(panel, "Front grid  ·  ${options.front.columns} × ${options.front.rows}") { chooseGrid(false) }
            if (options.duplex) row(panel, "Back grid  ·  ${options.back.columns} × ${options.back.rows}") { chooseGrid(true) }
        }
        toggle(panel, "Borders", options.borders) { change(options.copy(borders = it)) }
        toggle(panel, "Enlarge small pages", options.enlarge) { change(options.copy(enlarge = it)) }
        toggle(panel, "Grayscale", options.grayscale) { change(options.copy(grayscale = it)) }
        toggle(panel, "Lighten", options.lighten) { change(options.copy(lighten = it)) }
        toggle(panel, "Page tags", options.tags) { change(options.copy(tags = it)) }
    }

    private fun jobsPanel() {
        if (pages.isEmpty()) {
            tabContents.addView(label("No documents").apply { setPadding(dp(12), 0, 0, 0) })
            return
        }
        val list = ListView(this)
        val active = selected
        list.adapter = object : BaseAdapter() {
            override fun getCount() = pages.size
            override fun getItem(position: Int) = pages[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, view: View?, parent: android.view.ViewGroup): View {
                val page = getItem(position)
                val row = (view as? LinearLayout ?: LinearLayout(this@MainActivity).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(6), dp(3), dp(6), dp(3))
                    addView(ImageView(context).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO },
                        LinearLayout.LayoutParams(dp(37), dp(44)))
                    addView(label("", 13f).apply { setPadding(dp(6), 0, 0, 0) }, LinearLayout.LayoutParams(0, -2, 1f))
                })
                (row.getChildAt(1) as TextView).text = "${position + 1}. ${page.name}" +
                    if (page.pdf) " · page ${page.number + 1}" else ""
                row.setBackgroundColor(if (position == active) 0xffdce7f1.toInt() else Color.TRANSPARENT)
                bindThumbnail(row.getChildAt(0) as ImageView, page)
                return row
            }
        }
        tabContents.addView(list)
        list.setOnItemClickListener { _, _, position, _ -> select(position, true) }
        list.setOnItemLongClickListener { _, _, position, _ -> pageMenu(position); true }
        if (active > 0) list.setSelection(active)
    }

    private fun bindThumbnail(view: ImageView, page: Page) {
        val key = Triple(page.file, page.number, page.turns)
        if (view.tag == key) return
        view.tag = key
        view.setImageDrawable(null)
        thumbnails.get(key)?.let { view.setImageBitmap(it); return }
        thumbnailWorker.execute {
            val bitmap = thumbnails.get(key) ?: runCatching {
                val size = contentBox(page, Box(0f, 0f, 96f, 120f), Options())
                val image = imageFor(page, size.w.roundToInt().coerceAtLeast(1), size.h.roundToInt().coerceAtLeast(1), false)
                if (page.turns == 0) image else {
                    val matrix = android.graphics.Matrix().apply { postRotate(90f * page.turns) }
                    Bitmap.createBitmap(image, 0, 0, image.width, image.height, matrix, true).also {
                        if (it !== image) image.recycle()
                    }
                }
            }.getOrNull()?.also { thumbnails.put(key, it) }
            runOnUiThread { if (!isDestroyed && view.tag == key && bitmap != null) view.setImageBitmap(bitmap) }
        }
    }

    private fun notesPanel(panel: LinearLayout) {
        val page = pages.getOrNull(selected)
        panel.addView(label("Note on selected page"))
        if (page == null) {
            panel.addView(label("Select a page on the paper or in Jobs."))
            return
        }
        val input = EditText(this).apply {
            setText(if (draftPage === page) noteDraft ?: page.note else page.note)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {
                    draftPage = page
                    noteDraft = text?.toString()
                }
                override fun afterTextChanged(text: android.text.Editable?) = Unit
            })
            filters = arrayOf(InputFilter.LengthFilter(120))
        }
        panel.addView(input)
        row(panel, "Apply note") {
            val note = input.text.toString().replace('\n', ' ').trim()
            (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                .hideSoftInputFromWindow(input.windowToken, 0)
            draftPage = null
            noteDraft = null
            edit(selected) { it.copy(note = note) }
        }
    }

    private fun readable(value: String) = value.lowercase().replaceFirstChar { it.uppercase() }

    private fun choose(title: String, entries: List<String>, position: Int = -1, action: (Int) -> Unit) {
        AlertDialog.Builder(this).setTitle(title).setSingleChoiceItems(entries.toTypedArray(), position) { dialog, choice ->
            dialog.dismiss()
            action(choice)
        }.setNegativeButton("Cancel", null).show()
    }

    private fun chooseGrid(back: Boolean) {
        val grids = (1..4).flatMap { columns -> (1..4).map { rows -> Grid(columns, rows) } }
        choose(if (back) "Back grid" else "Front grid", grids.map { "${it.columns} × ${it.rows}" },
            grids.indexOf(if (back) options.back else options.front)) {
            change(if (back) options.copy(back = grids[it]) else options.copy(front = grids[it]))
        }
    }

    private fun change(new: Options) {
        options = new
        prefs.edit().putInt("mode", new.mode.ordinal).putInt("paper", new.paper.ordinal)
            .putInt("orientation", new.orientation.ordinal).putBoolean("duplex", new.duplex)
            .putBoolean("shortEdge", new.shortEdge).putInt("frontColumns", new.front.columns)
            .putInt("frontRows", new.front.rows).putInt("backColumns", new.back.columns)
            .putInt("backRows", new.back.rows).apply()
        rebuild(focus = true)
    }

    private fun mainMenu(anchor: View) = popup(anchor, listOf(
        "Add files…" to { open() }, "Open print snapshot…" to { open(true) },
        "Enable NicePrint printer…" to { captureSettings() },
        "Printers…" to { printerMenu() }, "Print queue" to { printQueue() },
        "Check for updates…" to { checkUpdates() },
        "Recent Prints" to { recent() }, "Save editable snapshot" to { manualSnapshot() },
        "Fill selected page" to { edit(selected) { it.copy(placement = full()) } },
        "Fill this side" to { fillSide() },
        "Reset selected page size" to { edit(selected) { it.copy(placement = null) } },
        "Undo page removal" to { undo() },
        (if (paper.panOnly) "Select and resize page" else "Hand tool — pan") to {
            paper.panOnly = !paper.panOnly
            paper.invalidate()
        },
        "Clear job" to { clear() }
    ))

    private fun exportMenu(anchor: View) = popup(anchor, listOf(
        "Save as PDF…" to { export(false) }, "Save visible sheet as PNG…" to { export(true) }
    ))

    private fun popup(anchor: View, items: List<Pair<String, () -> Unit>>) {
        PopupMenu(this, anchor).apply {
            items.forEachIndexed { index, item -> menu.add(0, index, index, item.first) }
            setOnMenuItemClickListener { items[it.itemId].second(); true }
            show()
        }
    }

    private fun pageMenu(page: Int) {
        select(page, true)
        val actions = listOf(
            "Rotate left" to { edit(page) { it.copy(turns = (it.turns + 3) % 4, placement = null) } },
            "Rotate right" to { edit(page) { it.copy(turns = (it.turns + 1) % 4, placement = null) } },
            "Move left on this side" to { swapDirection(page, -1, 0) },
            "Move right on this side" to { swapDirection(page, 1, 0) },
            "Move up on this side" to { swapDirection(page, 0, -1) },
            "Move down on this side" to { swapDirection(page, 0, 1) },
            "Move earlier in job" to { swap(page, page - 1) },
            "Move later in job" to { swap(page, page + 1) },
            "Fill selected page" to { edit(page) { it.copy(placement = full()) } },
            "Reset page size" to { edit(page) { it.copy(placement = null) } },
            "Edit note" to { tab = 2; panelOpen = true; arrange() },
            "Repeat page" to { duplicate(page) },
            "Remove from job" to { remove(page) }
        )
        AlertDialog.Builder(this).setTitle(pages[page].name).setItems(actions.map { it.first }.toTypedArray()) { _, selection ->
            actions[selection].second()
        }.setNegativeButton("Cancel", null).show()
    }

    private fun full() = Box(0f, 0f, 1f, 1f)
    private fun fillSide() {
        if (job.layout.sideCount == 0 || options.mode == Mode.BYPASS) return
        val current = job.layout.indexes(index).toSet()
        pages = pages.mapIndexed { position, page -> if (position in current) page.copy(placement = full()) else page }
        rebuild()
    }

    private fun swapDirection(page: Int, dx: Int, dy: Int) {
        val side = job.layout.plan(job.layout.sideOf(page))
        val source = side.slots.first { it.index == page }.box
        val target = side.slots.filter { it.index >= 0 && it.index != page }.filter {
            if (dx != 0) it.box.y == source.y && (it.box.x - source.x) * dx > 0
            else it.box.x == source.x && (it.box.y - source.y) * dy > 0
        }.minByOrNull { kotlin.math.abs(it.box.x - source.x) + kotlin.math.abs(it.box.y - source.y) }
        target?.let { swap(page, it.index) }
    }

    private fun swap(a: Int, b: Int) {
        if (a !in pages.indices || b !in pages.indices) return
        pages = pages.toMutableList().apply { this[a] = pages[b]; this[b] = pages[a] }
        removed = null
        selected = b
        rebuild(focus = true)
    }

    private fun edit(page: Int, block: (Page) -> Page) {
        if (page !in pages.indices) return
        pages = pages.toMutableList().apply { this[page] = block(this[page]) }
        rebuild()
    }

    private fun remove(page: Int) {
        removed = page to pages[page]
        pages = pages.toMutableList().apply { removeAt(page) }
        selected = -1
        rebuild()
        showStatus("Page removed. Use Menu → Undo page removal.")
    }

    private fun duplicate(page: Int) {
        pages = pages.toMutableList().apply { add(page + 1, pages[page]) }
        selected = page + 1
        removed = null
        rebuild(focus = true)
    }

    private fun undo() {
        val (position, page) = removed ?: return showStatus("No page removal to undo")
        pages = pages.toMutableList().apply { add(position, page) }
        selected = position
        removed = null
        rebuild(focus = true)
    }

    private fun clear() {
        if (pages.isEmpty() || busy) return
        AlertDialog.Builder(this).setTitle("Clear this print job?").setNegativeButton("Cancel", null)
            .setPositiveButton("Clear") { _, _ ->
                pages = emptyList()
                selected = -1
                removed = null
                rebuild()
                showStatus("Ready")
            }.show()
    }

    private fun select(page: Int, jump: Boolean) {
        if (page !in pages.indices) return
        selected = page
        if (jump) index = job.layout.sideOf(page)
        if (jump) render() else refreshSelection()
        if (tab != 0) refreshPanel()
    }

    private fun rebuild(focus: Boolean = false, persist: Boolean = true) {
        job = Job(pages, options, copies)
        previews.evictAll()
        if (focus && selected in pages.indices) index = job.layout.sideOf(selected)
        index = index.coerceIn(0, (job.layout.sideCount - 1).coerceAtLeast(0))
        refreshPanel()
        render()
        if (persist) persistWorkspace()
    }

    private fun moveSide(direction: Int) {
        val next = (index + direction).coerceIn(0, (job.layout.sideCount - 1).coerceAtLeast(0))
        if (next != index) {
            index = next
            selected = -1
            render()
        }
    }

    private fun refreshSelection() {
        val slot = paper.slots.firstOrNull { it.index >= 0 && it.index == selected }
        paper.selection = slot?.let {
            val page = pages.getOrNull(it.index) ?: return@let null
            if (options.mode == Mode.BYPASS) return@let null
            val reserved = if (options.tags || page.note.isNotBlank()) 14f else 0f
            val area = it.box.copy(h = (it.box.h - reserved).coerceAtLeast(1f))
            PaperView.Selection(it.index, area, contentBox(page, it.box, options))
        }
        paper.invalidate()
    }

    private fun render() {
        previewTask?.cancel(true)
        prefetchTask?.cancel(true)
        val generation = ++renderGeneration
        val request = job
        val requested = index
        updateFooter()
        if (request.layout.sideCount == 0) {
            paper.selection = null
            paper.show(null)
            return
        }
        val profile = printerProfile.takeIf { directOutput }
        val paperSource = tray
        val display = plannedSide(request, requested, profile, paperSource)
        previews.get(requested)?.let {
            paper.show(it, display.size, display.slots)
            refreshSelection()
            prefetch(request, requested, generation, profile, paperSource)
            return
        }
        paper.selection = null
        paper.slots = emptyList()
        paper.invalidate()
        previewTask = rendering.submit {
            try {
                val image = previewBitmap(request, display)
                runOnUiThread {
                    if (generation == renderGeneration && !isDestroyed) {
                        previews.put(requested, image)
                        paper.show(image, display.size, display.slots)
                        refreshSelection()
                        prefetch(request, requested, generation, profile, paperSource)
                    } else image.recycle()
                }
            } catch (error: Exception) {
                runOnUiThread { if (generation == renderGeneration && !isDestroyed) showStatus(error.message ?: "Could not render side") }
            }
        }
    }

    private fun prefetch(request: Job, visible: Int, generation: Int, profile: IppProfile?, source: String?) {
        val candidates = listOf(visible + 1, visible - 1).filter {
            it in 0 until request.layout.sideCount && previews.get(it) == null
        }
        if (candidates.isEmpty()) return
        prefetchTask = rendering.submit {
            for (side in candidates) {
                if (Thread.currentThread().isInterrupted) break
                val image = runCatching { previewBitmap(request, plannedSide(request, side, profile, source)) }.getOrNull()
                    ?: continue
                runOnUiThread {
                    if (!isDestroyed && generation == renderGeneration) previews.put(side, image) else image.recycle()
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (currentFocus !is EditText) {
            when (keyCode) {
                android.view.KeyEvent.KEYCODE_PAGE_UP -> { moveSide(-1); return true }
                android.view.KeyEvent.KEYCODE_PAGE_DOWN -> { moveSide(1); return true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun showStatus(text: String) {
        currentStatus = text
        updateFooter()
    }

    private fun updateFooter() {
        if (!::summary.isInitialized) return
        val sides = job.layout.sideCount
        val sheets = if (options.usesDuplex) (sides + 1) / 2 else sides
        summary.text = "Paper: ${options.paper.name}   ·   Zoom: ${(paper.zoom * 100).toInt()}%   ·   Sheets: $sheets   ·   Side: ${if (sides == 0) 0 else index + 1}/$sides"
        status.text = currentStatus
    }

    private fun open(snapshot: Boolean = false) {
        if (busy) return
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            if (!snapshot) {
                putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/pdf", "image/*"))
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
        }
        startActivityForResult(intent, if (snapshot) OPEN_SNAPSHOT else OPEN_FILES)
    }

    private fun receive(intent: Intent) {
        if (intent.type == SNAPSHOT_MIME_TYPE && intent.action == Intent.ACTION_SEND) {
            sharedUris(intent).firstOrNull()?.let(::openSnapshot)
            return
        }
        when (intent.action) {
            Intent.ACTION_VIEW -> intent.data?.let {
                if (intent.type == SNAPSHOT_MIME_TYPE) openSnapshot(it) else enqueue(listOf(it))
            }
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> enqueue(sharedUris(intent))
        }
    }

    @Suppress("DEPRECATION")
    private fun sharedUris(intent: Intent): List<Uri> {
        val clip = clipUris(intent.clipData)
        if (clip.isNotEmpty()) return clip
        return if (intent.action == Intent.ACTION_SEND_MULTIPLE)
            intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM).orEmpty()
        else listOfNotNull(intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM))
    }

    private fun clipUris(data: ClipData?): List<Uri> =
        if (data == null) emptyList() else (0 until data.itemCount).mapNotNull { data.getItemAt(it).uri }

    private fun enqueue(uris: List<Uri>) {
        pendingImports.addAll(uris)
        processImports()
    }

    private fun processImports() {
        if (busy || pendingImports.isEmpty()) return
        val uris = List(pendingImports.size) { pendingImports.removeFirst() }
        showStatus("Opening documents…")
        busy = true
        disk.execute {
            val added = mutableListOf<Page>()
            val failures = mutableListOf<String>()
            for (uri in uris) {
                try { added += importPages(contentResolver, uri, workspace) }
                catch (error: Exception) { failures += error.message ?: "Unknown import error" }
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                busy = false
                if (added.isNotEmpty()) {
                    pages = pages + added
                    removed = null
                    rebuild()
                }
                showStatus(if (failures.isEmpty()) "Added ${added.size} pages" else
                    "Added ${added.size} pages. ${failures.size} failed: ${failures.first()}")
                nextTask()
            }
        }
    }

    private fun openSnapshot(uri: Uri) {
        confirmReplace {
            work("Opening print snapshot…", {
                val temporary = File(workspace, UUID.randomUUID().toString() + ".niceprint")
                try {
                    checkNotNull(contentResolver.openInputStream(uri)).use { input ->
                        temporary.outputStream().buffered().use { copyDocument(input, it) }
                    }
                    Snapshots.load(temporary, workspace)
                } finally { temporary.delete() }
            }, ::applySnapshot)
        }
    }

    private fun confirmReplace(action: () -> Unit) {
        if (pages.isEmpty()) action()
        else AlertDialog.Builder(this).setTitle("Replace the current print job?")
            .setMessage("Opening this snapshot replaces the open pages and edits.")
            .setNegativeButton("Cancel", null).setPositiveButton("Open") { _, _ -> action() }.show()
    }

    private fun applySnapshot(snapshot: Job) {
        pages = snapshot.pages
        options = snapshot.options
        copies = snapshot.copies
        selected = -1
        removed = null
        index = 0
        rebuild()
        showStatus("Editable snapshot opened")
    }

    private fun recent() {
        work("Loading recent prints…", {
            history.listFiles { file -> file.extension == "niceprint" }.orEmpty()
                .sortedByDescending(File::lastModified).take(40).map { it to Snapshots.thumbnail(it) }
        }) { entries ->
            showStatus("Ready")
            if (entries.isEmpty()) {
                AlertDialog.Builder(this).setTitle("Recent Prints").setMessage("No saved snapshots").setPositiveButton("OK", null).show()
                return@work
            }
            val list = ListView(this)
            list.adapter = object : BaseAdapter() {
                override fun getCount() = entries.size
                override fun getItem(position: Int) = entries[position]
                override fun getItemId(position: Int) = position.toLong()
                override fun getView(position: Int, view: View?, parent: android.view.ViewGroup): View {
                    val (file, bitmap) = getItem(position)
                    return LinearLayout(this@MainActivity).apply {
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(8), dp(4), dp(8), dp(4))
                        addView(ImageView(context).apply { setImageBitmap(bitmap) }, LinearLayout.LayoutParams(dp(52), dp(62)))
                        addView(label(file.nameWithoutExtension, 12f), LinearLayout.LayoutParams(0, -2, 1f))
                    }
                }
            }
            val dialog = AlertDialog.Builder(this).setTitle("Recent Prints").setView(list).setNegativeButton("Close", null).create()
            list.setOnItemClickListener { _, _, position, _ ->
                val file = entries[position].first
                dialog.dismiss()
                choose("Print snapshot", listOf("Open editable snapshot", "Export .niceprint file")) {
                    if (it == 0) confirmReplace { work("Opening snapshot…", { Snapshots.load(file, workspace) }, ::applySnapshot) }
                    else {
                        snapshotToExport = file
                        makeFile(SNAPSHOT_MIME_TYPE, file.name, EXPORT_SNAPSHOT)
                    }
                }
            }
            dialog.show()
        }
    }

    private fun saveSnapshot(request: Job, firstSide: Side = request.layout.plan(0),
                             destination: String? = null, paperSource: String? = null): File =
        Snapshots.save(request, history, firstSide, destination, paperSource).also { SnapshotProvider.invalidate(this) }

    private fun manualSnapshot() {
        if (pages.isEmpty()) return showStatus("Add files to save a snapshot")
        val request = job
        work("Saving editable snapshot…", { saveSnapshot(request) }) { showStatus("Snapshot saved in Recent Prints") }
    }

    private fun print() {
        if (pages.isEmpty() || busy) return showStatus(if (busy) "Wait for the current operation" else "Add files to print")
        if (directOutput) {
            submitDirect()
            return
        }
        submitAndroid(job)
    }

    private fun submitAndroid(submission: Job) {
        val manager = getSystemService(PrintManager::class.java)
        if (manager == null) return showStatus("Android printing is unavailable")
        try {
            val adapter = Printer(submission, disk)
            val print = manager.print("NicePrint", adapter, printDefaults(submission))
            watchPrint(print, submission, adapter)
        } catch (error: Exception) {
            showStatus(error.message ?: "Could not start Android printing")
        }
    }

    private fun checkUpdates() {
        val updates = Updates(this)
        if (updates.isDebugBuild) return showStatus("In-app updates are available in signed releases.")
        work("Checking GitHub releases…", updates::latest) { release ->
            if (release == null) return@work showStatus("NicePrint is up to date.")
            showStatus("Update ${release.tag} is available.")
            val size = android.text.format.Formatter.formatShortFileSize(this, release.apkSize)
            AlertDialog.Builder(this).setTitle("NicePrint ${release.tag}")
                .setMessage(listOf(size, release.notes).filter(String::isNotBlank).joinToString("\n\n"))
                .setNegativeButton("Later", null).setPositiveButton("Download") { _, _ ->
                    work("Downloading and verifying update…", { updates.download(release) }) {
                        showStatus("Update verified.")
                        askToInstall()
                    }
                }.show()
        }
    }

    private fun askToInstall() {
        if (!packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(this).setTitle("Allow NicePrint to install updates?")
                .setMessage("Android must allow installation from NicePrint. Return here to install the verified release.")
                .setNegativeButton("Later", null).setPositiveButton("Open settings") { _, _ ->
                    startActivityForResult(Intent(android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")), INSTALL_PERMISSION)
                }.show()
            return
        }
        work("Preparing update…", { Updates(this).verifyStaged() }) {
            persistWorkspace()
            val uri = Updates.updateUri(this)
            val installer = Intent(Intent.ACTION_VIEW).setDataAndType(uri, APK_TYPE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            runCatching { startActivity(installer) }.onFailure { showStatus("The Android installer could not be opened.") }
        }
    }

    private fun printerMenu() {
        val saved = prefs.getString("printerAddress", null)
        val items = mutableListOf<Pair<String, () -> Unit>>(
            "Android print dialog" to {
                directOutput = false
                prefs.edit().putBoolean("directPrinter", false).apply()
                rebuild()
            },
            "Connect to a network printer…" to { configurePrinter() }
        )
        if (saved != null) items += "Refresh saved printer" to { connectPrinter(saved) }
        items += "Android printing settings" to { openPrintSettings() }
        choose("Printer", items.map { it.first }) { items[it].second() }
    }

    private fun configurePrinter() {
        val input = EditText(this).apply {
            setSingleLine()
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
            hint = "ipp://192.168.1.25/ipp/print"
            setText(prefs.getString("printerAddress", ""))
        }
        AlertDialog.Builder(this).setTitle("Network printer").setView(input)
            .setMessage("Enter the printer’s IPP or IPPS address.")
            .setNegativeButton("Cancel", null).setPositiveButton("Connect") { _, _ ->
                connectPrinter(input.text.toString())
            }.show()
    }

    private fun connectPrinter(address: String, ready: (() -> Unit)? = null) {
        work("Checking printer capabilities…", {
            val target = IppClient(address)
            target to target.info()
        }) { (target, profile) ->
            printer = target
            printerProfile = profile
            directOutput = true
            val key = "tray:" + target.endpoint.toASCIIString()
            val saved = prefs.getString(key, null)
            tray = saved?.takeIf(profile.trays::contains)
            prefs.edit().putString("printerAddress", target.endpoint.toASCIIString()).putBoolean("directPrinter", true).apply()
            rebuild()
            showStatus(when {
                saved != null && tray == null -> "Saved paper source is unavailable. Using printer default."
                "application/pdf" !in profile.formats && profile.raster(options) == null -> "${profile.name} requires Android printing for documents."
                else -> "${profile.name} · ${profile.status}"
            })
            ready?.invoke()
        }
    }

    private fun chooseTray() {
        val target = printer ?: return
        val profile = printerProfile ?: return
        val sources = listOf("Printer default") + profile.trays
        choose("Paper source", sources, (profile.trays.indexOf(tray) + 1)) {
            tray = if (it == 0) null else profile.trays[it - 1]
            prefs.edit().putString("tray:" + target.endpoint.toASCIIString(), tray).apply()
            rebuild()
        }
    }

    private fun plannedSide(request: Job, side: Int, profile: IppProfile?, source: String?): Side =
        request.layout.plan(side, mediaMargins = profile?.media(request.options.paper, source)?.let { media ->
            { landscape -> media.printable(landscape) }
        })

    private fun submitDirect() {
        val target = printer
        val profile = printerProfile
        if (target == null || profile == null) {
            val saved = prefs.getString("printerAddress", null)
            if (saved == null) configurePrinter() else connectPrinter(saved) { submitDirect() }
            return
        }
        if ("application/pdf" !in profile.formats && profile.raster(options) == null) {
            AlertDialog.Builder(this).setTitle(profile.name)
                .setMessage("This printer needs the Android print service to convert PDF output.")
                .setNegativeButton("Cancel", null).setPositiveButton("Android Print") { _, _ ->
                    submitAndroid(job)
                }.show()
            return
        }
        val request = job
        val source = tray
        AlertDialog.Builder(this).setTitle("Print on ${profile.name}?")
            .setMessage("${request.layout.sideCount} sides · ${request.copies} copies · ${source ?: "Printer default"}")
            .setNegativeButton("Cancel", null).setPositiveButton("Print") { _, _ ->
                work("Sending print job…", {
                    val current = target.info()
                    val raster = if ("application/pdf" in current.formats) null else
                        current.raster(request.options) ?: error("Use Android printing for this printer and layout.")
                    val file = File.createTempFile("ipp-", if (raster == null) ".pdf" else ".pwg", cacheDir)
                    try {
                        file.outputStream().buffered().use { output ->
                            val plan: (Int) -> Side = { plannedSide(request, it, current, source) }
                            if (raster == null) writePdf(request, output, (0 until request.layout.sideCount).asSequence(), plan)
                            else PwgRaster.write(request, raster, output, plan)
                        }
                        val id = target.print(file, request, current, source, if (raster == null) "application/pdf" else "image/pwg-raster")
                        if (id != null) prefs.edit().putBoolean("ippJob:${target.endpoint}:$id", true).apply()
                        id to runCatching {
                            saveSnapshot(request, plannedSide(request, 0, current, source), current.name, source)
                        }.isSuccess
                    } finally {
                        file.delete()
                    }
                }) { (id, saved) ->
                    val number = id?.let { " #$it" }.orEmpty()
                    showStatus("Print job$number submitted. " + if (saved) "Snapshot saved." else "Snapshot could not be saved.")
                }
            }.show()
    }

    private fun printerMaintenance(anchor: View) {
        val profile = printerProfile
        val address = profile?.web ?: printer?.endpoint?.let {
            java.net.URI(if (it.scheme == "ipps") "https" else "http", null, it.host, -1, "/", null, null).toString()
        }
        val actions = mutableListOf<Pair<String, () -> Unit>>("Android printing settings" to { openPrintSettings() })
        if (address != null) actions.add(0, "Open printer web controls" to {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address))) }
                .onFailure { showStatus("No browser is available to open printer controls.") }
        })
        popup(anchor, actions)
    }

    private fun openPrintSettings() {
        runCatching { startActivity(Intent(android.provider.Settings.ACTION_PRINT_SETTINGS)) }
            .onFailure { showStatus("Open Printing in Android Settings.") }
    }

    private fun printQueue() {
        val target = printer.takeIf { directOutput }
        if (target != null) {
            work("Loading printer queue…", target::jobs) { jobs ->
                showStatus("Ready")
                if (jobs.isEmpty()) return@work emptyQueue()
                choose("Printer queue", jobs.map { "#${it.id} · ${it.name} · ${it.status}" }) { index ->
                    val item = jobs[index]
                    val ours = prefs.getBoolean("ippJob:${target.endpoint}:${item.id}", false) && item.name == "NicePrint"
                    if (item.active && ours) confirmCancel { work("Cancelling print job…", { target.cancel(item.id) }) {
                        showStatus("Cancel request sent.")
                    } }
                }
            }
            return
        }
        val jobs = getSystemService(PrintManager::class.java)?.printJobs.orEmpty()
        if (jobs.isEmpty()) return emptyQueue()
        choose("Android print queue", jobs.map {
            it.info.label + " · " + when {
                it.isCompleted -> "Completed"; it.isCancelled -> "Cancelled"; it.isFailed -> "Failed"
                it.isBlocked -> "Blocked"; it.isStarted -> "Printing"; it.isQueued -> "Queued"; else -> "Preparing"
            }
        }) { position ->
            val entry = jobs[position]
            if (entry.isQueued || entry.isStarted || entry.isBlocked) confirmCancel { entry.cancel(); showStatus("Cancel request sent.") }
        }
    }

    private fun emptyQueue() {
        AlertDialog.Builder(this).setTitle("Print queue").setMessage("No print jobs.")
            .setPositiveButton("OK", null).show()
    }

    private fun confirmCancel(action: () -> Unit) {
        AlertDialog.Builder(this).setTitle("Cancel this print job?")
            .setNegativeButton("Keep", null).setPositiveButton("Cancel job") { _, _ -> action() }.show()
    }

    private fun watchPrint(print: PrintJob, request: Job, adapter: Printer, remaining: Int = 600) {
        if (isDestroyed || remaining <= 0) return
        if (print.isCancelled || print.isFailed) return
        if (print.isQueued || print.isStarted || print.isCompleted || print.isBlocked) {
            val id = print.id ?: return
            val info = print.info
            val actualCopies = info.copies.coerceIn(1, 99)
            val attributes = info.attributes
            val destination = info.printerId?.localId
            if (backgroundPrints.add(id)) disk.execute {
                val result = runCatching {
                    saveSnapshot(observedPrintJob(request, attributes, actualCopies), adapter.plan(0, attributes), destination)
                }
                runOnUiThread {
                    if (!isDestroyed) showStatus(if (result.isSuccess) "Print submitted. Snapshot saved."
                        else "Print submitted. Snapshot could not be saved.")
                }
            }
            return
        }
        paper.postDelayed({ watchPrint(print, request, adapter, remaining - 1) }, 750)
    }

    private fun export(png: Boolean) {
        if (pages.isEmpty() || busy) return showStatus(if (busy) "Wait for the current operation" else "Add files to export")
        exportJob = job
        sideToExport = index
        if (png) makeFile("image/png", "NicePrint-side-${index + 1}.png", EXPORT_PNG)
        else makeFile("application/pdf", "NicePrint.pdf", EXPORT_PDF)
    }

    private fun makeFile(mime: String, name: String, code: Int) {
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            type = mime
            addCategory(Intent.CATEGORY_OPENABLE)
            putExtra(Intent.EXTRA_TITLE, name)
        }, code)
    }

    @Deprecated("Uses the system document picker result API")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        if (request == INSTALL_PERMISSION) {
            if (packageManager.canRequestPackageInstalls()) askToInstall()
            return
        }
        if (result != RESULT_OK) return
        val uri = data?.data
        when (request) {
            OPEN_FILES -> enqueue(clipUris(data?.clipData).ifEmpty { listOfNotNull(uri) })
            OPEN_SNAPSHOT -> uri?.let(::openSnapshot)
            EXPORT_PDF, EXPORT_PNG -> {
                val export = exportJob ?: return
                val selectedSide = sideToExport
                exportJob = null
                if (uri != null) afterPicker {
                    work("Writing export…", {
                        val temporary = File.createTempFile("export-", ".tmp", cacheDir)
                        try {
                            temporary.outputStream().use { output ->
                                if (request == EXPORT_PDF) writePdf(export, output,
                                    (0 until export.layout.sideCount).asSequence().let { sides ->
                                        (1..export.copies).asSequence().flatMap { sides }
                                    }, { export.layout.plan(it) })
                                else {
                                    val image = previewBitmap(export, export.layout.plan(selectedSide))
                                    try { check(image.compress(Bitmap.CompressFormat.PNG, 100, output)) }
                                    finally { image.recycle() }
                                }
                            }
                            checkNotNull(contentResolver.openOutputStream(uri, "wt")).use { destination ->
                                temporary.inputStream().use { it.copyTo(destination) }
                            }
                            if (request == EXPORT_PDF) runCatching { saveSnapshot(export) }.isSuccess else false
                        } finally { temporary.delete() }
                    }) { saved -> showStatus(if (saved) "PDF exported. Snapshot saved." else if (request == EXPORT_PDF)
                        "PDF exported. Snapshot could not be saved." else "Sheet image exported") }
                }
            }
            EXPORT_SNAPSHOT -> {
                val file = snapshotToExport ?: return
                snapshotToExport = null
                if (uri != null) afterPicker {
                    work("Exporting snapshot…", {
                        checkNotNull(contentResolver.openOutputStream(uri, "wt")).use { output ->
                            file.inputStream().use { it.copyTo(output) }
                        }
                    }) { showStatus("Snapshot exported") }
                }
            }
        }
    }

    private fun afterPicker(action: () -> Unit) {
        if (busy) waitingExport = action else action()
    }

    private fun <T> work(message: String, task: () -> T, success: (T) -> Unit) {
        if (busy) return showStatus("Wait for the current operation")
        busy = true
        showStatus(message)
        disk.execute {
            val result = runCatching(task)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                busy = false
                result.fold(success) { showStatus(it.message ?: "Operation failed") }
                nextTask()
            }
        }
    }

    private fun persistWorkspace(accepted: List<Capture> = emptyList()) {
        val state = WorkspaceState(job, index, selected, paper.zoom, tab)
        disk.execute {
            runCatching {
                workspaceStore.save(state)
                accepted.forEach {
                    val done = File(it.marker.parentFile, it.marker.nameWithoutExtension + ".done")
                    if (it.marker.exists()) check(it.marker.renameTo(done)) { "Could not acknowledge captured document." }
                }
            }.onFailure {
                runOnUiThread { if (!isDestroyed) showStatus("Could not save the active workspace.") }
            }
        }
    }

    private fun checkCapture() {
        capturePending = true
        if (!busy) processCapturedJobs()
    }

    private fun processCapturedJobs() {
        if (!capturePending || busy || isDestroyed || paper.adjustingPage) return
        capturePending = false
        busy = true
        val existing = pages.map(Page::file).toHashSet()
        disk.execute {
            val incoming = captureInbox.pending().map { capture ->
                capture to if (capture.pdf in existing) Result.success(emptyList())
                    else runCatching { openPages(capture.pdf, capture.title) }
            }
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                busy = false
                if (paper.adjustingPage) {
                    capturePending = true
                    return@runOnUiThread
                }
                val accepted = incoming.filter { it.second.isSuccess }
                val received = accepted.flatMap { it.second.getOrThrow() }
                if (received.isNotEmpty()) {
                    pages = pages + received
                    removed = null
                    rebuild(persist = false)
                    showStatus("Captured ${received.size} pages")
                }
                if (accepted.isNotEmpty()) persistWorkspace(accepted.map { it.first })
                if (incoming.size != accepted.size) showStatus("A captured PDF could not be opened.")
                (getSystemService(android.app.NotificationManager::class.java))
                    .cancel(CaptureInbox.NOTIFICATION_ID)
                nextTask()
            }
        }
    }

    private fun captureSettings() {
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 90)
        }
        AlertDialog.Builder(this).setTitle("Enable NicePrint printer")
            .setMessage("In Android Printing settings, enable the NicePrint service. Then select NicePrint in another app’s Print dialog.")
            .setNegativeButton("Cancel", null).setPositiveButton("Open settings") { _, _ ->
                runCatching { startActivity(Intent(android.provider.Settings.ACTION_PRINT_SETTINGS)) }
                    .onFailure { showStatus("Open Printing in Android Settings to enable NicePrint.") }
            }.show()
    }

    private fun nextTask() {
        val action = waitingExport
        waitingExport = null
        if (action != null) action()
        else if (pendingImports.isNotEmpty()) processImports()
        else processCapturedJobs()
    }

    companion object {
        private const val OPEN_FILES = 1
        private const val OPEN_SNAPSHOT = 2
        private const val EXPORT_PDF = 3
        private const val EXPORT_PNG = 4
        private const val EXPORT_SNAPSHOT = 5
        private const val INSTALL_PERMISSION = 91
    }
}

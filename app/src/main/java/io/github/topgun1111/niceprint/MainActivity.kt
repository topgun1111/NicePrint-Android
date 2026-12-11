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
    private data class RetainedEditor(
        val session: EditorSession, val job: Job, val side: Int, val selection: Int, val tab: Int,
        val panelOpen: Boolean, val zoom: Float, val removed: Pair<Int, Page>?, val draftPage: Page?, val noteDraft: String?
    )
    private lateinit var session: EditorSession
    private val workspace get() = session.files
    private var editorClosing = false
    private val captureInbox by lazy { CaptureInbox(this) }
    private var capturePending = false
    private val captureReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: Intent?) = checkCapture()
    }
    private val history by lazy { SnapshotStorage(this) }
    private val prefs by lazy { getSharedPreferences("layout", MODE_PRIVATE) }
    private val pcDiscovery by lazy { PcPrinterDiscovery(applicationContext) }
    private lateinit var paper: PaperView
    private lateinit var previewPane: LinearLayout
    private lateinit var rotateLeft: TextView
    private lateinit var rotateRight: TextView
    private lateinit var rotationHint: TextView
    private val moveButtons = linkedMapOf<Pair<Int, Int>, TextView>()
    private lateinit var stretchButton: TextView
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
    private var snapshotToExport: SnapshotStorage.Entry? = null
    private var pendingImports = ArrayDeque<Uri>()
    private var wide = false
    private var printer: IppClient? = null
    private var printerProfile: IppProfile? = null
    private var tray: String? = null
    private var outputRoute = ""
    private val directOutput get() = outputRoute == "wifi"
    private var pc: PcPrint? = null
    private var pcProfile: PcPrinter? = null
    private var pcTray: String? = null
    private val printerQueries = Executors.newSingleThreadExecutor()
    private val lanSearch = Executors.newFixedThreadPool(4)
    private var finding: AlertDialog? = null
    private var snapshotGallery: SnapshotGallery? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        @Suppress("DEPRECATION")
        val retained = lastNonConfigurationInstance as? RetainedEditor
        session = retained?.session ?: EditorSession(this)
        options = retained?.job?.options ?: Options(
            mode = Mode.entries.getOrElse(prefs.getInt("mode", 1)) { Mode.ONE },
            paper = Paper.entries.getOrElse(prefs.getInt("paper", 0)) { Paper.A4 },
            orientation = Orientation.entries.getOrElse(prefs.getInt("orientation", 0)) { Orientation.AUTO },
            duplex = prefs.getBoolean("duplex", false),
            shortEdge = prefs.getBoolean("shortEdge", false),
            front = Grid(prefs.getInt("frontColumns", 2), prefs.getInt("frontRows", 1)),
            back = Grid(prefs.getInt("backColumns", 1), prefs.getInt("backRows", 1))
        )
        if (retained != null) {
            pages = retained.job.pages
            copies = retained.job.copies
            index = retained.side
            selected = retained.selection
            tab = retained.tab
            panelOpen = retained.panelOpen
            removed = retained.removed
            draftPage = retained.draftPage
            noteDraft = retained.noteDraft
        }
        job = Job(pages, options, copies)
        outputRoute = prefs.getString("outputRoute", null)
            ?: if (prefs.getString("printerAddress", null) != null) "wifi" else ""
        createUi()
        if (retained != null) {
            paper.setZoom(retained.zoom)
            render()
        } else {
            disk.execute { EditorSession.cleanPreviousWorkspace(this) }
        }
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, ::closeEditor)
        }
        if (state == null) receive(intent)
        if (state == null && intent.action == Intent.ACTION_MAIN && !history.hasAccess && !prefs.getBoolean("snapshotFolderPrompted", false)) {
            paper.post {
                if (!isFinishing && !editorClosing) {
                    prefs.edit().putBoolean("snapshotFolderPrompted", true).apply()
                    offerSnapshotFolder()
                }
            }
        }
    }

    @Deprecated("For devices before predictive back")
    override fun onBackPressed() = closeEditor()

    private fun closeEditor() {
        editorClosing = true
        finishAndRemoveTask()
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

    @Deprecated("Retains the in-memory editor through Android configuration changes")
    override fun onRetainNonConfigurationInstance(): Any =
        RetainedEditor(session, job, index, selected, tab, panelOpen, paper.zoom, removed, draftPage, noteDraft)

    override fun onDestroy() {
        previewTask?.cancel(true)
        prefetchTask?.cancel(true)
        thumbnailWorker.shutdownNow()
        rendering.shutdownNow()
        thumbnails.evictAll()
        previews.evictAll()
        finding?.dismiss()
        snapshotGallery?.dismiss()
        lanSearch.shutdownNow()
        printerQueries.shutdownNow()
        if (!isChangingConfigurations) disk.execute { session.close() }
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
        val toolbar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            tag = "Primary editor toolbar"
        }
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
        tool("↻", "Rotate paper") {
            val landscape = job.layout.sideCount > 0 && editorSide(index).size.let { it.w > it.h }
            change(options.copy(orientation = if (landscape) Orientation.PORTRAIT else Orientation.LANDSCAPE))
        }
        tool("□", "Fit whole paper") { paper.setZoom(1f) }
        tool("▧", "Snapshot manager") { recent() }
        rule()
        tool("⚙", "Printer maintenance", ::printerMaintenance)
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
            onPlacement = { page, rect -> place(page, rect) }
            onInteractionFinished = { if (!busy) nextTask() }
        }
        val rotationBar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL or Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.rgb(233, 233, 233))
        }
        fun rotationButton(symbol: String, title: String, direction: Int) = label(symbol, 25f).apply {
            gravity = Gravity.CENTER
            contentDescription = title
            tooltipText = title
            tag = title
            background = selectable()
            isFocusable = true
            setOnClickListener { rotateVisiblePage(direction) }
        }
        rotateLeft = rotationButton("↶", "Rotate selected image left", -1)
        rotateRight = rotationButton("↷", "Rotate selected image right", 1)
        rotationHint = label("Rotate image", 12f).apply { gravity = Gravity.CENTER }
        rotationBar.addView(rotateLeft, LinearLayout.LayoutParams(dp(52), dp(44)))
        rotationBar.addView(rotationHint, LinearLayout.LayoutParams(-2, -1).apply {
            leftMargin = dp(6); rightMargin = dp(6)
        })
        rotationBar.addView(rotateRight, LinearLayout.LayoutParams(dp(52), dp(44)))
        // Separate the move tools from rotation, using the bottom preview margin.
        // This keeps the controls usable even on a narrow folded phone.
        val moveBar = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            setBackgroundColor(Color.rgb(233, 233, 233))
        }
        moveButtons.clear()
        fun moveButton(symbol: String, title: String, dx: Int, dy: Int) {
            val button = label(symbol, 24f).apply {
                gravity = Gravity.CENTER
                contentDescription = title
                tooltipText = title
                tag = title
                background = selectable()
                isFocusable = true
                setOnClickListener { moveVisiblePage(dx, dy) }
            }
            moveButtons[dx to dy] = button
            moveBar.addView(button, LinearLayout.LayoutParams(0, dp(44), 1f))
        }
        moveButton("←", "Move selected image left", -1, 0)
        moveButton("↑", "Move selected image up", 0, -1)
        moveButton("↓", "Move selected image down", 0, 1)
        moveButton("→", "Move selected image right", 1, 0)
        stretchButton = label("↔ Fill", 15f).apply {
            gravity = Gravity.CENTER
            contentDescription = "Stretch selected image to fill"
            tooltipText = "Stretch to fill image slot"
            tag = "Stretch selected image to fill"
            background = selectable()
            isFocusable = true
            setOnClickListener { stretchVisiblePage() }
            setOnLongClickListener {
                visibleTarget()?.let { page -> edit(page) { it.copy(placement = null, fillRestore = null) } }
                true
            }
        }
        moveBar.addView(stretchButton, LinearLayout.LayoutParams(0, dp(44), 1.6f))
        previewPane = column().apply {
            addView(rotationBar, LinearLayout.LayoutParams(-1, dp(44)))
            addView(paper, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(moveBar, LinearLayout.LayoutParams(-1, dp(44)))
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
            middle.addView(previewPane, LinearLayout.LayoutParams(0, -1, 1f))
        } else {
            middle.addView(previewPane, LinearLayout.LayoutParams(-1, 0, if (panelOpen) 2f else 1f))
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
            outputRoute == "pc" -> pcProfile?.label ?: prefs.getString("pcAddress", null) ?: "Windows PC Print"
            directOutput -> profile?.name ?: prefs.getString("printerAddress", null) ?: "Wi-Fi printer"
            else -> "Choose Wi-Fi or PC Print"
        }
        row(panel, "Printer  ·  $output") { printerMenu() }
        if (directOutput && profile != null) {
            row(panel, "Paper source  ·  ${tray ?: "Printer default"}") { chooseTray() }
        }
        if (outputRoute == "pc" && pcProfile != null) {
            row(panel, "Windows printer  ·  ${pcProfile?.selected ?: "Default"}") {
                val windows = pcProfile
                val target = pc
                if (windows != null && target != null) choose("Windows printer", windows.names,
                    windows.names.indexOf(windows.selected)) { connectPc(target.address, windows.names[it], false) }
            }
            row(panel, "Paper source  ·  " + (pcProfile?.trays?.firstOrNull { it.id == pcTray }?.name ?: "Printer default")) { choosePcTray() }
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
                val size = page.geometry.content(Box(0f, 0f, 96f, 120f), Options())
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
        "Open print snapshot…" to { open(true) },
        "Close editor" to { closeEditor() },
        "Enable NicePrint printer…" to { captureSettings() },
        "Printers…" to { printerMenu() }, "Print queue" to { printQueue() },
        "Check for updates…" to { checkUpdates() },
        "Snapshot manager" to { recent() }, "Snapshot storage folder…" to { chooseSnapshotFolder() }, "Save editable snapshot" to { manualSnapshot() },
        "Fill selected page" to { fillPage(selected) },
        "Fill this side" to { fillSide() },
        "Reset selected page size" to { edit(selected) { it.copy(placement = null, fillRestore = null) } },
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
            "Rotate left" to { rotatePage(page, -1) },
            "Rotate right" to { rotatePage(page, 1) },
            "Move left on this side" to { swapDirection(page, -1, 0) },
            "Move right on this side" to { swapDirection(page, 1, 0) },
            "Move up on this side" to { swapDirection(page, 0, -1) },
            "Move down on this side" to { swapDirection(page, 0, 1) },
            "Move earlier in job" to { swap(page, page - 1) },
            "Move later in job" to { swap(page, page + 1) },
            "Fill selected page" to { fillPage(page) },
            "Reset page size" to { edit(page) { it.copy(placement = null, fillRestore = null) } },
            "Edit note" to { tab = 2; panelOpen = true; arrange() },
            "Repeat page" to { duplicate(page) },
            "Remove from job" to { remove(page) }
        )
        AlertDialog.Builder(this).setTitle(pages[page].name).setItems(actions.map { it.first }.toTypedArray()) { _, selection ->
            actions[selection].second()
        }.setNegativeButton("Cancel", null).show()
    }

    private fun fillSide() {
        if (job.layout.sideCount == 0 || options.mode == Mode.BYPASS) return
        val slots = editorSide(index).slots.filter { it.index >= 0 }.associateBy { it.index }
        pages = pages.mapIndexed { position, page ->
            slots[position]?.let { page.filledFrom(it.autoTurn) } ?: page
        }
        rebuild()
    }

    private fun autoTurn(page: Int): Int =
        editorSide(job.layout.sideOf(page)).slots.first { it.index == page }.autoTurn

    private fun place(page: Int, box: Box) {
        if (busy || page !in pages.indices || options.mode == Mode.BYPASS) return
        edit(page) { it.copy(turns = (it.turns + autoTurn(page)) % 4, placement = box, rotationLocked = true, fillRestore = null) }
    }

    private fun visibleTarget(): Int? {
        if (job.layout.sideCount == 0) return null
        val visible = job.layout.indexes(index).filter { it in pages.indices }
        return selected.takeIf { it in visible } ?: visible.singleOrNull()
    }

    private fun fillPage(page: Int) {
        if (busy || page !in pages.indices || options.mode == Mode.BYPASS) return
        val turn = autoTurn(page)
        edit(page) { it.filledFrom(turn) }
    }

    private fun stretchVisiblePage() {
        if (busy || options.mode == Mode.BYPASS) return
        val target = visibleTarget() ?: return showStatus("Tap an image to stretch it to fill.")
        selected = target
        if (pages[target].isFilled) {
            edit(target) { it.restoredFill() }
            showStatus("Previous image size restored")
        } else {
            fillPage(target)
            showStatus("Image stretched to fill its printable slot")
        }
    }

    private fun rotateVisiblePage(turn: Int) {
        if (busy || job.layout.sideCount == 0) return
        val visible = editorSide(index).slots.map { it.index }.filter { it in pages.indices }
        val target = selected.takeIf { it in visible } ?: visible.singleOrNull()
        if (target == null) {
            showStatus("Tap an image on this side, then rotate it.")
            return
        }
        rotatePage(target, turn)
    }

    private fun rotatePage(page: Int, turn: Int) {
        if (busy || page !in pages.indices) return
        val displayedTurn = autoTurn(page)
        pages = pages.toMutableList().apply {
            this[page] = this[page].rotatedFrom(displayedTurn, turn)
        }
        selected = page
        rebuild(focus = true)
        showStatus(if (turn < 0) "Image rotated 90° left" else "Image rotated 90° right")
    }

    private fun updateRotationControls() {
        if (!::rotationHint.isInitialized) return
        val visible = if (job.layout.sideCount == 0) emptyList()
            else job.layout.indexes(index).filter { it in pages.indices }
        val target = selected.takeIf { it in visible } ?: visible.singleOrNull()
        rotationHint.text = when {
            target != null -> "Image " + (target + 1)
            visible.isEmpty() -> "Rotate image"
            else -> "Select an image"
        }
        for (button in listOf(rotateLeft, rotateRight)) {
            button.isEnabled = visible.isNotEmpty()
            button.alpha = if (button.isEnabled) 1f else .35f
        }
        val editable = target != null && options.mode != Mode.BYPASS
        for ((direction, button) in moveButtons) {
            button.isEnabled = editable && target != null &&
                job.layout.swapTarget(target, direction.first, direction.second, planner = ::editorSide) != null
            button.alpha = if (button.isEnabled) 1f else .35f
        }
        stretchButton.isEnabled = editable
        stretchButton.alpha = if (editable) 1f else .35f
        val filled = target?.let { pages[it].isFilled } == true
        stretchButton.text = if (filled) "↔ Restore" else "↔ Fill"
        stretchButton.contentDescription = if (filled) "Restore previous image size" else "Stretch selected image to fill"
        stretchButton.tooltipText = if (filled) "Restore previous size and position" else "Stretch to fill image slot"
    }

    private fun moveVisiblePage(dx: Int, dy: Int) {
        if (busy || job.layout.sideCount == 0) return
        val visible = job.layout.indexes(index).filter { it in pages.indices }
        val target = selected.takeIf { it in visible } ?: visible.singleOrNull()
        if (target == null) {
            showStatus("Tap an image on this side, then use the move arrows.")
            return
        }
        swapDirection(target, dx, dy, acrossSides = true)
    }

    private fun swapDirection(page: Int, dx: Int, dy: Int, acrossSides: Boolean = false) {
        if (busy || page !in pages.indices) return
        if (options.mode == Mode.BYPASS) return
        val target = job.layout.swapTarget(page, dx, dy, acrossSides, ::editorSide)
        val direction = when {
            dx < 0 -> "left"
            dx > 0 -> "right"
            dy < 0 -> "up"
            else -> "down"
        }
        if (target == null) {
            showStatus("No image to swap " + direction + ".")
            return
        }
        val changedSide = job.layout.sideOf(page) != job.layout.sideOf(target)
        swap(page, target)
        showStatus(if (changedSide) "Images swapped between printed sides" else "Image moved " + direction)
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
                draftPage = null
                noteDraft = null
                rebuild()
                thumbnails.evictAll()
                work("Clearing imported copies…", session::clear) { removed ->
                    showStatus(if (removed) "Ready" else "Some temporary copies could not be cleared.")
                }
            }.show()
    }

    private fun select(page: Int, jump: Boolean) {
        if (page !in pages.indices) return
        selected = page
        if (jump) index = job.layout.sideOf(page)
        if (jump) render() else refreshSelection()
        if (tab != 0) refreshPanel()
    }

    private fun rebuild(focus: Boolean = false) {
        job = Job(pages, options, copies)
        previews.evictAll()
        if (focus && selected in pages.indices) index = job.layout.sideOf(selected)
        index = index.coerceIn(0, (job.layout.sideCount - 1).coerceAtLeast(0))
        refreshPanel()
        render()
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
            val area = page.geometry.area(it.box, options)
            PaperView.Selection(it.index, area, page.geometry.content(it.box, options, it.autoTurn))
        }
        paper.invalidate()
        updateRotationControls()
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
        val margin = pcMargins(pcProfile.takeIf { outputRoute == "pc" })
        val display = plannedSide(request, requested, profile, paperSource, margin)
        previews.get(requested)?.let {
            paper.show(it, display.size, display.slots)
            refreshSelection()
            prefetch(request, requested, generation, profile, paperSource, margin)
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
                        prefetch(request, requested, generation, profile, paperSource, margin)
                    } else image.recycle()
                }
            } catch (error: Exception) {
                runOnUiThread { if (generation == renderGeneration && !isDestroyed) showStatus(error.message ?: "Could not render side") }
            }
        }
    }

    private fun prefetch(request: Job, visible: Int, generation: Int, profile: IppProfile?, source: String?, margin: Margins?) {
        val candidates = listOf(visible + 1, visible - 1).filter {
            it in 0 until request.layout.sideCount && previews.get(it) == null
        }
        if (candidates.isEmpty()) return
        prefetchTask = rendering.submit {
            for (side in candidates) {
                if (Thread.currentThread().isInterrupted) break
                val image = runCatching { previewBitmap(request, plannedSide(request, side, profile, source, margin)) }.getOrNull()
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
        updateRotationControls()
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
        if (editorClosing || busy || pendingImports.isEmpty()) return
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
                if (editorClosing || isDestroyed) return@runOnUiThread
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

    private fun offerSnapshotFolder() {
        AlertDialog.Builder(this).setTitle("Save snapshots in Documents/NicePrint")
            .setMessage("Choose the internal storage Documents folder (or its NicePrint subfolder) once. Existing snapshots will be moved after their copies are verified. Until access is granted, snapshots remain safely stored inside NicePrint.")
            .setNegativeButton("Later", null).setPositiveButton("Choose folder") { _, _ -> chooseSnapshotFolder() }.show()
    }

    private fun chooseSnapshotFolder() {
        if (busy) return showStatus("Wait for the current operation")
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
            putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI,
                Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADocuments"))
        }, SNAPSHOT_FOLDER)
    }

    private fun recent() {
        if (busy) return showStatus("Wait for the current operation")
        if (snapshotGallery != null) return
        snapshotGallery = SnapshotGallery(this, history,
            onOpen = { entry ->
                confirmReplace { work("Opening snapshot…", { history.withFile(entry) { Snapshots.load(it, workspace) } }, ::applySnapshot) }
            },
            onChooseFolder = { chooseSnapshotFolder() },
            onExport = { file ->
                snapshotToExport = file
                makeFile(SNAPSHOT_MIME_TYPE, file.name, EXPORT_SNAPSHOT)
            },
            onClosed = { snapshotGallery = null }
        ).also { it.show() }
    }

    private fun saveSnapshot(request: Job, firstSide: Side = request.layout.plan(0),
                             destination: String? = null, paperSource: String? = null,
                             plan: (Int) -> Side = { request.layout.plan(it) }) {
        Snapshots.save(request, history.pending, firstSide, destination, paperSource, plan)
        try { history.migrate() } catch (_: Exception) { /* Verified private copy remains available. */ }
        SnapshotProvider.invalidate(this)
    }

    private fun manualSnapshot() {
        if (pages.isEmpty()) return showStatus("Add files to save a snapshot")
        val request = job
        work("Saving editable snapshot…", { saveSnapshot(request) }) { showStatus("Snapshot saved · " + history.location()) }
    }

    private fun print() {
        if (pages.isEmpty() || busy) return showStatus(if (busy) "Wait for the current operation" else "Add files to print")
        printerMenu(printAfter = true)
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
            val uri = Updates.updateUri(this)
            val installer = Intent(Intent.ACTION_VIEW).setDataAndType(uri, APK_TYPE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            runCatching { startActivity(installer) }.onFailure { showStatus("The Android installer could not be opened.") }
        }
    }

    // Native counterpart of PCShare ui.html pickPrinter / choosePrinter (c0cbe830).
    private fun printerMenu(printAfter: Boolean = false) {
        if (editorClosing || busy) return showStatus("Wait for the current operation.")
        if (finding != null) return
        val dark = Color.rgb(32, 31, 45)
        val ink = Color.rgb(232, 226, 247)
        val purple = Color.rgb(192, 145, 240)
        val muted = Color.rgb(179, 174, 194)
        fun bg(color: Int, radius: Int, stroke: Int? = null) =
            android.graphics.drawable.GradientDrawable().apply {
                setColor(color); cornerRadius = dp(radius).toFloat()
                if (stroke != null) setStroke(dp(1), stroke)
            }
        fun text(value: String, size: Float = 14f, color: Int = ink) = TextView(this).apply {
            this.text = value; textSize = size; setTextColor(color)
            gravity = Gravity.CENTER_VERTICAL
        }
        fun action(value: String, filled: Boolean = false, click: () -> Unit) =
            text(value, 15f, if (filled) Color.rgb(42, 22, 59) else purple).apply {
                background = bg(if (filled) purple else Color.TRANSPARENT, 24)
                setPadding(dp(13), dp(7), dp(13), dp(7)); minimumHeight = dp(44)
                isClickable = true; isFocusable = true; setOnClickListener { click() }
            }
        val content = column().apply {
            setPadding(dp(14), dp(10), dp(14), dp(10)); setBackgroundColor(dark)
        }
        val title = text("Print on…", 21f).apply { setPadding(dp(4), dp(2), dp(4), dp(8)) }
        val message = text("Searching printers…", 13f, muted)
        val rows = column()
        val scroll = ScrollView(this).apply { addView(rows) }
        val maxHeight = (resources.displayMetrics.heightPixels * .53f).toInt().coerceAtLeast(dp(100))
        content.addView(title); content.addView(message)
        content.addView(scroll, LinearLayout.LayoutParams(-1, maxHeight))
        val controls = column()
        content.addView(controls)
        val dialog = AlertDialog.Builder(this).setView(content).create()
        finding = dialog
        var generation = 0
        var nsd: WifiPrinterDiscovery? = null
        val tasks = mutableListOf<Future<*>>()
        val pcCards = linkedMapOf<String, PcPrinter>()
        val failed = linkedMapOf<String, String>()
        val wifiCards = linkedMapOf<String, DiscoveredPrinter>()
        val peerCards = linkedMapOf<String, SharePeer>()
        fun remember(host: String) { pcDiscovery.remember(host) }
        fun openPc(host: String, name: String) {
            pcDiscovery.remember(host, explicit = true); dialog.dismiss(); connectPc(host, name, printAfter)
        }
        fun openWifi(address: String) {
            dialog.dismiss(); connectPrinter(address, printAfter)
        }
        fun group(name: String, via: String, count: String): LinearLayout {
            val box = column().apply {
                background = bg(Color.rgb(37, 35, 49), 12, Color.rgb(72, 68, 87))
                setPadding(dp(10), dp(8), dp(10), dp(8))
            }
            box.addView(text("$name  ·  $via", 15f).apply {
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            box.addView(text(count, 12f, if (count.contains("printer") && !count.startsWith("No"))
                Color.rgb(238, 166, 87) else muted))
            rows.addView(box, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            return box
        }
        fun chip(box: LinearLayout, name: String, tag: String, filled: Boolean, click: () -> Unit) {
            box.addView(action(if (tag.isBlank()) name else "$name  ·  $tag", filled, click), LinearLayout.LayoutParams(-2, -2).apply {
                topMargin = dp(4)
            })
        }
        fun draw() {
            if (!dialog.isShowing) return
            val position = scroll.scrollY
            rows.removeAllViews()
            pcCards.forEach { (host, profile) ->
                val box = group(profile.server + " · " + host, PcSharePeers.via(host),
                    if (profile.names.isEmpty()) "No printer access" else profile.names.size.toString() + " printers")
                profile.names.forEach { name -> chip(box, name, "PC print service", true) { openPc(host, name) } }
                profile.problem?.let { box.addView(text(it, 12f, muted)) }
            }
            failed.filterKeys { it !in pcCards }.forEach { (host, _) ->
                val box = group(host, PcSharePeers.via(host), "Offline")
                chip(box, "Remove address", "", false) {
                    pcDiscovery.remove(host); failed.remove(host); draw()
                }
            }
            peerCards.values.forEach { peer ->
                if (peer.host !in pcCards || peer.printers.isNotEmpty()) {
                    val box = group(peer.name, PcSharePeers.via(peer.host),
                        if (peer.printers.isEmpty()) "No printer access" else peer.printers.size.toString() + " printers")
                    peer.printers.forEach { item ->
                        chip(box, item.name, "Wi-Fi printer", false) { openWifi(item.relay.address) }
                    }
                }
            }
            if (wifiCards.isNotEmpty()) {
                val box = group("Printers on this Wi-Fi", "Wi-Fi", wifiCards.size.toString() + " printers")
                wifiCards.values.forEach { item -> chip(box, item.name, "Wi-Fi printer", false) { openWifi(item.address) } }
            }
            if (printAfter) {
                val box = group("Save as PDF", "This phone", "No printer needed")
                chip(box, "PDF file", "All layout options", false) { dialog.dismiss(); export(false) }
            }
            scroll.post { if (dialog.isShowing) scroll.scrollTo(0, position) }
        }
        fun stop() {
            generation++
            nsd?.close(); nsd = null
            tasks.forEach { it.cancel(true) }; tasks.clear()
        }
        fun scan() {
            stop()
            val token = generation
            pcCards.clear(); failed.clear(); wifiCards.clear(); peerCards.clear()
            message.text = "Searching printers…"
            draw()
            var pending = 4
            fun onUi(block: () -> Unit) = runOnUiThread {
                if (dialog.isShowing && generation == token) block()
            }
            fun finishSearch() = onUi {
                pending--
                if (pending == 0) {
                    message.text = if (pcCards.isEmpty() && wifiCards.isEmpty() && peerCards.values.none { it.printers.isNotEmpty() })
                        "No printers found. Search again or enter an address." else "Choose a printer."
                }
            }
            fun pcFound(host: String, profile: PcPrinter) = onUi {
                pcCards[host] = profile; failed.remove(host); remember(host); draw()
            }
            fun wifiFound(item: DiscoveredPrinter) = onUi {
                val host = runCatching { java.net.URI(item.address).host }.getOrNull() ?: item.address
                wifiCards[host] = item; draw()
                message.text = "Choose a printer."
            }
            nsd = runCatching { WifiPrinterDiscovery(this, ::wifiFound).also { it.start() } }.getOrNull()
            tasks += lanSearch.submit {
                try { PrinterLanSearch.pc(this, ::pcFound) } finally { finishSearch() }
            }
            tasks += lanSearch.submit {
                try { PrinterLanSearch.wifi(this, ::wifiFound) } finally { finishSearch() }
            }
            tasks += lanSearch.submit {
                try {
                    PrinterLanSearch.peers(this) { peer ->
                        onUi { peerCards[peer.host] = peer; draw() }
                        peer.addresses.forEach { pcDiscovery.remember(it) }
                        // Probe only advertised Tailscale IPs, never sweep the tailnet.
                        peer.addresses.filter { it != peer.host && PcSharePeers.via(it) == "Tailscale" }.forEach { host ->
                            runCatching { PcPrint(host, timeout = 1800).info() }.onSuccess { pcFound(host, it) }
                        }
                    }
                } finally { finishSearch() }
            }
            tasks += lanSearch.submit {
                try {
                    pcDiscovery.scanKnown(::pcFound, { host ->
                        onUi { if (host !in pcCards && host in pcDiscovery.saved()) { failed[host] = "Offline"; draw() } }
                    }, { peer -> onUi { peerCards[peer.host] = peer; draw() } })
                    prefs.getString("printerAddress", null)?.let { address ->
                        runCatching { IppClient.fromAddress(address).info() }.onSuccess { profile ->
                            if (!address.startsWith("pcshare://")) wifiFound(DiscoveredPrinter(address, profile.name))
                            else runCatching { PcShareRelay.parse(address) }.onSuccess { relay ->
                                runCatching { PcSharePeers.probe(relay.host, relay.port) }.onSuccess { peer ->
                                    onUi { peerCards[peer.host] = peer; draw() }
                                }
                            }
                        }
                    }
                } finally { finishSearch() }
            }
        }
        controls.addView(action("Search for printers") { scan() })
        controls.addView(action("Add PC Print by IP") { dialog.dismiss(); configurePrinter(true, printAfter) })
        controls.addView(action("Enter Wi-Fi printer address") { dialog.dismiss(); configurePrinter(false, printAfter) })
        controls.addView(action("Cancel") { dialog.dismiss() })
        dialog.setOnDismissListener { stop(); finding = null }
        dialog.show()
        dialog.window?.setBackgroundDrawable(bg(dark, 18))
        dialog.window?.setLayout(minOf(resources.displayMetrics.widthPixels - dp(24), dp(620)), -2)
        scan()
    }

    private fun configurePrinter(pcMode: Boolean = false, printAfter: Boolean = false) {
        val input = EditText(this).apply {
            setSingleLine()
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            hint = if (pcMode) "192.168.1.10" else "ipp://192.168.1.25/ipp/print"
            setText(prefs.getString(if (pcMode) "pcAddress" else "printerAddress", ""))
        }
        AlertDialog.Builder(this).setTitle(if (pcMode) "Windows PC Print" else "Wi-Fi printer").setView(input)
            .setMessage(if (pcMode) "Enter the IPv4 address of the Windows PC running pcprint.py."
                else "Enter a local IPv4 address, or an IPP or IPPS URL.")
            .setNegativeButton("Cancel", null).setPositiveButton("Connect") { _, _ ->
                val address = input.text.toString().trim()
                if (pcMode) {
                    pcDiscovery.remember(address, explicit = true)
                    connectPc(address, null, printAfter)
                } else connectPrinter(address, printAfter)
            }.show()
    }

    private fun connectPrinter(address: String, printAfter: Boolean = false) {
        work("Checking Wi-Fi printer…", {
            if ("://" in address) {
                val target = IppClient.fromAddress(address)
                target to target.info()
            } else {
                val ip = requireNotNull(privateIpv4(address)) { "Enter a local IPv4 address or an IPP URL." }
                listOf("/ipp/print", "/ipp", "/").firstNotNullOfOrNull { path ->
                    runCatching { IppClient("ipp://$ip:631$path", timeout = 2500).let { it to it.info() } }.getOrNull()
                } ?: error("No IPP printer responded. Check the address and Wi-Fi connection.")
            }
        }) { (detected, profile) ->
            val target = IppClient.fromAddress(detected.connectionAddress)
            printer = target
            printerProfile = profile
            outputRoute = "wifi"
            val key = "tray:" + target.connectionAddress
            val saved = prefs.getString(key, null)
            tray = saved?.takeIf(profile.trays::contains)
            prefs.edit().putString("printerAddress", target.connectionAddress).putString("outputRoute", "wifi").apply()
            rebuild()
            showStatus(if (saved != null && tray == null) "Saved paper source is unavailable. Using printer default."
                else "${profile.name} · ${profile.status}")
            if (printAfter) submitDirect()
        }
    }

    private fun connectPc(address: String, chosen: String?, printAfter: Boolean) {
        work("Connecting to Windows PC Print…", {
            val target = PcPrint(address)
            target to target.info(chosen)
        }) { (target, profile) ->
            if (chosen == null && profile.names.size > 1) {
                choose("Windows printer on ${profile.server}", profile.names, profile.names.indexOf(profile.default)) {
                    connectPc(target.address, profile.names[it], printAfter)
                }
                return@work
            }
            if (profile.selected == null) return@work showStatus("The PC has no available Windows printer.")
            pcDiscovery.remember(target.address, explicit = true)
            pc = target
            pcProfile = profile
            pcTray = prefs.getString("pcTray:${target.address}:${profile.selected}", null)
                ?.takeIf { id -> profile.trays.any { it.id == id } }
            outputRoute = "pc"
            prefs.edit().putStringSet("pcHosts", (prefs.getStringSet("pcHosts", emptySet()).orEmpty() + target.address).take(64).toSet())
                .putString("pcAddress", target.address).putString("pcPrinter:${target.address}", profile.selected)
                .putString("outputRoute", "pc").apply()
            rebuild()
            showStatus(profile.problem ?: profile.label)
            if (printAfter) submitPc()
        }
    }

    private fun choosePcTray() {
        val target = pc ?: return
        val profile = pcProfile ?: return
        choose("Windows paper source", listOf("Printer default") + profile.trays.map(PcTray::name),
            profile.trays.indexOfFirst { it.id == pcTray } + 1) {
            pcTray = profile.trays.getOrNull(it - 1)?.id
            prefs.edit().putString("pcTray:${target.address}:${profile.selected}", pcTray).apply()
            rebuild()
        }
    }

    private fun submitPc() {
        val target = pc ?: return configurePrinter(pcMode = true, printAfter = true)
        val profile = pcProfile ?: return
        val request = job
        val source = pcTray
        confirmPrint(profile.label, request, profile.trays.firstOrNull { it.id == source }?.name) {
            work("Sending prepared PDF to Windows…", {
                val current = target.info(profile.selected)
                require(source == null || current.trays.any { it.id == source }) { "The selected paper source is unavailable." }
                val margins = pcMargins(current)
                val plan: (Int) -> Side = { request.layout.plan(it, mediaMargins = { margins }) }
                val file = File.createTempFile("pcprint-", ".pdf", workspace)
                try {
                    file.outputStream().buffered().use {
                        writePdf(request, it, (0 until request.layout.sideCount).asSequence(), plan)
                    }
                    val result = target.print(file, request, current.selected, source)
                    val saved = runCatching { saveSnapshot(request, plan(0), current.selected,
                        current.trays.firstOrNull { it.id == source }?.name, plan) }.isSuccess
                    result to saved
                } finally { file.delete() }
            }) { (result, saved) ->
                val state = if (result.printed) "Sent to the Windows printer." else "Queued on the PC."
                showStatus(listOfNotNull(state, result.warning, if (saved) "Snapshot saved." else "Snapshot could not be saved.").joinToString(" "))
            }
        }
    }

    private fun chooseTray() {
        val target = printer ?: return
        val profile = printerProfile ?: return
        val sources = listOf("Printer default") + profile.trays
        choose("Paper source", sources, (profile.trays.indexOf(tray) + 1)) {
            tray = if (it == 0) null else profile.trays[it - 1]
            prefs.edit().putString("tray:" + target.connectionAddress, tray).apply()
            rebuild()
        }
    }

    private fun editorSide(side: Int): Side = plannedSide(job, side, printerProfile.takeIf { directOutput }, tray,
        pcMargins(pcProfile.takeIf { outputRoute == "pc" }))

    private fun plannedSide(request: Job, side: Int, profile: IppProfile?, source: String?, fixed: Margins? = null): Side =
        request.layout.plan(side, mediaMargins = { landscape ->
            fixed ?: profile?.media(request.options.paper, source)?.printable(landscape)
        })

    private fun submitDirect() {
        val target = printer ?: return configurePrinter(printAfter = true)
        val profile = printerProfile ?: return
        val request = job
        val source = tray
        confirmPrint(profile.name, request, source) {
            work("Sending directly to the Wi-Fi printer…", {
                val current = target.info()
                val plan: (Int) -> Side = { plannedSide(request, it, current, source) }
                val ids = wifiPrint(target, current, request, source, workspace, plan)
                ids.forEach { prefs.edit().putBoolean("ippJob:${target.connectionAddress}:$it", true).apply() }
                val saved = runCatching { saveSnapshot(request, plan(0), current.name, source, plan) }.isSuccess
                ids to saved
            }) { (ids, saved) ->
                val number = ids.singleOrNull()?.let { " #$it" }.orEmpty()
                showStatus("Print job$number submitted. " + if (saved) "Snapshot saved." else "Snapshot could not be saved.")
            }
        }
    }

    private fun confirmPrint(destination: String, request: Job, source: String?, send: () -> Unit) {
        AlertDialog.Builder(this).setTitle("Print on $destination?")
            .setMessage("${request.layout.sideCount} sides · ${request.copies} copies · ${source ?: "Printer default"}")
            .setNegativeButton("Cancel", null).setPositiveButton("Print") { _, _ -> send() }.show()
    }

    private fun printerMaintenance(anchor: View) {
        val profile = printerProfile
        val address = profile?.web ?: printer?.endpoint?.let {
            java.net.URI(if (it.scheme == "ipps") "https" else "http", null, it.host, -1, "/", null, null).toString()
        }
        val actions = mutableListOf<Pair<String, () -> Unit>>("Printers…" to { printerMenu() })
        if (outputRoute == "pc") actions.add(0, "PC Print status and log" to { pcScreen() })
        if (directOutput && address != null) actions.add(0, "Open printer web controls" to {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address))) }
                .onFailure { showStatus("No browser is available to open printer controls.") }
        })
        popup(anchor, actions)
    }

    private fun pcScreen() {
        val target = pc ?: return printerMenu()
        printerQuery(target::screen) { text ->
            AlertDialog.Builder(this).setTitle("PC Print status").setMessage(text)
                .setNegativeButton("Close", null).setPositiveButton("Refresh") { _, _ -> pcScreen() }.show()
        }
    }

    private fun printQueue() {
        val pcTarget = pc.takeIf { outputRoute == "pc" }
        if (pcTarget != null) {
            printerQuery(pcTarget::queue) { queue ->
                val entries = queue.waiting.map { "${it.title} · ${it.printer}" }.toTypedArray()
                val message = listOfNotNull(queue.current?.let { "Printing now · $it" },
                    queue.recent.takeIf { it.isNotEmpty() }?.joinToString("\n", "Recent\n"))
                    .joinToString("\n\n").ifBlank { "No active print jobs." }
                val dialog = AlertDialog.Builder(this).setTitle("Windows print queue")
                    .setNegativeButton("Close", null).setNeutralButton("Refresh") { _, _ -> printQueue() }
                if (entries.isEmpty()) dialog.setMessage(message)
                else {
                    dialog.setItems(entries) { _, position ->
                        confirmCancel { printerQuery({ pcTarget.cancel(queue.waiting[position].id) }, ::showStatus) }
                    }.setPositiveButton("Recent and current") { _, _ ->
                        AlertDialog.Builder(this).setTitle("PC Print activity").setMessage(message)
                            .setPositiveButton("OK", null).show()
                    }
                }
                dialog.show()
            }
            return
        }
        val target = printer.takeIf { directOutput } ?: return printerMenu()
        printerQuery(target::jobs) { jobs ->
            if (jobs.isEmpty()) return@printerQuery emptyQueue()
            choose("Wi-Fi print queue", jobs.map { "#${it.id} · ${it.name} · ${it.status}" }) { index ->
                val item = jobs[index]
                val ours = prefs.getBoolean("ippJob:${target.connectionAddress}:${item.id}", false) && item.name == "NicePrint"
                if (item.active && ours) confirmCancel {
                    printerQuery({ target.cancel(item.id) }) { showStatus("Cancel request sent.") }
                }
            }
        }
    }

    private fun <T> printerQuery(task: () -> T, success: (T) -> Unit) {
        if (editorClosing || isDestroyed) return
        printerQueries.execute {
            val result = runCatching(task)
            runOnUiThread {
                if (!isDestroyed && !editorClosing) result.fold(success) {
                    showStatus(it.message ?: "Could not contact the printer.")
                }
            }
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
            SNAPSHOT_FOLDER -> if (uri != null) afterPicker {
                work("Moving snapshots to Documents/NicePrint…", {
                    history.configure(uri, data?.flags ?: 0)
                    history.migrate()
                }) { moved ->
                    SnapshotProvider.invalidate(this)
                    showStatus(history.location() + " · " + moved + " existing snapshots moved")
                    recent()
                }
            }
            OPEN_FILES -> enqueue(clipUris(data?.clipData).ifEmpty { listOfNotNull(uri) })
            OPEN_SNAPSHOT -> uri?.let(::openSnapshot)
            EXPORT_PDF, EXPORT_PNG -> {
                val export = exportJob ?: return
                val selectedSide = sideToExport
                exportJob = null
                if (uri != null) afterPicker {
                    work("Writing export…", {
                        val temporary = File.createTempFile("export-", ".tmp", workspace)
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
                            history.input(file).use { it.copyTo(output) }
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
                if (editorClosing || isDestroyed) return@runOnUiThread
                busy = false
                result.fold(success) { showStatus(it.message ?: "Operation failed") }
                nextTask()
            }
        }
    }

    private fun checkCapture() {
        capturePending = true
        if (!busy) processCapturedJobs()
    }

    private fun processCapturedJobs() {
        if (!capturePending || busy || editorClosing || isDestroyed || paper.adjustingPage) return
        capturePending = false
        busy = true
        val existing = pages.map(Page::file).toHashSet()
        disk.execute {
            val incoming = captureInbox.pending().map { capture ->
                val copy = File(workspace, capture.pdf.name)
                capture to if (copy in existing) Result.success(emptyList())
                    else runCatching {
                        capture.pdf.copyTo(copy, overwrite = true)
                        openPages(copy, capture.title)
                    }.onFailure { copy.delete() }
            }
            runOnUiThread {
                if (editorClosing || isDestroyed) return@runOnUiThread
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
                    rebuild()
                    showStatus("Captured ${received.size} pages")
                }
                if (accepted.isNotEmpty()) disk.execute {
                    accepted.forEach { (capture, _) -> runCatching { captureInbox.acknowledge(capture) } }
                }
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
        private const val SNAPSHOT_FOLDER = 6
        private const val INSTALL_PERMISSION = 91
    }
}

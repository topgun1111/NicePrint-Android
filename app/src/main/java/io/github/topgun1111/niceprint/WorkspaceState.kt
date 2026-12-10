package io.github.topgun1111.niceprint

import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal data class WorkspaceState(val job: Job, val side: Int, val selection: Int, val zoom: Float, val tab: Int)

internal class WorkspaceStore(private val directory: File) {
    private val file = File(directory, "current.json")

    fun load(): WorkspaceState? {
        val saved = try {
            AtomicFile(file).openRead().bufferedReader().use { JSONObject(it.readText()) }
        } catch (_: java.io.FileNotFoundException) {
            return null
        }
        require(saved.getInt("version") == 1) { "Unsupported saved workspace" }
        val settings = saved.getJSONObject("options")
        fun grid(name: String) = settings.getJSONArray(name).let { Grid(it.getInt(0), it.getInt(1)) }
        val options = Options(
            Mode.valueOf(settings.getString("mode")), Orientation.valueOf(settings.getString("orientation")),
            Paper.valueOf(settings.getString("paper")), settings.getBoolean("duplex"), settings.getBoolean("shortEdge"),
            grid("front"), grid("back"), settings.getBoolean("borders"), settings.getBoolean("enlarge"),
            settings.getBoolean("grayscale"), settings.getBoolean("lighten"), settings.getBoolean("tags")
        )
        val root = directory.canonicalFile
        val stored = saved.getJSONArray("pages")
        val pages = (0 until stored.length()).mapNotNull { index ->
            val page = stored.getJSONObject(index)
            val source = File(root, page.getString("file")).canonicalFile
            if (!source.path.startsWith(root.path + File.separator) || !source.isFile) return@mapNotNull null
            val placement = page.optJSONArray("placement")?.let {
                Box(it.getDouble(0).toFloat(), it.getDouble(1).toFloat(), it.getDouble(2).toFloat(), it.getDouble(3).toFloat())
            }
            Page(source, page.getString("name"), page.getInt("number"),
                Size(page.getInt("width"), page.getInt("height")), page.getBoolean("pdf"),
                page.getInt("turns"), page.getString("note"), placement)
        }
        return WorkspaceState(Job(pages, options, saved.getInt("copies")), saved.getInt("side"),
            saved.getInt("selection"), saved.getDouble("zoom").toFloat(), saved.getInt("tab"))
    }

    fun save(state: WorkspaceState) {
        val job = state.job
        val options = job.options
        fun grid(value: Grid) = JSONArray(listOf(value.columns, value.rows))
        val settings = JSONObject().put("mode", options.mode.name).put("orientation", options.orientation.name)
            .put("paper", options.paper.name).put("duplex", options.duplex).put("shortEdge", options.shortEdge)
            .put("front", grid(options.front)).put("back", grid(options.back))
            .put("borders", options.borders).put("enlarge", options.enlarge).put("grayscale", options.grayscale)
            .put("lighten", options.lighten).put("tags", options.tags)
        val pages = JSONArray()
        job.pages.forEach { page ->
            val record = JSONObject().put("file", page.file.relativeTo(directory).path).put("name", page.name)
                .put("number", page.number).put("width", page.size.w).put("height", page.size.h)
                .put("pdf", page.pdf).put("turns", page.turns).put("note", page.note)
            page.placement?.let { record.put("placement", JSONArray(listOf(it.x, it.y, it.w, it.h))) }
            pages.put(record)
        }
        val body = JSONObject().put("version", 1).put("options", settings).put("copies", job.copies)
            .put("pages", pages).put("side", state.side).put("selection", state.selection)
            .put("zoom", state.zoom).put("tab", state.tab)
        atomicWrite(file) { it.write(body.toString().toByteArray()) }
    }
}

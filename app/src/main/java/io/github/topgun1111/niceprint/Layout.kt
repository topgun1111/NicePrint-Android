package io.github.topgun1111.niceprint

import kotlin.math.min

internal enum class Mode(val label: String, val capacity: Int) {
    BYPASS("Bypass", 1), ONE("1 up", 1), TWO("2 up", 2), ACROSS("2 across", 2),
    STACKED("2 stacked", 2), FOUR("4 up", 4), EIGHT("8 up", 8), BOOKLET("Booklet", 2),
    CUSTOM("Custom", 0), TWO_PLUS_ONE("2+1", 2), ONE_PLUS_TWO("1+2", 1)
}

internal enum class Orientation { AUTO, PORTRAIT, LANDSCAPE }
internal enum class Paper(val width: Int, val height: Int) { A4(595, 842), LETTER(612, 792), A3(842, 1191), LEGAL(612, 1008) }
internal data class Grid(val columns: Int, val rows: Int) {
    init { require(columns in 1..4 && rows in 1..4) }
    val capacity get() = columns * rows
}
internal data class Options(
    val mode: Mode = Mode.ONE, val orientation: Orientation = Orientation.AUTO,
    val paper: Paper = Paper.A4, val duplex: Boolean = false, val shortEdge: Boolean = false,
    val front: Grid = Grid(2, 1), val back: Grid = Grid(1, 1),
    val borders: Boolean = false, val enlarge: Boolean = true, val grayscale: Boolean = false,
    val lighten: Boolean = false, val tags: Boolean = false
) {
    val usesDuplex get() = duplex || mode in listOf(Mode.BOOKLET, Mode.TWO_PLUS_ONE, Mode.ONE_PLUS_TWO)
    val frontCount get() = if (mode == Mode.CUSTOM) front.capacity else mode.capacity
    val backCount get() = when (mode) {
        Mode.CUSTOM -> if (duplex) back.capacity else frontCount
        Mode.TWO_PLUS_ONE -> 1
        Mode.ONE_PLUS_TWO -> 2
        else -> frontCount
    }
}

internal data class Box(val x: Float, val y: Float, val w: Float, val h: Float)
internal data class Size(val w: Int, val h: Int)
internal data class PageGeometry(
    val size: Size, val photo: Boolean = false, val turns: Int = 0,
    val hasNote: Boolean = false, val placement: Box? = null, val rotationLocked: Boolean = false
) {
    val canAutoRotate get() = photo && turns == 0 && placement == null && !rotationLocked

    fun area(slot: Box, options: Options): Box {
        val labelSpace = if (options.mode != Mode.BYPASS && (options.tags || hasNote)) 14f else 0f
        return slot.copy(h = (slot.h - labelSpace).coerceAtLeast(1f))
    }

    fun content(slot: Box, options: Options, autoTurn: Int = 0): Box {
        val area = area(slot, options)
        val custom = placement?.takeUnless { options.mode == Mode.BYPASS }
        if (custom != null) {
            return Box(area.x + custom.x * area.w, area.y + custom.y * area.h, area.w * custom.w, area.h * custom.h)
        }
        val rotated = if ((turns + autoTurn) % 2 == 0) size else Size(size.h, size.w)
        return fit(rotated, area, options.enlarge || options.mode == Mode.BYPASS)
    }


}

internal data class Slot(val index: Int, val box: Box, val autoTurn: Int = 0)
internal data class Side(val size: Size, val slots: List<Slot>, val grid: Grid) {
    // Adjacent occupied slot in a cardinal direction; never cross to another sheet side.
    fun neighbor(page: Int, dx: Int, dy: Int): Int? {
        if (kotlin.math.abs(dx) + kotlin.math.abs(dy) != 1) return null
        val source = slots.firstOrNull { it.index == page && page >= 0 }?.box ?: return null
        val sx = source.x + source.w / 2f
        val sy = source.y + source.h / 2f
        return slots.asSequence().filter { it.index >= 0 && it.index != page }.mapNotNull { slot ->
            val x = slot.box.x + slot.box.w / 2f - sx
            val y = slot.box.y + slot.box.h / 2f - sy
            val forward = x * dx + y * dy
            val across = kotlin.math.abs(x * dy - y * dx)
            if (forward > .01f && across < .01f) slot.index to forward else null
        }.minByOrNull { it.second }?.first
    }
}
internal data class Margins(val left: Float, val top: Float, val right: Float, val bottom: Float)

internal class Layout(private val pages: List<PageGeometry>, val options: Options) {
    private val front = options.frontCount
    private val back = options.backCount
    private val group = front + back
    val sideCount = when {
        options.mode == Mode.BOOKLET -> ((pages.size + 3) / 4) * 2
        options.usesDuplex -> pages.size / group * 2 + when (pages.size % group) {
            0 -> 0
            in 1..front -> 1
            else -> 2
        }
        else -> (pages.size + front - 1) / front
    }

    fun indexes(side: Int): List<Int> {
        require(side in 0 until sideCount)
        if (options.mode == Mode.BOOKLET) {
            val outside = sideCount * 2 - 1 - side
            val pair = if (side % 2 == 0) listOf(outside, side) else listOf(side, outside)
            return pair.map { if (it < pages.size) it else -1 }
        }
        val first = if (options.usesDuplex) side / 2 * group + if (side % 2 == 1) front else 0 else side * front
        val count = if (options.usesDuplex && side % 2 == 1) back else front
        return (first until min(first + count, pages.size)).toList()
    }

    fun sideOf(page: Int): Int {
        if (options.mode == Mode.BOOKLET) return min(page, sideCount * 2 - 1 - page)
        if (options.usesDuplex) return page / group * 2 + if (page % group >= front) 1 else 0
        return page / front
    }

    // A vertical arrow crosses to the adjacent printed side when the selected
    // image has no vertical neighbor on its current side. Keep the same column.
    fun swapTarget(page: Int, dx: Int, dy: Int, acrossSides: Boolean = true,
                   planner: (Int) -> Side = { plan(it) }): Int? {
        if (page !in pages.indices || kotlin.math.abs(dx) + kotlin.math.abs(dy) != 1) return null
        val current = sideOf(page)
        val side = planner(current)
        side.neighbor(page, dx, dy)?.let { return it }
        if (!acrossSides || dy == 0 || options.mode == Mode.BOOKLET) return null
        val next = current + dy
        if (next !in 0 until sideCount) return null
        val position = side.slots.indexOfFirst { it.index == page }
        if (position < 0) return null
        val destination = planner(next)
        val sourceColumn = position % side.grid.columns
        val column = ((sourceColumn + .5) * destination.grid.columns / side.grid.columns)
            .toInt().coerceIn(0, destination.grid.columns - 1)
        val rows = if (dy < 0) (destination.grid.rows - 1 downTo 0)
            else (0 until destination.grid.rows)
        return rows.firstNotNullOfOrNull { row ->
            destination.slots.getOrNull(row * destination.grid.columns + column)
                ?.index?.takeIf { it in pages.indices }
        }
    }

    fun plan(side: Int, paper: Paper = options.paper, margins: Margins = Margins(18f, 18f, 18f, 18f),
             forcedLandscape: Boolean? = null, fixedSize: Size? = null,
             mediaMargins: ((Boolean) -> Margins?)? = null): Side {
        val first = if (options.usesDuplex) side and 1.inv() else side
        val end = min(sideCount, first + if (options.usesDuplex) 2 else 1)
        val firstPage = indexes(first).firstOrNull { it >= 0 }?.let { pages[it].size }
        val fixed = forcedLandscape ?: when {
            options.mode == Mode.BOOKLET -> true
            options.mode == Mode.BYPASS -> firstPage?.let { it.w > it.h } ?: false
            options.orientation != Orientation.AUTO -> options.orientation == Orientation.LANDSCAPE
            options.mode == Mode.ACROSS -> true
            options.mode == Mode.STACKED -> false
            else -> null
        }

        var best = FitScore()
        var bestSide: Side? = null
        for (landscape in listOfNotNull(fixed).ifEmpty { listOf(false, true) }) {
            val size = fixedSize ?: if (landscape) Size(paper.height, paper.width) else Size(paper.width, paper.height)
            val printableMargins = mediaMargins?.invoke(landscape) ?: margins
            var sheetScore = FitScore(0.0, 0)
            var selected: Side? = null
            for (current in first until end) {
                var sideScore = FitScore()
                for (grid in grids(current, landscape)) {
                    val slots = slots(current, size, printableMargins, grid)
                    var occupied = 0.0
                    var turns = 0
                    val fittedSlots = slots.map { slot ->
                        if (slot.index < 0) return@map slot
                        val page = pages[slot.index]
                        // Manual rotation is a content edit, not a request to rearrange the sheet.
                        // Score auto-layout using the original photo orientation, but render the
                        // explicitly rotated content and never auto-turn a locked image.
                        val scoringPage = if (page.rotationLocked || page.placement != null)
                            page.copy(turns = 0, placement = null, rotationLocked = false) else page
                        var area = if (grid.capacity == 1) fit(page.size, slot.box).area
                            else scoringPage.content(slot.box, options).area
                        var fitted = slot
                        if (grid.capacity > 1 && options.mode != Mode.BOOKLET && scoringPage.canAutoRotate) {
                            val turnedArea = scoringPage.content(slot.box, options, autoTurn = 1).area
                            if (turnedArea > area + .01) {
                                area = turnedArea
                                if (page.canAutoRotate) fitted = slot.copy(autoTurn = 1)
                                turns++
                            }
                        }
                        occupied += area
                        fitted
                    }
                    val score = FitScore(occupied, turns)
                    if (score.beats(sideScore)) {
                        sideScore = score
                        if (current == side) selected = Side(size, fittedSlots, grid)
                    }
                }
                sheetScore = FitScore(sheetScore.area + sideScore.area, sheetScore.turns + sideScore.turns)
            }
            if (sheetScore.beats(best)) {
                best = sheetScore
                bestSide = selected
            }
        }
        return checkNotNull(bestSide)
    }

    private data class FitScore(val area: Double = -1.0, val turns: Int = 0) {
        fun beats(other: FitScore): Boolean =
            area > other.area + .01 || (kotlin.math.abs(area - other.area) <= .01 && turns < other.turns)
    }

    private val Box.area get() = w.toDouble() * h

    private fun grids(side: Int, landscape: Boolean): List<Grid> {
        val paired = if (landscape) Grid(2, 1) else Grid(1, 2)
        val alternate = if (landscape) Grid(1, 2) else Grid(2, 1)
        val eight = if (landscape) Grid(4, 2) else Grid(2, 4)
        return when (options.mode) {
            Mode.ACROSS -> listOf(Grid(2, 1))
            Mode.STACKED -> listOf(Grid(1, 2))
            Mode.CUSTOM -> listOf(if (options.usesDuplex && side % 2 == 1) options.back else options.front)
            Mode.BOOKLET -> listOf(paired)
            Mode.TWO -> listOf(paired, alternate)
            Mode.FOUR -> listOf(Grid(2, 2), Grid(4, 1), Grid(1, 4))
            Mode.EIGHT -> listOf(eight, Grid(eight.rows, eight.columns))
            Mode.TWO_PLUS_ONE, Mode.ONE_PLUS_TWO ->
                if ((if (side % 2 == 0) front else back) == 2) listOf(paired, alternate) else listOf(Grid(1, 1))
            else -> listOf(Grid(1, 1))
        }
    }

    private fun slots(side: Int, size: Size, margins: Margins, grid: Grid): List<Slot> {
        val width = (size.w - margins.left - margins.right).coerceAtLeast(1f) / grid.columns
        val height = (size.h - margins.top - margins.bottom).coerceAtLeast(1f) / grid.rows
        return indexes(side).mapIndexed { position, index ->
            Slot(index, Box(margins.left + position % grid.columns * width, margins.top + position / grid.columns * height, width, height))
        }
    }
}

internal fun fit(size: Size, box: Box, enlarge: Boolean = true): Box {
    val scale = min(box.w / size.w, box.h / size.h).let { if (enlarge) it else min(it, 1f) }
    val width = size.w * scale
    val height = size.h * scale
    return Box(box.x + (box.w - width) / 2, box.y + (box.h - height) / 2, width, height)
}

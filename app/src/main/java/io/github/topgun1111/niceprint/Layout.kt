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
internal data class Slot(val index: Int, val box: Box)
internal data class Side(val size: Size, val slots: List<Slot>, val grid: Grid)
internal data class Margins(val left: Float, val top: Float, val right: Float, val bottom: Float)

internal class Layout(private val pages: List<Size>, val options: Options) {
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

    fun plan(side: Int, paper: Paper = options.paper, margins: Margins = Margins(18f, 18f, 18f, 18f),
             forcedLandscape: Boolean? = null, fixedSize: Size? = null,
             mediaMargins: ((Boolean) -> Margins?)? = null): Side {
        val first = if (options.usesDuplex) side and 1.inv() else side
        val end = min(sideCount, first + if (options.usesDuplex) 2 else 1)
        val firstPage = indexes(first).firstOrNull { it >= 0 }?.let(pages::get)
        val fixed = forcedLandscape ?: when {
            options.mode == Mode.BOOKLET -> true
            options.mode == Mode.BYPASS -> firstPage?.let { it.w > it.h } ?: false
            options.orientation != Orientation.AUTO -> options.orientation == Orientation.LANDSCAPE
            options.mode == Mode.ACROSS -> true
            options.mode == Mode.STACKED -> false
            else -> null
        }

        var bestScore = -1.0
        var bestSide: Side? = null
        for (landscape in listOfNotNull(fixed).ifEmpty { listOf(false, true) }) {
            val size = fixedSize ?: if (landscape) Size(paper.height, paper.width) else Size(paper.width, paper.height)
            var sheetScore = 0.0
            var selected: Side? = null
            for (current in first until end) {
                val candidates = grids(current, landscape, fixed == null || forcedLandscape != null)
                val candidate = candidates.map { grid ->
                    val slots = slots(current, size, mediaMargins?.invoke(landscape) ?: margins, grid)
                    val score = slots.sumOf {
                        if (it.index < 0) 0.0 else fit(pages[it.index], it.box).let { rect ->
                            rect.w.toDouble() * rect.h
                        }
                    }
                    Side(size, slots, grid) to score
                }.reduce { best, next -> if (next.second > best.second + .01) next else best }
                sheetScore += candidate.second
                if (current == side) selected = candidate.first
            }
            if (sheetScore > bestScore + .01) {
                bestScore = sheetScore
                bestSide = selected
            }
        }
        return checkNotNull(bestSide)
    }

    private fun grids(side: Int, landscape: Boolean, flexible: Boolean): List<Grid> {
        val paired = if (landscape) Grid(2, 1) else Grid(1, 2)
        val alternate = if (landscape) Grid(1, 2) else Grid(2, 1)
        val eight = if (landscape) Grid(4, 2) else Grid(2, 4)
        val candidates = when (options.mode) {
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
        return if (flexible) candidates else candidates.take(1)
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

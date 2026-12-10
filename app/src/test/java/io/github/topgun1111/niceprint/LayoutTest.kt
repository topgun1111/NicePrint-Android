package io.github.topgun1111.niceprint

import org.junit.Assert.*
import org.junit.Test

class LayoutTest {
    private val portrait = Size(600, 800)
    private val landscape = Size(800, 600)

    @Test fun eightPagesInAsymmetricDuplex() {
        val layout = Layout(List(8) { portrait }, Options(mode = Mode.TWO_PLUS_ONE))
        assertEquals(listOf(listOf(0, 1), listOf(2), listOf(3, 4), listOf(5), listOf(6, 7)),
            (0 until layout.sideCount).map(layout::indexes))
        assertEquals(4, layout.sideOf(7))
        assertEquals(layout.plan(0).size, layout.plan(1).size)
    }

    @Test fun bookletPadsAndImposesFivePages() {
        val layout = Layout(List(5) { portrait }, Options(mode = Mode.BOOKLET))
        assertEquals(listOf(listOf(-1, 0), listOf(1, -1), listOf(-1, 2), listOf(3, 4)),
            (0 until layout.sideCount).map(layout::indexes))
        assertTrue(layout.plan(0).size.let { it.w > it.h })
        assertEquals(3, layout.sideOf(4))
    }

    @Test fun fixedGridKeepsItsDirectionWhenPaperRotates() {
        val layout = Layout(List(2) { portrait }, Options(mode = Mode.STACKED, orientation = Orientation.LANDSCAPE))
        val sheet = layout.plan(0)
        assertEquals(Grid(1, 2), sheet.grid)
        assertTrue(sheet.size.w > sheet.size.h)
        assertEquals(sheet.slots.first().box.x, sheet.slots.last().box.x, 0f)
        assertTrue(sheet.slots.last().box.y > sheet.slots.first().box.y)
    }

    @Test fun customBackGridAndPaperMargins() {
        val layout = Layout(listOf(portrait, landscape, portrait, landscape, portrait),
            Options(mode = Mode.CUSTOM, duplex = true, front = Grid(2, 1), back = Grid(1, 3)))
        assertEquals(listOf(0, 1), layout.indexes(0))
        assertEquals(listOf(2, 3, 4), layout.indexes(1))
        val sheet = layout.plan(1, margins = Margins(20f, 40f, 12f, 8f))
        assertEquals(Grid(1, 3), sheet.grid)
        assertEquals(20f, sheet.slots.first().box.x, 0f)
        assertEquals(40f, sheet.slots.first().box.y, 0f)
        val bottom = sheet.slots.last().box
        assertEquals(sheet.size.h - 8f, bottom.y + bottom.h, .001f)
    }

    @Test fun noEnlargementKeepsPhysicalImageSize() {
        val result = fit(Size(72, 144), Box(0f, 0f, 300f, 500f), enlarge = false)
        assertEquals(Box(114f, 178f, 72f, 144f), result)
    }
}

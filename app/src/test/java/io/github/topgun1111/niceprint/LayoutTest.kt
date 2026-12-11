package io.github.topgun1111.niceprint

import org.junit.Assert.*
import org.junit.Test

class LayoutTest {
    private val portrait = Size(600, 800)
    private val landscape = Size(800, 600)

    @Test fun eightPagesInAsymmetricDuplex() {
        val layout = Layout(List(8) { PageGeometry(portrait) }, Options(mode = Mode.TWO_PLUS_ONE))
        assertEquals(listOf(listOf(0, 1), listOf(2), listOf(3, 4), listOf(5), listOf(6, 7)),
            (0 until layout.sideCount).map(layout::indexes))
        assertEquals(4, layout.sideOf(7))
        assertEquals(layout.plan(0).size, layout.plan(1).size)
    }

    @Test fun bookletPadsAndImposesFivePages() {
        val layout = Layout(List(5) { PageGeometry(portrait) }, Options(mode = Mode.BOOKLET))
        assertEquals(listOf(listOf(-1, 0), listOf(1, -1), listOf(-1, 2), listOf(3, 4)),
            (0 until layout.sideCount).map(layout::indexes))
        assertTrue(layout.plan(0).size.let { it.w > it.h })
        assertEquals(3, layout.sideOf(4))
    }

    @Test fun fixedGridKeepsItsDirectionWhenPaperRotates() {
        val layout = Layout(List(2) { PageGeometry(portrait) }, Options(mode = Mode.STACKED, orientation = Orientation.LANDSCAPE))
        val sheet = layout.plan(0)
        assertEquals(Grid(1, 2), sheet.grid)
        assertTrue(sheet.size.w > sheet.size.h)
        assertEquals(sheet.slots.first().box.x, sheet.slots.last().box.x, 0f)
        assertTrue(sheet.slots.last().box.y > sheet.slots.first().box.y)
    }

    @Test fun customBackGridAndPaperMargins() {
        val layout = Layout(listOf(portrait, landscape, portrait, landscape, portrait).map { PageGeometry(it) },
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

    @Test fun autoTwoUpKeepsMatchedPhotosUprightWhenCoverageIsEqual() {
        val settings = Options(mode = Mode.TWO)
        val tall = Layout(List(2) { PageGeometry(Size(600, 900), photo = true) }, settings).plan(0)
        assertEquals(Grid(2, 1), tall.grid)
        assertTrue(tall.size.w > tall.size.h)
        assertEquals(listOf(0, 0), tall.slots.map { it.autoTurn })
        val wide = Layout(List(2) { PageGeometry(Size(900, 600), photo = true) }, settings).plan(0)
        assertEquals(Grid(1, 2), wide.grid)
        assertTrue(wide.size.w < wide.size.h)
        assertEquals(listOf(0, 0), wide.slots.map { it.autoTurn })
    }

    @Test fun twoAcrossRotatesWidePhotosOnlyWhenAllowed() {
        val photo = PageGeometry(Size(900, 600), photo = true)
        val settings = Options(mode = Mode.ACROSS, orientation = Orientation.PORTRAIT)
        val side = Layout(List(2) { photo }, settings).plan(0)
        assertEquals(Grid(2, 1), side.grid)
        assertEquals(listOf(1, 1), side.slots.map { it.autoTurn })
        val slot = side.slots.first()
        assertTrue(photo.content(slot.box, settings, slot.autoTurn).h > photo.content(slot.box, settings).h)

        val locked = Layout(listOf(photo.copy(rotationLocked = true), photo.copy(photo = false)), settings).plan(0)
        assertEquals(listOf(0, 0), locked.slots.map { it.autoTurn })
    }

    @Test fun mixedTwoUpTurnsOnlyThePhotoThatGainsArea() {
        val photos = listOf(PageGeometry(Size(600, 900), photo = true), PageGeometry(Size(900, 600), photo = true))
        val side = Layout(photos, Options(mode = Mode.TWO)).plan(0)
        assertEquals(1, side.slots.sumOf { it.autoTurn })
        assertEquals(listOf(0, 1), side.slots.map { it.index })
    }

    @Test fun manualRotationDoesNotReorientSinglePagePaper() {
        val page = PageGeometry(Size(600, 900), photo = true, turns = 1, rotationLocked = true)
        val side = Layout(listOf(page), Options(mode = Mode.ONE)).plan(0)
        assertTrue(side.size.w < side.size.h)
        assertEquals(0, side.slots.single().autoTurn)
    }

    @Test fun manualRotationKeepsMultiUpAndAsymmetricSheetArrangement() {
        val photos = listOf(PageGeometry(Size(900, 600), photo = true),
            PageGeometry(Size(600, 900), photo = true), PageGeometry(Size(600, 900), photo = true))
        for (mode in listOf(Mode.TWO, Mode.TWO_PLUS_ONE, Mode.ONE_PLUS_TWO, Mode.FOUR)) {
            val settings = Options(mode = mode)
            val before = Layout(photos, settings)
            val side = before.plan(0)
            val slot = side.slots.first { it.index == 0 }
            val changed = photos.toMutableList()
            changed[0] = photos[0].copy(turns = (slot.autoTurn + 1) % 4, rotationLocked = true)
            val after = Layout(changed, settings).plan(0)
            assertEquals(mode.name, side.size, after.size)
            assertEquals(mode.name, side.grid, after.grid)
            assertEquals(0, after.slots.first { it.index == 0 }.autoTurn)
            assertEquals(side.slots.map { it.box }, after.slots.map { it.box })
        }
    }

    @Test fun moveArrowsFindOnlyNeighborsOnTheCurrentSide() {
        val settings = Options(mode = Mode.CUSTOM, orientation = Orientation.PORTRAIT, front = Grid(2, 2))
        val side = Layout(List(4) { PageGeometry(portrait) }, settings).plan(0)
        assertEquals(1, side.neighbor(0, 1, 0))
        assertEquals(2, side.neighbor(0, 0, 1))
        assertEquals(0, side.neighbor(1, -1, 0))
        assertEquals(0, side.neighbor(2, 0, -1))
        assertEquals(3, side.neighbor(2, 1, 0))
        assertNull(side.neighbor(0, -1, 0))
        assertNull(side.neighbor(0, 0, -1))
        assertNull(side.neighbor(0, 1, 1))
        val partial = Layout(List(3) { PageGeometry(portrait) }, settings).plan(0)
        assertNull(partial.neighbor(2, 1, 0))
        assertNull(partial.neighbor(1, 0, 1))
    }

    @Test fun twoUpArrowsSwapMatchingColumnsBetweenPrintedSides() {
        val options = Options(mode = Mode.TWO, orientation = Orientation.LANDSCAPE)
        val layout = Layout(List(4) { PageGeometry(portrait, photo = true) }, options)
        assertEquals(Grid(2, 1), layout.plan(0).grid)
        assertEquals(Grid(2, 1), layout.plan(1).grid)
        assertEquals(2, layout.swapTarget(0, 0, 1))
        assertEquals(0, layout.swapTarget(2, 0, -1))
        assertEquals(3, layout.swapTarget(1, 0, 1))
        assertEquals(1, layout.swapTarget(3, 0, -1))
        assertEquals(1, layout.swapTarget(0, 1, 0))
        assertNull(layout.swapTarget(0, 0, -1))
        assertNull(layout.swapTarget(2, 0, 1))
        assertNull(layout.swapTarget(1, 1, 0))
        assertNull(layout.swapTarget(0, 0, 1, acrossSides = false))
        val partial = Layout(List(3) { PageGeometry(portrait, photo = true) }, options)
        assertEquals(2, partial.swapTarget(0, 0, 1))
        assertNull(partial.swapTarget(1, 0, 1))
    }

    @Test fun fourUpKeepsVerticalNeighborsBeforeCrossingToNextSide() {
        val options = Options(mode = Mode.CUSTOM, orientation = Orientation.PORTRAIT, front = Grid(2, 2))
        val layout = Layout(List(8) { PageGeometry(portrait) }, options)
        assertEquals(2, layout.swapTarget(0, 0, 1))
        assertEquals(4, layout.swapTarget(2, 0, 1))
        assertEquals(2, layout.swapTarget(4, 0, -1))
        assertEquals(5, layout.swapTarget(3, 0, 1))
    }

    @Test fun stretchFillsPrintableSlot() {
        val options = Options(mode = Mode.ACROSS, orientation = Orientation.PORTRAIT)
        val page = PageGeometry(Size(600, 600), photo = true)
        val slot = Layout(listOf(page, page), options).plan(0).slots.first()
        val filled = page.copy(placement = Box(0f, 0f, 1f, 1f), rotationLocked = true)
        assertEquals(slot.box, filled.content(slot.box, options))
    }

    @Test fun stretchDoesNotChangeAutomaticSheetArrangement() {
        val page = PageGeometry(Size(900, 600), photo = true)
        val other = PageGeometry(Size(600, 900), photo = true)
        val settings = Options(mode = Mode.TWO_PLUS_ONE)
        val before = Layout(listOf(page, other, other), settings).plan(0)
        val changed = page.copy(turns = before.slots.first().autoTurn,
            placement = Box(0f, 0f, 1f, 1f), rotationLocked = true)
        val after = Layout(listOf(changed, other, other), settings).plan(0)
        assertEquals(before.size, after.size)
        assertEquals(before.grid, after.grid)
        assertEquals(before.slots.map { it.box }, after.slots.map { it.box })
    }

    @Test fun noEnlargementKeepsPhysicalImageSize() {
        val result = fit(Size(72, 144), Box(0f, 0f, 300f, 500f), enlarge = false)
        assertEquals(Box(114f, 178f, 72f, 144f), result)
    }
}

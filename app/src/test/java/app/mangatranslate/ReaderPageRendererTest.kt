package app.mangatranslate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ReaderPageRendererTest {
    @Test fun affected8192PixelPageProducesEightTextures() {
        val strips = pageSliceRanges(8192)
        assertEquals(8, strips.size)
        assertEquals(0, strips.first().first)
        assertEquals(8191, strips.last().last)
        assertTrue(strips.all { it.count() == 1024 })
    }

    @Test fun remainderIsIncludedWithoutGapsOrOverlap() {
        val strips = pageSliceRanges(8199)
        assertEquals(9, strips.size)
        assertEquals(7, strips.last().count())
        assertEquals((0 until 8199).toList(), strips.flatMap { it.toList() })
    }

    @Test fun shortImageIsNotSplitUnnecessarily() {
        assertEquals(listOf(0..499), pageSliceRanges(500))
    }
}

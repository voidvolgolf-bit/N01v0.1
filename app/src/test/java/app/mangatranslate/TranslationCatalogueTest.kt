package app.mangatranslate

import org.junit.Assert.*
import org.junit.Test

class TranslationCatalogueTest {
    @Test fun repeatedClickClosesCatalogue() {
        assertEquals("a", nextExpanded(null, "a"))
        assertNull(nextExpanded("a", "a"))
        assertEquals("b", nextExpanded("a", "b"))
    }
    @Test fun ocrOwnersCoverTallPageWithoutGap() {
        val windows = ocrWindows(8192)
        assertEquals(0, windows.first().ownerTop)
        assertEquals(8192, windows.last().ownerBottom)
        assertEquals((0 until 8192).toList(), windows.flatMap { (it.ownerTop until it.ownerBottom).toList() })
        assertTrue(windows.all { it.top <= it.ownerTop && it.bottom >= it.ownerBottom && it.bottom - it.top <= 1720 })
    }
}

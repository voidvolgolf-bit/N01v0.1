package app.mangatranslate

import org.junit.Assert.*
import org.junit.Test

class GeminiLibraryTest {
    @Test fun responseIsMappedByIdAndNotByOrder() {
        assertEquals(listOf("Привет", "Как дела?"), GeminiTranslator.parse("""[{"id":1,"text":"Как дела?"},{"id":0,"text":"Привет"}]""", 2))
    }
    @Test(expected = IllegalArgumentException::class)
    fun duplicateIdsAreRejected() {
        GeminiTranslator.parse("""[{"id":0,"text":"Привет"},{"id":0,"text":"Пока"}]""", 2)
    }
    @Test(expected = IllegalArgumentException::class)
    fun incompleteResponsesAreRejected() {
        GeminiTranslator.parse("""[{"id":0,"text":"Привет"}]""", 2)
    }
    @Test fun sameSeriesIsNotDuplicatedAcrossUrlVariants() {
        assertEquals(MangaLibrary.key(MangaItem("/comics/abc", "A", source = "Asura Scans")),
            MangaLibrary.key(MangaItem("https://asurascans.com/comics/abc/", "A", source = "Asura Scans")))
        assertNotEquals(MangaLibrary.key(MangaItem("abc", "A")), MangaLibrary.key(MangaItem("abc", "A", source = "Asura Scans")))
    }
}

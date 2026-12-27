package codelab.lector.library

import codelab.lector.data.db.BookFile
import org.junit.Assert.assertEquals
import org.junit.Test

class PartialMatchTest {
    private fun group(folder: String, vararg seconds: Int) = FileGroup(
        folder,
        seconds.map { BookFile(bookId = "", relativePath = "$it.mp3", sortIndex = 0, durationMs = it * 1_000L, sizeBytes = it * 10L) },
    )

    private fun matches(olds: List<FileGroup>, news: List<FileGroup>) = partialMatches(olds, news).mapValues { it.value.old }

    @Test
    fun aMovedBookNeedsMoreThanHalf() {
        assertEquals(mapOf(0 to 0), matches(listOf(group("/a", 1, 2, 3)), listOf(group("/b", 1, 2))))
        assertEquals(emptyMap<Int, Int>(), matches(listOf(group("/a", 1, 2)), listOf(group("/b", 1))))
        assertEquals(mapOf(0 to 0), matches(listOf(group("/a", 1, 2)), listOf(group("/a", 1))))
    }

    @Test
    fun splitAndMergedFilesAreNotTheSameBook() {
        assertEquals(emptyMap<Int, Int>(), matches(listOf(group("/a", 1, 2, 3)), listOf(group("/a", 1, 2), group("/a", 3))))
        assertEquals(emptyMap<Int, Int>(), matches(listOf(group("/a", 1, 2), group("/a", 3)), listOf(group("/a", 1, 2, 3))))
    }

    @Test
    fun aFileTakenElsewhereDoesNotCount() {
        assertEquals(mapOf(0 to 0), matches(listOf(group("/a", 1, 2, 3)), listOf(group("/a", 1, 2), group("/heard", 3))))
    }

    @Test
    fun twoEquallyGoodGiveNone() {
        assertEquals(emptyMap<Int, Int>(), matches(listOf(group("/a", 1, 2, 3)), listOf(group("/b", 1, 2), group("/c", 1, 2))))
        assertEquals(emptyMap<Int, Int>(), matches(listOf(group("/a", 1, 2, 3), group("/b", 1, 2, 4)), listOf(group("/c", 1, 2))))
    }

    @Test
    fun unknownSizesDoNotMatch() {
        val unknown = FileGroup("/a", group("/a", 1, 2).files.map { it.copy(sizeBytes = 0) })
        assertEquals(emptyMap<Int, Int>(), matches(listOf(unknown), listOf(group("/a", 1))))
    }
}

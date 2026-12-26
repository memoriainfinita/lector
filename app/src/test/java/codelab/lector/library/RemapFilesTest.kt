package codelab.lector.library

import codelab.lector.data.db.BookFile
import org.junit.Assert.assertEquals
import org.junit.Test

class RemapFilesTest {
    private fun file(path: String, seconds: Int, size: Long = seconds * 10L) =
        BookFile(bookId = "b", relativePath = path, sortIndex = 0, durationMs = seconds * 1_000L, sizeBytes = size)

    @Test
    fun unchangedFilesStay() {
        val files = listOf(file("01.mp3", 100), file("02.mp3", 200))
        assertEquals(mapOf("01.mp3" to "01.mp3", "02.mp3" to "02.mp3"), remapFiles(files, files))
    }

    @Test
    fun renumberedFilesFollowTheirContentAndNotTheirName() {
        val old = listOf(file("01.mp3", 100), file("02.mp3", 200))
        val new = listOf(file("01.mp3", 30), file("02.mp3", 100), file("03.mp3", 200))
        assertEquals(mapOf("01.mp3" to "02.mp3", "02.mp3" to "03.mp3"), remapFiles(old, new))
    }

    @Test
    fun identicalFilesArePairedInOrder() {
        val old = listOf(file("a1.mp3", 100), file("a2.mp3", 100), file("a3.mp3", 100))
        val new = listOf(file("b1.mp3", 100), file("b2.mp3", 100), file("b3.mp3", 100))
        assertEquals(mapOf("a1.mp3" to "b1.mp3", "a2.mp3" to "b2.mp3", "a3.mp3" to "b3.mp3"), remapFiles(old, new))
    }

    @Test
    fun editedTagsKeepTheFileInItsPlace() {
        val old = listOf(file("01.mp3", 100), file("02.mp3", 100))
        val new = listOf(file("01.mp3", 100, size = 5_001), file("02.mp3", 100, size = 5_002))
        assertEquals(mapOf("01.mp3" to "01.mp3", "02.mp3" to "02.mp3"), remapFiles(old, new))
    }

    @Test
    fun renumberedAndRetaggedFilesFollowTheirDuration() {
        val old = listOf(file("01.mp3", 100), file("02.mp3", 200))
        val new = listOf(file("01.mp3", 30, size = 1), file("02.mp3", 100, size = 2), file("03.mp3", 200, size = 3))
        assertEquals(mapOf("01.mp3" to "02.mp3", "02.mp3" to "03.mp3"), remapFiles(old, new))
    }

    @Test
    fun unknownSizesUseTheDuration() {
        val old = listOf(file("CD1/01.mp3", 100, size = 0), file("CD2/01.mp3", 200, size = 0))
        val new = listOf(file("Disc 1/01.mp3", 100), file("Disc 2/01.mp3", 200))
        assertEquals(mapOf("CD1/01.mp3" to "Disc 1/01.mp3", "CD2/01.mp3" to "Disc 2/01.mp3"), remapFiles(old, new))
    }

    @Test
    fun unknownDurationsAreNotPairedByDuration() {
        assertEquals(emptyMap<String, String>(), remapFiles(listOf(file("a.wma", 0, size = 1)), listOf(file("b.wma", 0, size = 2))))
    }

    @Test
    fun aFileThatIsGoneHasNoPlace() {
        assertEquals(mapOf("01.mp3" to "01.mp3"), remapFiles(listOf(file("01.mp3", 100), file("02.mp3", 200)), listOf(file("01.mp3", 100))))
    }
}

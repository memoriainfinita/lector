package codelab.lector.library

import codelab.lector.data.db.BookFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileMovesTest {
    private fun file(path: String, seconds: Int, size: Long = seconds * 10L) =
        BookFile(bookId = "b", relativePath = path, sortIndex = 0, durationMs = seconds * 1_000L, sizeBytes = size)

    private val three = listOf(file("01.mp3", 100), file("02.mp3", 200), file("03.mp3", 300))
    private val renumbered = listOf(file("01.mp3", 100), file("02.mp3", 300))
    private val lost02 = "/2000/200000/02.mp3"

    @Test
    fun aNoteOfALostFileIsSetApartFromTheOneThatTakesItsName() {
        val moves = FileMoves(three, renumbered)
        assertEquals(mapOf("02.mp3" to lost02, "03.mp3" to "02.mp3"), moves.follow(setOf("01.mp3", "02.mp3", "03.mp3")))
        assertEquals("02.mp3", originalPath(lost02))
        // En la búsqueda siguiente sigue apartada.
        assertFalse(FileMoves(renumbered, renumbered).changed)
        assertEquals(emptyMap<String, String>(), FileMoves(renumbered, renumbered).follow(setOf(lost02)))
    }

    @Test
    fun itReconnectsByItsContentUnderAnyName() {
        assertEquals(mapOf(lost02 to "02.mp3", "02.mp3" to "03.mp3"), FileMoves(renumbered, three).follow(setOf(lost02, "02.mp3")))
        val back = renumbered + file("Extra.mp3", 200)
        assertEquals(mapOf(lost02 to "Extra.mp3"), FileMoves(renumbered, back).follow(setOf(lost02)))
    }

    @Test
    fun anotherFileWithItsNameDoesNotReconnectIt() {
        val old = listOf(file("01.mp3", 100), file("03.mp3", 300))
        val new = listOf(file("01.mp3", 100), file("02.mp3", 250), file("03.mp3", 300))
        assertEquals(emptyMap<String, String>(), FileMoves(old, new).follow(setOf(lost02)))
    }

    @Test
    fun aNoteThatHadNoFileIsSetApartOnlyIfItsNameIsTaken() {
        val old = listOf(file("01.mp3", 100), file("03.mp3", 300))
        assertEquals(mapOf("02.mp3" to "/0/0/02.mp3"), FileMoves(old, renumbered).follow(setOf("02.mp3")))
        assertEquals(emptyMap<String, String>(), FileMoves(old, three).follow(setOf("02.mp3")))
        assertEquals(mapOf("/0/0/02.mp3" to "02.mp3"), FileMoves(old, three).follow(setOf("/0/0/02.mp3")))
    }

    @Test
    fun thePositionOfALostFileGoesToTheNextOrTheLast() {
        val moves = FileMoves(three, renumbered)
        assertEquals(FilePlace("02.mp3", 0), moves.place("02.mp3", 5_000))
        assertEquals(FilePlace("02.mp3", 5_000), moves.place("03.mp3", 5_000))
        assertEquals(FilePlace("02.mp3", 0), FileMoves(three, three.take(2)).place("03.mp3", 5_000))
        assertNull(moves.place("other.mp3", 5_000))
        val left = moves.leftBehind("b", "02.mp3", 5_000, 7, listOf(0, 4_000, 9_000))!!
        assertEquals(listOf(lost02, 4_000L, 5_000L, 7L), listOf(left.file, left.startMs, left.positionMs, left.updatedAt))
        assertNull(moves.leftBehind("b", "03.mp3", 5_000, 7, emptyList()))
        assertTrue(moves.changed)
    }
}

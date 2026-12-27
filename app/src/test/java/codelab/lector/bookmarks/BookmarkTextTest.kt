package codelab.lector.bookmarks

import codelab.lector.data.db.Bookmark
import org.junit.Assert.assertEquals
import org.junit.Test

class BookmarkTextTest {
    private fun row(file: String, bookMs: Long?) =
        BookmarkRow(Bookmark("m", "b", file, 2_069_000, title = "Idea", createdAt = 1, updatedAt = 1), emptyList(), bookMs, null, null)

    @Test
    fun aLostFileShowsTheNameItHadAndThePointInIt() {
        val rows = listOf(row("01.mp3", 822_000), row("/200/200000/CD1/02.mp3", null), row("03.mp3", null))
        assertEquals("Libro\n13:42 · Idea\n02 · 34:29 · Idea\n03 · 34:29 · Idea", bookmarksText(listOf("Libro" to rows), "Pausa"))
    }
}

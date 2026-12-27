package codelab.lector.bookmarks

import codelab.lector.data.db.BookmarkKind
import codelab.lector.library.originalPath
import codelab.lector.library.stemOf
import codelab.lector.ui.formatDuration

/** "02 · 34:29": nombre que tenía el archivo del marcador y punto dentro de él, si ya no está en el libro. */
val BookmarkRow.lostPlace: String?
    get() = if (bookMs != null) null
    else stemOf(originalPath(bookmark.file).substringAfterLast('/')) + " · " + formatDuration(bookmark.positionMs)

/**
 * Marcadores como texto (Copiar texto y Exportar; lienzo `Export-Sheet`): título del libro y, por
 * cada marcador, "13:42 · título" ("02 · 34:29 · título" si su archivo ya no está), la nota y los tags con #. Los libros, separados por una línea.
 * [pauseLabel]: el título del marcador de pausa ("Pausa diferida").
 */
fun bookmarksText(groups: List<Pair<String, List<BookmarkRow>>>, pauseLabel: String): String =
    groups.joinToString("\n\n") { (bookTitle, rows) ->
        (listOf(bookTitle) + rows.map { bookmarkLines(it, pauseLabel) }).joinToString("\n")
    }

private fun bookmarkLines(row: BookmarkRow, pauseLabel: String): String {
    val mark = row.bookmark
    val title = if (mark.kind == BookmarkKind.PAUSE) pauseLabel else mark.title
    val head = listOfNotNull(row.bookMs?.let(::formatDuration) ?: row.lostPlace, title).joinToString(" · ")
    val tags = row.tags.joinToString(" ") { "#" + it.name.replace(' ', '_') }.ifEmpty { null }
    return listOfNotNull(head, mark.note, tags).joinToString("\n")
}

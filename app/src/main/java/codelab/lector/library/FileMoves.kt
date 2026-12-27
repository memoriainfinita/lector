package codelab.lector.library

import codelab.lector.data.db.BookFile
import codelab.lector.data.db.SegmentPosition
import kotlin.math.abs

/**
 * Referencia de un marcador o de una posición por tramo a un archivo que ya no está en el libro:
 * "/tamaño/duración/ruta". Nunca es una ruta relativa válida: no coincide con ningún archivo del libro,
 * aunque otro lleve ahora su nombre. Con el tamaño y la duración se reconoce el archivo si vuelve.
 */
private val Detached = Regex("^/(\\d+)/(\\d+)/(.+)$")

fun detachedRef(file: BookFile): String = "/${file.sizeBytes}/${file.durationMs}/${file.relativePath}"

fun isDetached(ref: String): Boolean = Detached.matches(ref)

/** Ruta que tenía el archivo de [ref], esté o no apartado. */
fun originalPath(ref: String): String = Detached.find(ref)?.groupValues?.get(3) ?: ref

/** Punto dentro de un archivo, por su ruta relativa. */
data class FilePlace(val file: String, val ms: Long)

/**
 * Paso de los archivos [old] de un libro a los [new], los dos en el orden del libro. La misma regla para la
 * búsqueda, el reproductor y la importación.
 */
class FileMoves(private val old: List<BookFile>, new: List<BookFile>) {
    /** Ruta antigua → nueva ([remapFiles]). */
    val paths: Map<String, String> = remapFiles(old, new)
    private val taken = paths.values.toSet()
    private val gone = old.filter { it.relativePath !in paths }.associateBy { it.relativePath }
    private val arrived = new.filter { it.relativePath !in taken }

    val changed: Boolean = gone.isNotEmpty() || arrived.isNotEmpty() || paths.any { (from, to) -> from != to }

    /**
     * Referencias que cambian: siguen a su archivo, se apartan si ya no está o vuelven a él si ha vuelto.
     * Una sin apartar cuyo archivo ya faltaba antes solo se aparta si otro archivo toma su nombre.
     */
    fun follow(refs: Set<String>): Map<String, String> {
        val out = mutableMapOf<String, String>()
        for (ref in refs) {
            if (isDetached(ref)) continue
            val to = paths[ref] ?: gone[ref]?.let(::detachedRef) ?: if (ref in taken) "/0/0/$ref" else ref
            if (to != ref) out[ref] = to
        }
        val free = arrived.toMutableList()
        val waiting = refs.filter(::isDetached).toMutableList()
        fun reconnect(same: (BookFile, BookFile) -> Boolean) = waiting.removeAll { ref ->
            val file = parse(ref)
            val n = free.firstOrNull { same(file, it) } ?: return@removeAll false
            free.remove(n)
            out[ref] = n.relativePath
            true
        }
        reconnect { o, n -> o.relativePath == n.relativePath && sameContent(o, n) }
        reconnect(::sameContent)
        // Etiquetas editadas mientras faltaba, o apartado sin conocer su tamaño.
        reconnect { o, n -> o.relativePath == n.relativePath && if (o.durationMs > 0) sameDuration(o, n) else o.sizeBytes == 0L }
        return out
    }

    /**
     * Dónde queda la posición [ms] de [file]. Si su archivo ya no está, al inicio del siguiente que quede o, si
     * no hay, del último. Null si el archivo no era del libro o no queda ninguno.
     */
    fun place(file: String, ms: Long): FilePlace? {
        paths[file]?.let { return FilePlace(it, ms) }
        val index = old.indexOfFirst { it.relativePath == file }
        if (index < 0) return null
        val next = old.drop(index + 1).firstNotNullOfOrNull { paths[it.relativePath] }
            ?: old.take(index).asReversed().firstNotNullOfOrNull { paths[it.relativePath] }
        return next?.let { FilePlace(it, 0) }
    }

    /**
     * La posición que se queda en un archivo que ya no está, para que vuelva con él. Null si el archivo sigue o
     * si estaba en su inicio. [starts]: inicios de los capítulos del archivo.
     */
    fun leftBehind(bookId: String, file: String, ms: Long, at: Long, starts: List<Long>): SegmentPosition? {
        val lost = gone[file] ?: return null
        if (ms <= 0) return null
        return SegmentPosition(bookId, detachedRef(lost), starts.lastOrNull { it <= ms } ?: 0, ms, at)
    }

    private fun parse(ref: String): BookFile {
        val (size, duration, path) = Detached.find(ref)!!.destructured
        return BookFile(bookId = "", relativePath = path, sortIndex = 0, durationMs = duration.toLong(), sizeBytes = size.toLong())
    }
}

fun sameDuration(a: BookFile, b: BookFile): Boolean = abs(a.durationMs - b.durationMs) <= DurationToleranceMs

/** El mismo audio con seguridad: tamaño conocido e igual, y la misma duración. */
fun sameContent(a: BookFile, b: BookFile): Boolean = a.sizeBytes > 0 && a.sizeBytes == b.sizeBytes && sameDuration(a, b)

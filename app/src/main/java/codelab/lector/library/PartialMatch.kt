package codelab.lector.library

import codelab.lector.data.db.BookFile

/** Archivos de un libro con la carpeta a la que son relativos. */
class FileGroup(base: String, val files: List<BookFile>) {
    /** Carpeta donde está cada archivo. */
    val folders: List<String> = files.map { parentOf(normalizePath("$base/${it.relativePath}")) }
}

/**
 * Libro antiguo que corresponde a uno nuevo. [absorbed]: los otros antiguos con archivos en él, que ceden.
 * [inPlace]: conserva algún archivo en la misma carpeta.
 */
data class PartialMatch(val old: Int, val absorbed: List<Int>, val inPlace: Boolean)

/**
 * Libros que han perdido o ganado archivos: por los que conservan (tamaño y duración, con cualquier nombre).
 * Es el mismo si los que quedan están juntos en un solo libro, sin archivos de otro. Con alguno en la misma
 * carpeta basta uno; si no, más de la mitad de los del mayor de los dos. Unir, separar o cambiar de clase
 * reparten o juntan archivos de varios libros: no entran. Con dos igual de buenos, ninguno.
 *
 * [yields]: el segundo antiguo cede ante el primero (un duplicado sin empezar). Devuelve índice del nuevo →
 * su antiguo.
 */
fun partialMatches(olds: List<FileGroup>, news: List<FileGroup>, yields: (Int, Int) -> Boolean = { _, _ -> false }): Map<Int, PartialMatch> {
    class Shared(val pairs: Map<Int, Int>, val placed: Set<Int>)

    val bySize = mutableMapOf<Long, MutableSet<Int>>()
    news.forEachIndexed { n, group -> group.files.forEach { if (it.sizeBytes > 0) bySize.getOrPut(it.sizeBytes) { mutableSetOf() } += n } }

    fun shared(old: FileGroup, new: FileGroup): Shared {
        val pairs = mutableMapOf<Int, Int>()
        fun pair(same: (Int, Int) -> Boolean) = old.files.indices.forEach { o ->
            if (o in pairs) return@forEach
            val n = new.files.indices.firstOrNull { it !in pairs.values && sameContent(old.files[o], new.files[it]) && same(o, it) }
            if (n != null) pairs[o] = n
        }
        pair { o, n -> old.files[o].relativePath == new.files[n].relativePath }
        pair { _, _ -> true }
        return Shared(pairs, pairs.filter { (o, n) -> old.folders[o] == new.folders[n] }.keys)
    }

    // Antiguo → nuevo → lo que comparten.
    val all = olds.map { old ->
        old.files.flatMap { bySize[it.sizeBytes].orEmpty() }.distinct()
            .associateWith { shared(old, news[it]) }.filterValues { it.pairs.isNotEmpty() }
    }

    fun match(o: Int, n: Int): PartialMatch? {
        val s = all[o].getValue(n)
        val inPlace = s.placed.isNotEmpty()
        // En su carpeta, uno que se haya llevado a otro sitio no cuenta como repartido.
        val rest = if (inPlace) all[o].values.flatMap { it.placed } else all[o].values.flatMap { it.pairs.keys }
        if (!s.pairs.keys.containsAll(rest)) return null
        if (!inPlace && s.pairs.size * 2 <= maxOf(olds[o].files.size, news[n].files.size)) return null
        val others = olds.indices.filter { it != o && n in all[it] }
        val mine = s.pairs.values.toSet()
        val absorbed = others.filter { yields(o, it) }
        if ((others - absorbed.toSet()).any { !mine.containsAll(all[it].getValue(n).pairs.values) }) return null
        return PartialMatch(o, absorbed, inPlace)
    }

    fun <T> List<T>.singleBest(rank: (T) -> Pair<Boolean, Int>): T? {
        val order = compareBy<Pair<Boolean, Int>>({ it.first }, { it.second })
        val top = map(rank).maxWithOrNull(order) ?: return null
        return singleOrNull { rank(it) == top }
    }

    // Cada antiguo elige su nuevo (el de su carpeta, el que más conserva) y cada nuevo, entre los que lo eligen.
    val chosen = olds.indices.mapNotNull { o ->
        all[o].keys.mapNotNull { n -> match(o, n)?.let { n to it } }.singleBest { (n, m) -> m.inPlace to all[o].getValue(n).pairs.size }
    }
    return chosen.groupBy({ it.first }, { it.second }).mapNotNull { (n, matches) ->
        val absorbed = matches.flatMap { it.absorbed }.toSet()
        matches.filter { it.old !in absorbed }.singleBest { it.inPlace to all[it.old].getValue(n).pairs.size }?.let { n to it }
    }.toMap()
}

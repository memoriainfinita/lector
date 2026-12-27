package codelab.lector.library

import codelab.lector.data.db.Book
import codelab.lector.data.db.BookFile
import codelab.lector.data.db.ChapterInfo
import codelab.lector.data.db.CoverSource
import codelab.lector.data.db.Correction
import codelab.lector.data.db.CorrectionType
import codelab.lector.data.db.FileMeta
import codelab.lector.data.db.FolderRule
import java.io.File
import kotlin.math.abs

/** Margen para reconocer un libro movido y renombrado por su duración. */
const val DurationToleranceMs = 1_000L

/**
 * Aplica las correcciones (unir / separar) en orden de creación sobre lo detectado.
 * Una corrección cuyos libros ya no aparecen se ignora; sigue guardada.
 */
fun applyCorrections(books: List<DetectedBook>, corrections: List<Correction>): List<DetectedBook> {
    var result = books
    for (c in corrections.sortedBy { it.createdAt }) {
        result = when (c.type) {
            CorrectionType.MERGE -> merge(result, c.identityKeys)
            CorrectionType.SPLIT -> split(result, c.identityKeys.firstOrNull(), c.splitStartFiles)
        }
    }
    return result
}

private fun merge(books: List<DetectedBook>, keys: List<String>): List<DetectedBook> {
    val members = keys.mapNotNull { k -> books.firstOrNull { it.identityKey == k } }
    if (members.size < 2) return books
    val base = members.first()
    val parts = members.flatMap { m ->
        m.parts.map { p -> p.copy(relativePath = relativeTo(base.folderPath, p.file.path)) }
    }
    val merged = base.copy(
        identityKey = sha256("merge\n" + keys.joinToString("\n")),
        path = base.folderPath,
        parts = parts,
        wholeFolder = false,
    )
    val index = books.indexOf(base)
    return books.filterNot { it in members }.toMutableList().apply { add(index.coerceAtMost(size), merged) }
}

private fun split(books: List<DetectedBook>, key: String?, startFiles: List<String>): List<DetectedBook> {
    val book = books.firstOrNull { it.identityKey == key } ?: return books
    val segments = mutableListOf<MutableList<BookPart>>()
    for (part in book.parts) {
        if (segments.isEmpty() || part.relativePath in startFiles) segments += mutableListOf<BookPart>()
        segments.last() += part
    }
    if (segments.size < 2) return books
    val split = segments.map { parts ->
        book.copy(
            identityKey = sha256("split\n" + book.identityKey + "\n" + parts.first().relativePath),
            path = if (parts.size == 1) parts.first().file.path else book.folderPath,
            parts = parts,
            wholeFolder = false,
        )
    }
    // Con el mismo título (el álbum de todas las partes), cada uno lleva su número: "… (2/3)".
    val pieces = if (split.map { it.detectedTitle() }.distinct().size == split.size) split
    else split.mapIndexed { i, piece -> piece.copy(partLabel = "${i + 1}/${split.size}") }
    val index = books.indexOf(book)
    return books.toMutableList().apply { removeAt(index); addAll(index, pieces) }
}

/**
 * Correcciones cuyos libros ya no aparecen con su firma (movidos, carpeta renombrada), con las firmas de ahora;
 * solo las que cambian. Se reconocen por los archivos (nombre y tamaño) de los libros que salieron de ellas
 * ([books] y [files], la base): al unir, los libros detectados que juntos tienen exactamente esos archivos, en
 * su orden; al separar, el que los tiene todos. Las firmas que salen de una corrección cambiada (libro unido,
 * trozos) pasan a las siguientes. Si han perdido o ganado archivos, por los que conservan en su carpeta; los
 * trozos empiezan entonces en el primer archivo que les queda. Si no se reconocen, o el resultado ya no está en
 * la base (cadenas de correcciones), la corrección queda como está. [blank]: como en [reconcile].
 */
fun followCorrections(
    raw: List<DetectedBook>, corrections: List<Correction>, books: List<Book>, files: Map<String, List<BookFile>>, blank: Set<String> = emptySet(),
): List<Correction> {
    fun entriesOf(fs: List<BookFile>) = fs.sortedBy { it.sortIndex }.map { it.relativePath.substringAfterLast('/') to it.sizeBytes }
    fun DetectedBook.entries() = parts.map { it.file.name to it.file.meta.sizeBytes }
    fun mergedKey(keys: List<String>) = sha256("merge\n" + keys.joinToString("\n"))
    fun pieceKey(key: String, first: String) = sha256("split\n$key\n$first")

    // Un libro que sigue siendo otro de la base (copia de una parte en otro sitio) no es una parte movida.
    val known = books.map { it.identityKey }.toSet()
    var detected = raw
    val renamed = mutableMapOf<String, String>()
    val changed = mutableListOf<Correction>()
    for (c in corrections.sortedBy { it.createdAt }) {
        var current = c.copy(identityKeys = c.identityKeys.map { renamed[it] ?: it })
        val present = detected.map { it.identityKey }.toSet()
        if (current.identityKeys.any { it !in present }) {
            val candidates = detected.filter { it.identityKey in current.identityKeys || it.identityKey !in known }
            val results = when (c.type) {
                CorrectionType.MERGE -> books.filter { it.identityKey == mergedKey(c.identityKeys) }
                CorrectionType.SPLIT -> books.filter { b ->
                    val first = files[b.id]?.minByOrNull { it.sortIndex } ?: return@filter false
                    b.identityKey == pieceKey(c.identityKeys.first(), first.relativePath)
                }
            }
            val wanted = results.flatMap { entriesOf(files[it.id].orEmpty()) }
            if (wanted.isNotEmpty() && wanted.none { it.second <= 0 }) {
                val found = when (c.type) {
                    CorrectionType.MERGE -> {
                        val counts = wanted.groupingBy { it }.eachCount()
                        val members = candidates.filter { d -> d.entries().groupingBy { it }.eachCount().all { (e, n) -> (counts[e] ?: 0) >= n } }
                        val union = members.flatMap { it.entries() }.groupingBy { it }.eachCount()
                        if (members.size >= 2 && union == counts) members.sortedBy { wanted.indexOf(it.entries().first()) }.map { it.identityKey } else null
                    }
                    CorrectionType.SPLIT -> candidates.singleOrNull { it.contentKey() == contentKey(wanted) }?.let { listOf(it.identityKey) }
                }
                if (found != null) current = current.copy(identityKeys = found)
                else {
                    // Los duplicados que salieron al perder un archivo no son otros libros.
                    val ignore = if (results.any { it.inaccessible }) books.filter { it.id in blank }.map { it.identityKey }.toSet() else emptySet()
                    val near = detected.filter { it.identityKey in current.identityKeys || it.identityKey !in known || it.identityKey in ignore }
                    current = followByRemaining(current, near, results, files) ?: current
                }
            }
        }
        if (current.identityKeys != c.identityKeys) {
            changed += current
            when (c.type) {
                CorrectionType.MERGE -> renamed[mergedKey(c.identityKeys)] = mergedKey(current.identityKeys)
                CorrectionType.SPLIT -> {
                    val book = detected.firstOrNull { it.identityKey == current.identityKeys.first() }
                    val first = book?.parts?.firstOrNull()?.relativePath
                    // Los trozos, en orden, con el archivo en que empezaban y en el que empiezan.
                    val before = books.filter { b -> files[b.id]?.minByOrNull { it.sortIndex }?.let { b.identityKey == pieceKey(c.identityKeys.first(), it.relativePath) } == true }
                        .flatMap { files[it.id].orEmpty() }
                    val moves = if (book == null) emptyMap() else remapFiles(before, book.toFiles(""))
                    (listOfNotNull(first) + c.splitStartFiles).forEach { f ->
                        val to = moves[f]?.takeIf { it == first || it in current.splitStartFiles } ?: f
                        renamed[pieceKey(c.identityKeys.first(), f)] = pieceKey(current.identityKeys.first(), to)
                    }
                }
            }
        }
        detected = applyCorrections(detected, listOf(current))
    }
    return changed
}

/**
 * [c] con las firmas de sus libros cuando han perdido o ganado archivos. [results]: los libros que salieron de
 * ella. Cada parte es el candidato que conserva alguno de sus archivos en la misma carpeta. Null si no se
 * reconocen dos partes al unir, o el libro o dos trozos al separar.
 */
private fun followByRemaining(c: Correction, candidates: List<DetectedBook>, results: List<Book>, files: Map<String, List<BookFile>>): Correction? {
    class Origin(val book: Book, val file: BookFile, val folder: String)
    val origins = results.flatMap { b ->
        val group = FileGroup(baseFolder(b), files[b.id].orEmpty().sortedBy { it.sortIndex })
        group.files.mapIndexed { i, f -> Origin(b, f, group.folders[i]) }
    }
    // Por candidato: archivo suyo → de dónde viene.
    val kept = candidates.associateWith { d ->
        val free = origins.toMutableList()
        val placed = d.group()
        placed.files.mapIndexedNotNull { i, f ->
            val same = free.filter { it.folder == placed.folders[i] && sameContent(it.file, f) }
            (same.firstOrNull { it.file.relativePath == f.relativePath } ?: same.firstOrNull())?.also { free.remove(it) }?.let { f to it }
        }
    }.filterValues { it.isNotEmpty() }
    return when (c.type) {
        CorrectionType.MERGE -> {
            val members = kept.entries.sortedBy { (_, pairs) -> pairs.minOf { (_, o) -> origins.indexOf(o) } }.map { it.key.identityKey }
            if (members.size < 2) null else c.copy(identityKeys = members)
        }
        CorrectionType.SPLIT -> {
            val (book, pairs) = kept.entries.singleOrNull() ?: return null
            // Primer archivo que le queda a cada trozo, en el orden del libro; el del principio no se guarda.
            val starts = pairs.distinctBy { (_, o) -> o.book.id }.map { (f, _) -> f.relativePath }
            if (starts.size < 2) null else c.copy(identityKeys = listOf(book.identityKey), splitStartFiles = starts.drop(1))
        }
    }
}

private fun relativeTo(base: String, path: String): String =
    File(base).toPath().relativize(File(path).toPath()).toString().replace(File.separatorChar, '/')

/** Carpeta base de las rutas relativas de un libro: la suya o, si el libro es un archivo, la que lo contiene. */
fun baseFolder(book: Book): String = baseFolder(book.path)

fun baseFolder(path: String): String = if (extensionOf(path) in AudioExtensions) parentOf(path) else path

/** Dónde queda un archivo tras el escaneo: libro y ruta relativa dentro de él. */
data class Placement(val bookId: String, val relativePath: String)

/**
 * Libro que ya no aparece pero cuyos archivos siguen, ahora en otros libros (cambio de clase):
 * adónde va cada uno de sus archivos. Null si falta alguno: entonces queda inaccesible.
 */
fun regroup(base: String, relativePaths: List<String>, placements: Map<String, Placement>): Map<String, Placement>? {
    if (relativePaths.isEmpty()) return null
    return relativePaths.associateWith { placements[normalizePath("$base/$it")] ?: return null }
}

/**
 * Ruta sin "." ni "..": un libro unido con otra carpeta guarda sus archivos como "../Vol 2/01.mp3".
 * Con "/" siempre, como las rutas del móvil (File.normalize usaría "\" en las pruebas en Windows).
 */
fun normalizePath(path: String): String {
    val out = ArrayDeque<String>()
    for (segment in path.split('/')) {
        when (segment) {
            "", "." -> Unit
            ".." -> out.removeLastOrNull()
            else -> out.addLast(segment)
        }
    }
    return (if (path.startsWith("/")) "/" else "") + out.joinToString("/")
}

/**
 * Dónde están ahora los archivos de un libro: ruta relativa antigua → nueva. Sin entrada, el que ya no está.
 * De más a menos seguro: misma ruta sin cambios; mismo tamaño y duración (renombrado); misma ruta y duración
 * (etiquetas editadas); misma duración, si se conoce; misma ruta. La ruta sola va al final: al renumerar,
 * "02.mp3" puede ser ahora otro archivo. Los iguales entre sí se emparejan en orden.
 */
fun remapFiles(old: List<BookFile>, new: List<BookFile>): Map<String, String> {
    val left = old.toMutableList()
    val free = new.toMutableList()
    val out = mutableMapOf<String, String>()
    fun pair(same: (BookFile, BookFile) -> Boolean) = left.removeAll { o ->
        val n = free.firstOrNull { same(o, it) } ?: return@removeAll false
        free.remove(n)
        out[o.relativePath] = n.relativePath
        true
    }
    fun samePath(o: BookFile, n: BookFile) = o.relativePath == n.relativePath
    fun sizesKnown(o: BookFile, n: BookFile) = o.sizeBytes > 0 && n.sizeBytes > 0
    pair { o, n -> samePath(o, n) && if (sizesKnown(o, n)) o.sizeBytes == n.sizeBytes else sameDuration(o, n) }
    pair(::sameContent)
    pair { o, n -> samePath(o, n) && sameDuration(o, n) }
    pair { o, n -> o.durationMs > 0 && n.durationMs > 0 && sameDuration(o, n) }
    pair(::samePath)
    return out
}

/** Inicio del tramo de un archivo que contiene [ms], en ms del archivo: su capítulo, o 0 sin capítulos. */
fun segmentStart(chapters: List<ChapterInfo>, ms: Long): Long = chapters.lastOrNull { it.startMs <= ms }?.startMs ?: 0

data class Match(val detected: DetectedBook, val existing: Book?)

/** [replaced]: duplicados sin empezar cuyo sitio toma el libro de siempre. */
data class Reconciliation(val matches: List<Match>, val missing: List<Book>, val replaced: List<Book> = emptyList())

/** Los archivos de un libro detectado, como los guardaría la base. */
fun DetectedBook.toFiles(bookId: String): List<BookFile> = parts.mapIndexed { i, part ->
    BookFile(bookId = bookId, relativePath = part.relativePath, sortIndex = i, durationMs = part.file.meta.durationMs, sizeBytes = part.file.meta.sizeBytes)
}

private fun DetectedBook.group() = FileGroup(folderPath, toFiles(""))

/**
 * Huella del contenido: nombre y tamaño de cada archivo, sin carpetas. No cambia al mover el libro ni al
 * renombrar su carpeta. Null si falta algún tamaño (libros importados de otro móvil).
 */
fun contentKey(files: List<Pair<String, Long>>): String? =
    if (files.isEmpty() || files.any { it.second <= 0 }) null
    else files.map { (path, size) -> path.substringAfterLast('/') + "\u0000" + size }.sorted().joinToString("\n")

fun DetectedBook.contentKey(): String? = contentKey(parts.map { it.file.name to it.file.meta.sizeBytes })

/**
 * Por firma entre todos los libros (uno movido desde una carpeta quitada se reconecta); si no, por
 * contenido ([contents]: id del libro → [contentKey]) también entre todos; si no, por los archivos que
 * conserva ([files], la base; [partialMatches]); si no, por duración ±1 s
 * entre los que no han aparecido, solo si las dos se conocen (mayores que 0). Solo los de [folders] entran por duración y quedan como perdidos:
 * los de una carpeta quitada no se tocan.
 *
 * [blank]: libros sin empezar y sin notas. Uno así cede su sitio a un libro perdido de la misma carpeta que
 * conserva archivos en él: es el duplicado que salía al borrar un archivo.
 */
fun reconcile(detected: List<DetectedBook>, existing: List<Book>, folders: List<String>, contents: Map<String, String> = emptyMap(),
    files: Map<String, List<BookFile>> = emptyMap(), blank: Set<String> = emptySet(),
): Reconciliation {
    val unmatched = existing.toMutableList()
    val byIdentity = detected.associateWith { d ->
        unmatched.firstOrNull { it.identityKey == d.identityKey }?.also { unmatched.remove(it) }
    }
    // Los mismos archivos en otra carpeta, o con la carpeta renombrada.
    val byContent = detected.filter { byIdentity[it] == null }.associateWith { d ->
        d.contentKey()?.let { key -> unmatched.firstOrNull { contents[it.id] == key }?.also { unmatched.remove(it) } }
    }
    val replaced = mutableListOf<Book>()
    val byFiles = mutableMapOf<DetectedBook, Book>()
    if (unmatched.isNotEmpty()) {
        val held = detected.associateWith { byIdentity[it] ?: byContent[it] }
        val news = detected.filter { d -> held[d]?.let { it.id in blank } ?: true }
        val olds = unmatched.toList()
        val partial = partialMatches(olds.map { FileGroup(baseFolder(it), files[it.id].orEmpty()) }, news.map { it.group() }) { o, other ->
            olds[o].inaccessible && olds[o].id !in blank && olds[other].id in blank
        }
        for ((n, match) in partial) {
            val book = olds[match.old]
            val holder = held[news[n]]
            if (holder != null && !(match.inPlace && book.inaccessible && book.id !in blank)) continue
            byFiles[news[n]] = book
            replaced += listOfNotNull(holder) + match.absorbed.map { olds[it] }
        }
        unmatched.removeAll(byFiles.values.toSet() + replaced)
    }
    unmatched.retainAll { book -> folders.any { isInside(book.path, it) } }
    val matches = detected.map { d ->
        // Sin duración (formato no admitido, archivo sin leer) no hay con qué comparar.
        val found = byFiles[d] ?: byIdentity[d] ?: byContent[d] ?: unmatched
            .filter { d.durationMs > 0 && it.totalDurationMs > 0 && abs(it.totalDurationMs - d.durationMs) <= DurationToleranceMs }
            .minByOrNull { abs(it.totalDurationMs - d.durationMs) }
            ?.also { unmatched.remove(it) }
        Match(d, found)
    }
    return Reconciliation(matches, unmatched, replaced)
}

/**
 * Reglas de clase cuya carpeta ya no está y aparece en otro sitio (movida o renombrada): ruta antigua → nueva.
 * [before]: huellas ([contentKey]) válidas de lo que había bajo cada carpeta con regla, sacadas de la base. La
 * nueva es la carpeta recorrida con una de esas huellas, sin regla propia; si la tienen también sus carpetas de
 * encima (movida a una carpeta vacía), la más honda. Con varias candidatas (copias), ninguna.
 */
fun movedRules(rules: List<FolderRule>, trees: List<ScannedFolder>, before: Map<String, Set<String>>, exists: (String) -> Boolean): Map<String, String> {
    val missing = rules.filter { !exists(it.folderPath) && !before[it.folderPath].isNullOrEmpty() }
    if (missing.isEmpty()) return emptyMap()
    val ruled = rules.map { it.folderPath }.toSet()
    val keys = mutableMapOf<String, String>()
    fun visit(folder: ScannedFolder): List<Pair<String, Long>> {
        val files = folder.files.map { it.name to it.meta.sizeBytes } + folder.subfolders.flatMap(::visit)
        contentKey(files)?.let { keys[folder.path] = it }
        return files
    }
    trees.forEach(::visit)
    return missing.mapNotNull { rule ->
        val matches = keys.filter { (_, key) -> key in before.getValue(rule.folderPath) }.keys
        val deepest = matches.filter { m -> matches.none { it != m && isInside(it, m) } }
        deepest.singleOrNull()?.takeIf { it !in ruled }?.let { rule.folderPath to it }
    }.toMap()
}

/** [path] es [folder] o está dentro. */
fun isInside(path: String, folder: String) = path == folder || path.startsWith("$folder/")

/** Datos leídos del primer archivo con etiquetas. */
private fun DetectedBook.tag(pick: (FileMeta) -> String?): String? =
    parts.asSequence().mapNotNull { pick(it.file.meta)?.takeIf(String::isNotBlank) }.firstOrNull()

/**
 * Título: álbum; si no, título de la pista (libro de un archivo); si no, carpeta o archivo.
 * Autor: artista del álbum o artista. Narrador: compositor.
 */
fun DetectedBook.detectedTitle(): String =
    (if (albumIsTitle) tag { it.album } else null)
        ?: (if (isSingleFile) tag { it.title } else null)
        ?: if (isSingleFile) stemOf(parts.first().file.name) else folderName

fun DetectedBook.toBook(existing: Book?, now: Long, newId: () -> String, newBookSpeed: Float, coverSource: CoverSource): Book {
    val title = detectedTitle().let { t -> partLabel?.let { "${t.trimEnd()} ($it)" } ?: t }
    val base = existing ?: Book(
        id = newId(),
        identityKey = identityKey,
        totalDurationMs = durationMs,
        path = path,
        title = title,
        addedAt = now,
        speed = newBookSpeed,
    )
    return base.copy(
        identityKey = identityKey,
        totalDurationMs = durationMs,
        path = path,
        title = title,
        author = tag { it.albumArtist } ?: tag { it.artist },
        narrator = tag { it.composer },
        series = tag { it.series },
        seriesPart = tag { it.seriesPart },
        coverSource = coverSource,
        inaccessible = false,
        removed = false,
        unsupportedFormat = parts.firstNotNullOfOrNull { it.file.meta.unsupported },
    )
}

/** Ajustes que pasan de los libros antiguos al libro nuevo que tiene ahora sus archivos (reagrupar). */
data class Carried(
    val speed: Float,
    val skipSilence: Boolean,
    val ownSound: Boolean,
    val preampDb: Float?,
    val eqEnabled: Boolean,
    val eqBands: List<Float>?,
    val finished: Boolean,
)

/**
 * Velocidad y sonido del antiguo escuchado más recientemente; terminado solo si lo estaban todos
 * (al separar hay uno solo: pasa tal cual). Nombre propio y "quitado de recientes" no pasan.
 */
fun carryOver(sources: List<Book>): Carried? {
    val latest = sources.maxByOrNull { it.positionUpdatedAt ?: it.lastPlayedAt ?: 0 } ?: return null
    return Carried(
        speed = latest.speed,
        skipSilence = latest.skipSilence,
        ownSound = latest.ownSound,
        preampDb = latest.preampDb,
        eqEnabled = latest.eqEnabled,
        eqBands = latest.eqBands,
        finished = sources.all { it.finished },
    )
}

/** Contraportadas y miniaturas de Windows Media Player (AlbumArtSmall, AlbumArt_{…}_Small): nunca portada. */
private fun isNotCover(stem: String) =
    "back" in stem || stem == "albumartsmall" || (stem.startsWith("albumart_") && stem.endsWith("_small"))

/**
 * Imagen de carpeta, ruta relativa a [DetectedBook.folderPath]: cover/folder/front; si no, la que contiene
 * cover o front; si no, la que lleva el nombre del libro; si no, la primera. En una carpeta con más libros,
 * solo la que lleva el nombre del libro.
 */
fun DetectedBook.folderCover(): String? {
    fun stem(path: String) = stemOf(path.substringAfterLast('/')).lowercase()
    val images = folderImages.filterNot { isNotCover(stem(it)) }
    val names = (parts.map { stemOf(it.file.name) } + detectedTitle() + listOfNotNull(folderName.takeUnless { sharedFolder }))
        .map(::normalize).toSet()
    val named = images.firstOrNull { normalize(stem(it)) in names }
    if (sharedFolder) return named
    return images.firstOrNull { stem(it) in setOf("cover", "folder", "front") }
        ?: images.firstOrNull { "cover" in stem(it) || "front" in stem(it) }
        ?: named
        ?: images.firstOrNull()
}

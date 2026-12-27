package codelab.lector.data.backup

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.room3.withWriteTransaction
import codelab.lector.data.db.Book
import codelab.lector.data.db.BookFile
import codelab.lector.data.db.Bookmark
import codelab.lector.data.db.BookmarkKind
import codelab.lector.data.db.BookmarkTag
import codelab.lector.data.db.Correction
import codelab.lector.data.db.LectorDatabase
import codelab.lector.data.db.SegmentPosition
import codelab.lector.data.db.Tag
import codelab.lector.library.DurationToleranceMs
import codelab.lector.library.contentKey
import codelab.lector.library.FileGroup
import codelab.lector.library.FileMoves
import codelab.lector.library.baseFolder
import codelab.lector.library.partialMatches
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import java.util.UUID
import kotlin.math.abs

/** Lectura de un archivo elegido en Ajustes › Datos. */
sealed interface BackupRead {
    data class Ok(val backup: Backup) : BackupRead
    /** No es una copia de LECTOR, o está dañada. */
    data object NotBackup : BackupRead
    /** De una versión de LECTOR más nueva: su formato puede no entenderse entero. */
    data object Newer : BackupRead
}

/** [onError]: por qué no se pudo leer como copia (para el log). */
fun readBackup(text: String, onError: (Throwable) -> Unit = {}): BackupRead {
    val backup = runCatching { BackupJson.decodeFromString(Backup.serializer(), text) }.onFailure(onError).getOrNull()
    return when {
        backup == null || backup.format != Backup.Format -> BackupRead.NotBackup
        backup.version > Backup.Version -> BackupRead.Newer
        else -> BackupRead.Ok(backup)
    }
}

/** Libro de la copia y el libro de aquí que le corresponde; null si no está. */
data class BookMatch(val book: BackupBook, val local: Book?)

/** Resumen previo (lienzo `Settings-Data`) y lo que Combinar hará. Marcadores de pausa fuera de las cuentas. */
data class ImportPlan(
    val matches: List<BookMatch>,
    val newBookmarks: Int,
    val existingBookmarks: Int,
    val newerPositions: Int,
    val notFound: Int,
)

/**
 * Libro por firma; si no, por contenido ([contents]: id del libro de aquí → [contentKey]; la copia sin
 * tamaños no tiene); si no, por los archivos que conserva ([files], los de aquí; [partialMatches]: la copia puede
 * ser de antes o de después de borrar alguno); si no, por duración ±1 s, si las dos se conocen, entre los de aquí que no ha tomado
 * ninguno, como la reconciliación del escaneo. Cada libro de aquí corresponde a uno solo de la copia.
 */
fun planImport(backup: Backup, local: List<Book>, bookmarkIds: Set<String>, contents: Map<String, String> = emptyMap(),
    files: Map<String, List<BookFile>> = emptyMap(),
): ImportPlan {
    val free = local.toMutableList()
    val byIdentity = backup.books.associateWith { b ->
        free.firstOrNull { it.identityKey == b.identityKey }?.also { free.remove(it) }
    }
    val byContent = backup.books.filter { byIdentity[it] == null }.associateWith { b ->
        contentKey(b.files.map { it.path to it.sizeBytes })?.let { key -> free.firstOrNull { contents[it.id] == key }?.also { free.remove(it) } }
    }
    val news = backup.books.filter { byIdentity[it] == null && byContent[it] == null }
    val olds = free.toList()
    val byFiles = partialMatches(
        olds.map { FileGroup(baseFolder(it), files[it.id].orEmpty()) },
        news.map { b -> FileGroup(baseFolder(b.path), b.files.mapIndexed { i, f -> f.toBookFile("", i) }) },
    ).entries.associate { (n, match) -> news[n] to olds[match.old] }
    free.removeAll(byFiles.values.toSet())
    val matches = backup.books.map { b ->
        val found = byIdentity[b] ?: byContent[b] ?: byFiles[b] ?: free
            .filter { b.durationMs > 0 && it.totalDurationMs > 0 && abs(it.totalDurationMs - b.durationMs) <= DurationToleranceMs }
            .minByOrNull { abs(it.totalDurationMs - b.durationMs) }
            ?.also { free.remove(it) }
        BookMatch(b, found)
    }
    val marks = backup.books.flatMap { it.bookmarks }.filter { it.kind == BookmarkKind.NORMAL }
    return ImportPlan(
        matches = matches,
        newBookmarks = marks.count { it.id !in bookmarkIds },
        existingBookmarks = marks.count { it.id in bookmarkIds },
        newerPositions = matches.count { (b, l) -> l != null && b.isNewerThan(l) },
        notFound = matches.count { it.local == null },
    )
}

private fun BackupFile.toBookFile(bookId: String, index: Int) =
    BookFile(bookId = bookId, relativePath = path, sortIndex = index, durationMs = durationMs, sizeBytes = sizeBytes)

/** La posición de la copia es más reciente que la de aquí. */
internal fun BackupBook.isNewerThan(local: Book): Boolean {
    val at = positionUpdatedAt ?: return false
    return positionFile != null && at > (local.positionUpdatedAt ?: Long.MIN_VALUE)
}

/** Lo que ha hecho Combinar. */
data class ImportResult(
    /** Correcciones añadidas: con alguna, toca volver a buscar para aplicarlas. */
    val corrections: Int,
    /** Libros de aquí que han tomado la posición de la copia: si uno está cargado, hay que recargarlo. */
    val moved: Set<String>,
)

class BackupImporter(private val db: LectorDatabase, private val settings: DataStore<Preferences>) {

    /** Plan contra la base de ahora. */
    suspend fun plan(backup: Backup): ImportPlan {
        val files = db.books().allFiles().groupBy { it.bookId }
        val contents = files
            .mapNotNull { (id, fs) -> contentKey(fs.map { it.relativePath to it.sizeBytes })?.let { id to it } }.toMap()
        return planImport(backup, db.books().all(), db.bookmarks().observeAll().first().map { it.id }.toSet(), contents, files)
    }

    /** Combinar (design.md › Ajustes › D), en una sola transacción. */
    suspend fun combine(backup: Backup, plan: ImportPlan, now: Long): ImportResult {
        var added = 0
        val moved = mutableSetOf<String>()
        db.withWriteTransaction {
            val tagIds = mutableMapOf<String, Long>()
            for ((b, local) in plan.matches) {
                val id = local?.id ?: addMissing(b, now)
                val moves = if (local != null) movesHere(local, b) else null
                if (local != null && mergeInto(local, b, moves)) moved += local.id
                val refs = moves?.follow(b.bookmarks.map { it.file }.toSet()).orEmpty()
                for (m in b.bookmarks) addBookmark(id, m.copy(file = refs[m.file] ?: m.file), tagIds)
            }
            val existing = db.corrections().all().map { Triple(it.type, it.identityKeys, it.splitStartFiles) }.toSet()
            for (c in backup.corrections) {
                if (Triple(c.type, c.identityKeys, c.splitStartFiles) in existing) continue
                db.corrections().insert(Correction(type = c.type, identityKeys = c.identityKeys, splitStartFiles = c.splitStartFiles, createdAt = c.createdAt, label = c.label))
                added++
            }
        }
        return ImportResult(added, moved)
    }

    /**
     * De los archivos de la copia a los de aquí: el mismo libro puede tenerlos con otros nombres, o faltarle
     * alguno. Null si aquí no se conocen sus archivos: se dejan como vienen.
     */
    private suspend fun movesHere(local: Book, b: BackupBook): FileMoves? {
        val files = db.books().files(local.id).ifEmpty { return null }
        return FileMoves(b.files.mapIndexed { i, f -> f.toBookFile(local.id, i) }, files)
    }

    /** Libro que no está aquí: entra quitado, con sus archivos y su posición, como uno quitado aquí. */
    private suspend fun addMissing(b: BackupBook, now: Long): String {
        val id = UUID.randomUUID().toString()
        db.books().upsert(
            Book(
                id = id,
                identityKey = b.identityKey,
                totalDurationMs = b.durationMs,
                path = b.path,
                title = b.title,
                customName = b.customName,
                author = b.author,
                addedAt = now,
                lastPlayedAt = b.lastPlayedAt,
                finished = b.finished,
                removed = true,
                positionFile = b.positionFile,
                positionMs = b.positionMs,
                positionUpdatedAt = b.positionUpdatedAt,
                speed = b.speed,
                skipSilence = b.skipSilence,
                ownSound = b.ownSound,
                preampDb = b.preampDb,
                eqEnabled = b.eqEnabled,
                eqBands = b.eqBands,
            ),
        )
        db.books().upsertFiles(b.files.mapIndexed { i, f -> f.toBookFile(id, i) })
        b.segments.forEach { db.segmentPositions().save(SegmentPosition(id, it.file, it.startMs, it.positionMs, it.updatedAt)) }
        return id
    }

    /**
     * Libro que ya está: gana la posición más reciente y con ella sus ajustes (como `carryOver`). La de un
     * archivo que aquí no está no sirve: queda la de aquí. Las de tramo quedan apartadas con el suyo. Devuelve si ha tomado la de la copia.
     */
    private suspend fun mergeInto(local: Book, b: BackupBook, moves: FileMoves?): Boolean {
        val id = local.id
        val at = b.positionFile?.takeIf { b.isNewerThan(local) }?.let { if (moves == null) it else moves.paths[it] }
        if (at != null) {
            db.books().movePosition(id, at, b.positionMs, b.positionUpdatedAt!!)
            db.books().setSpeed(id, b.speed)
            db.books().setSkipSilence(id, b.skipSilence)
            db.books().setSound(id, b.ownSound, b.preampDb, b.eqEnabled, b.eqBands)
            db.books().setFinished(id, b.finished)
        }
        if (local.customName == null && b.customName != null) db.books().setCustomName(id, b.customName)
        val mine = db.segmentPositions().forBook(id).associateBy { it.file to it.startMs }
        val refs = moves?.follow(b.segments.map { it.file }.toSet()).orEmpty()
        for (s in b.segments) {
            val file = refs[s.file] ?: s.file
            val saved = mine[file to s.startMs]
            if (saved != null && saved.updatedAt >= s.updatedAt) continue
            db.segmentPositions().save(SegmentPosition(id, file, s.startMs, s.positionMs, s.updatedAt))
        }
        return at != null
    }

    /** Un id que ya existe se omite. El de pausa, uno por libro: queda el más reciente. */
    private suspend fun addBookmark(bookId: String, m: BackupBookmark, tagIds: MutableMap<String, Long>) {
        if (db.bookmarks().get(m.id) != null) return
        val mark = Bookmark(m.id, bookId, m.file, m.positionMs, m.title, m.note, m.kind, m.createdAt, m.updatedAt)
        if (m.kind == BookmarkKind.PAUSE) {
            val here = db.bookmarks().ofKind(bookId, BookmarkKind.PAUSE).maxOfOrNull { it.updatedAt }
            if (here == null || here < m.updatedAt) db.bookmarks().replacePauseMarker(mark)
            return
        }
        db.bookmarks().upsert(mark)
        val links = m.tags.distinctBy { it.lowercase() }.map { name ->
            val tagId = tagIds.getOrPut(name.lowercase()) { db.tags().byName(name)?.id ?: db.tags().insert(Tag(name = name)) }
            BookmarkTag(m.id, tagId)
        }
        if (links.isNotEmpty()) db.bookmarks().addTags(links)
    }

    /** "Importar también los ajustes": los de la copia sustituyen a los de aquí, clave a clave. */
    suspend fun importSettings(backup: Backup) {
        settings.edit { p -> backup.settings.forEach { (name, s) -> if (name !in DeviceKeys) p.put(name, s) } }
    }
}

private fun MutablePreferences.put(name: String, s: BackupSetting) {
    runCatching {
        val v = s.value
        when (s.type) {
            "boolean" -> this[booleanPreferencesKey(name)] = v.jsonPrimitive.boolean
            "int" -> this[intPreferencesKey(name)] = v.jsonPrimitive.int
            "long" -> this[longPreferencesKey(name)] = v.jsonPrimitive.long
            "float" -> this[floatPreferencesKey(name)] = v.jsonPrimitive.float
            "double" -> this[doublePreferencesKey(name)] = v.jsonPrimitive.double
            "string" -> this[stringPreferencesKey(name)] = v.jsonPrimitive.content
            "stringSet" -> this[stringSetPreferencesKey(name)] = v.jsonArray.map { it.jsonPrimitive.content }.toSet()
        }
    }
}

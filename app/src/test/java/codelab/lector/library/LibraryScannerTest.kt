package codelab.lector.library

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import codelab.lector.data.db.Book
import codelab.lector.data.db.Bookmark
import codelab.lector.data.db.Correction
import codelab.lector.data.db.CorrectionType
import codelab.lector.data.db.FileMeta
import codelab.lector.data.db.FolderRule
import codelab.lector.data.db.LectorDatabase
import codelab.lector.data.db.LectorDatabase_Impl
import codelab.lector.data.db.LibraryFolder
import codelab.lector.data.db.OnFinish
import codelab.lector.data.db.SegmentPosition
import codelab.lector.data.db.WorkUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** El escaneo entero sobre carpetas de verdad, con un lector que da 1 s por byte. */
class LibraryScannerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var db: LectorDatabase
    private lateinit var root: File
    private lateinit var scanner: LibraryScanner

    /** Con [gate], la lectura espera a que se abra; [reading] avisa de que ha empezado. */
    private var gate: CompletableDeferred<Unit>? = null
    private val reading = CompletableDeferred<Unit>()
    private val reads = AtomicInteger()

    private val reader = object : MetadataReader {
        override suspend fun read(file: File): FileMeta {
            reads.incrementAndGet()
            gate?.let {
                reading.complete(Unit)
                it.await()
            }
            return FileMeta(
                path = file.invariantSeparatorsPath, sizeBytes = file.length(), modifiedAt = file.lastModified(),
                durationMs = file.length() * 1_000, readVersion = MetaReadVersion,
            )
        }

        override suspend fun artwork(file: File): ByteArray? = null
    }

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder { LectorDatabase_Impl() }.setDriver(BundledSQLiteDriver()).build()
        root = tmp.newFolder("Audiobooks")
        scanner = LibraryScanner(db, reader, CoverStore(tmp.newFolder("covers"), "test"), CoroutineScope(Dispatchers.IO))
    }

    @After
    fun tearDown() = db.close()

    private fun audio(path: String, bytes: Int) = File(root, path).apply {
        parentFile!!.mkdirs()
        writeBytes(ByteArray(bytes))
    }

    private fun rename(from: String, to: String) = assertTrue(File(root, from).renameTo(File(root, to)))

    private suspend fun scan() {
        scanner.start().join()
        assertNull(scanner.state.value.error)
    }

    /** Libro a medias en [file], con un marcador y una posición por tramo en él. */
    private suspend fun started(file: String): Book {
        db.folders().addFolder(LibraryFolder(root.invariantSeparatorsPath))
        scan()
        val book = db.books().all().single()
        db.books().movePosition(book.id, file, 5_000, 100)
        db.bookmarks().upsert(Bookmark("m", book.id, file, 7_000, createdAt = 1, updatedAt = 1))
        db.segmentPositions().save(SegmentPosition(book.id, file, 0, 9_000, 1))
        return book
    }

    private suspend fun assertPlace(id: String, file: String) {
        val book = db.books().all().single()
        assertEquals(id, book.id)
        assertEquals(file to 5_000L, book.positionFile to book.positionMs)
        assertEquals(file, db.bookmarks().get("m")?.file)
        assertEquals(listOf(file to 9_000L), db.segmentPositions().forBook(id).map { it.file to it.positionMs })
    }

    @Test
    fun aFolderClassSetDuringAScanIsApplied() = runBlocking {
        audio("Charlas/01.mp3", 100)
        audio("Charlas/02.mp3", 200)
        db.folders().addFolder(LibraryFolder(root.invariantSeparatorsPath))
        gate = CompletableDeferred()
        scanner.start(quiet = true)
        reading.await()
        db.folders().setRule(FolderRule("${root.invariantSeparatorsPath}/Charlas", WorkUnit.FILE, OnFinish.MARK_FINISHED))
        val asked = scanner.startAfterCurrent()
        gate!!.complete(Unit)
        asked.join()
        assertEquals(2, db.books().all().size)
    }

    @Test
    fun scansAskedForDuringAnotherBecomeOneFullIfAnyWas() = runBlocking {
        audio("Libro/01.mp3", 100)
        audio("Libro/02.mp3", 200)
        db.folders().addFolder(LibraryFolder(root.invariantSeparatorsPath))
        gate = CompletableDeferred()
        scanner.start(quiet = true)
        reading.await()
        val full = scanner.startAfterCurrent(full = true, quiet = true)
        val quick = scanner.startAfterCurrent()
        assertSame(full, quick)
        gate!!.complete(Unit)
        quick.join()
        // Dos lecturas de la primera y dos de la completa: la rápida no releería nada.
        assertEquals(4, reads.get())
        assertFalse(scanner.state.value.running)
    }

    @Test
    fun aRenamedBookFolderKeepsItsPlace() = runBlocking {
        audio("Libro/01.mp3", 100)
        audio("Libro/02.mp3", 200)
        val book = started("02.mp3")
        rename("Libro", "Libro nuevo")
        scan()
        assertPlace(book.id, "02.mp3")
    }

    @Test
    fun renamedFilesKeepTheirPlace() = runBlocking {
        audio("Libro/01.mp3", 100)
        audio("Libro/02.mp3", 200)
        val book = started("02.mp3")
        rename("Libro/01.mp3", "Libro/Cap 01.mp3")
        rename("Libro/02.mp3", "Libro/Cap 02.mp3")
        scan()
        assertPlace(book.id, "Cap 02.mp3")
    }

    private fun three() {
        audio("Libro/01.mp3", 100)
        audio("Libro/02.mp3", 200)
        audio("Libro/03.mp3", 300)
    }

    private fun delete(path: String) = assertTrue(File(root, path).delete())

    private suspend fun position(id: String) = db.books().get(id)!!.let { it.positionFile to it.positionMs }

    @Test
    fun aBookThatLosesAFileIsTheSame() = runBlocking {
        three()
        val book = started("03.mp3")
        db.books().setCustomName(book.id, "Mío")
        delete("Libro/02.mp3")
        rename("Libro/03.mp3", "Libro/02.mp3")
        scan()
        assertPlace(book.id, "02.mp3")
        val now = db.books().all().single()
        assertEquals("Mío", now.customName)
        assertFalse(now.inaccessible)
        assertEquals(2, db.books().files(book.id).size)
    }

    @Test
    fun aBookDeletedAsItIsHeardIsTheSameToItsLastFile() = runBlocking {
        three()
        val book = started("03.mp3")
        delete("Libro/01.mp3")
        delete("Libro/02.mp3")
        scan()
        assertPlace(book.id, "03.mp3")
    }

    @Test
    fun aBookThatGainsAFileKeepsItsNameAndStaysHidden() = runBlocking {
        three()
        val book = started("02.mp3")
        db.books().setCustomName(book.id, "Mío")
        db.books().setHiddenFromRecents(book.id, true)
        audio("Libro/04.mp3", 400)
        scan()
        assertPlace(book.id, "02.mp3")
        assertEquals("Mío" to true, db.books().get(book.id)!!.let { it.customName to it.hiddenFromRecents })
    }

    @Test
    fun theLostFileTakesItsNoteAndPositionAwayAndBringsThemBack() = runBlocking {
        three()
        val book = started("02.mp3")
        db.segmentPositions().clear(book.id)
        delete("Libro/02.mp3")
        rename("Libro/03.mp3", "Libro/02.mp3")
        scan()
        assertEquals(book.id, db.books().all().single().id)
        assertEquals("02.mp3" to 0L, position(book.id))
        assertEquals("/200/200000/02.mp3", db.bookmarks().get("m")!!.file)
        scan()
        assertEquals("/200/200000/02.mp3", db.bookmarks().get("m")!!.file)
        // Vuelve con otro nombre.
        audio("Libro/04.mp3", 200)
        scan()
        assertEquals("04.mp3", db.bookmarks().get("m")!!.file)
        assertEquals("04.mp3" to 5_000L, position(book.id))
        assertEquals(emptyList<SegmentPosition>(), db.segmentPositions().forBook(book.id))
    }

    @Test
    fun aReturningFileDoesNotMoveABookHeardSince() = runBlocking {
        three()
        val book = started("02.mp3")
        db.segmentPositions().clear(book.id)
        delete("Libro/02.mp3")
        scan()
        db.books().savePosition(book.id, "03.mp3", 8_000, 200)
        audio("Libro/02.mp3", 200)
        scan()
        assertEquals("03.mp3" to 8_000L, position(book.id))
        assertEquals(listOf("02.mp3" to 5_000L), db.segmentPositions().forBook(book.id).map { it.file to it.positionMs })
    }

    /** Como dejaba la base la versión anterior: el libro perdido y otro sin empezar con los que quedan. */
    private suspend fun duplicated(): Pair<Book, Book> {
        three()
        val book = started("03.mp3")
        val copy = book.copy(id = "copy", identityKey = identityKey("Libro", listOf("01.mp3", "03.mp3")), positionFile = null, positionMs = 0, positionUpdatedAt = null)
        delete("Libro/02.mp3")
        db.books().upsert(copy)
        db.books().upsertFiles(db.books().files(book.id).filter { it.relativePath != "02.mp3" }.mapIndexed { i, f -> f.copy(id = 0, bookId = "copy", sortIndex = i) })
        db.books().setInaccessible(book.id, true)
        return book to copy
    }

    @Test
    fun aBlankDuplicateGivesItsPlaceToTheBook() = runBlocking {
        val (book, _) = duplicated()
        scan()
        assertPlace(book.id, "03.mp3")
        assertFalse(db.books().all().single().inaccessible)
    }

    @Test
    fun aDuplicateWithNotesOrProgressStays() = runBlocking {
        val (book, copy) = duplicated()
        db.bookmarks().upsert(Bookmark("other", copy.id, "01.mp3", 1_000, createdAt = 1, updatedAt = 1))
        scan()
        assertEquals(mapOf(book.id to true, "copy" to false), db.books().all().associate { it.id to it.inaccessible })
        db.bookmarks().delete("other")
        db.books().savePosition("copy", "01.mp3", 1_000, 300)
        scan()
        assertEquals(setOf(book.id, "copy"), db.books().all().map { it.id }.toSet())
    }

    /** A (100 y 200) y B (310 y 420) unidos, con la posición y el marcador en el primero de B. */
    private suspend fun merged(): Book {
        audio("A/01.mp3", 100)
        audio("A/02.mp3", 200)
        audio("B/01.mp3", 310)
        audio("B/02.mp3", 420)
        db.folders().addFolder(LibraryFolder(root.invariantSeparatorsPath))
        scan()
        val keys = db.books().all().sortedBy { it.path }.map { it.identityKey }
        db.corrections().insert(Correction(type = CorrectionType.MERGE, identityKeys = keys, createdAt = 1, label = ""))
        scan()
        val book = db.books().all().single()
        db.books().movePosition(book.id, "../B/01.mp3", 5_000, 100)
        db.bookmarks().upsert(Bookmark("m", book.id, "../B/01.mp3", 7_000, createdAt = 1, updatedAt = 1))
        return book
    }

    @Test
    fun mergedBooksStayMergedWhenOneLosesAFile() = runBlocking {
        val book = merged()
        delete("A/01.mp3")
        scan()
        assertEquals(book.id, db.books().all().single().id)
        assertEquals("../B/01.mp3" to 5_000L, position(book.id))
        assertEquals(listOf("02.mp3", "../B/01.mp3", "../B/02.mp3"), db.books().files(book.id).map { it.relativePath })
        // Una parte entera: queda la otra, y al volver se unen otra vez.
        delete("A/02.mp3")
        scan()
        assertEquals(book.id, db.books().all().single().id)
        assertEquals("01.mp3" to 5_000L, position(book.id))
        audio("A/02.mp3", 200)
        scan()
        assertEquals(book.id, db.books().all().single().id)
        assertEquals("../B/01.mp3", db.bookmarks().get("m")!!.file)
    }

    @Test
    fun splitBooksStaySplitWhenAPieceLosesItsFirstFile() = runBlocking {
        three()
        audio("Libro/04.mp3", 400)
        val book = started("04.mp3")
        db.corrections().insert(Correction(type = CorrectionType.SPLIT, identityKeys = listOf(book.identityKey), splitStartFiles = listOf("03.mp3"), createdAt = 1, label = ""))
        scan()
        val before = db.books().all().map { it.id }.toSet()
        assertEquals(2, before.size)
        delete("Libro/03.mp3")
        rename("Libro/04.mp3", "Libro/03.mp3")
        scan()
        assertEquals(before, db.books().all().map { it.id }.toSet())
        assertTrue(db.books().all().none { it.inaccessible })
        assertEquals("03.mp3", db.bookmarks().get("m")!!.file)
        assertEquals(listOf("03.mp3"), db.corrections().all().single().splitStartFiles)
    }

    @Test
    fun unmergingAndClassChangesStillRegroup() = runBlocking {
        val book = merged()
        db.books().setCustomName(book.id, "Unido")
        db.corrections().delete(db.corrections().all().single().id)
        scan()
        assertEquals(2, db.books().all().size)
        assertTrue(db.books().all().none { it.id == book.id || it.customName != null || it.inaccessible })
        assertEquals("01.mp3", db.bookmarks().get("m")!!.file)
    }

    @Test
    fun aBookmarkOfALostFileDoesNotBlockSplitting() = runBlocking {
        audio("Libro/01.mp3", 100)
        audio("Libro/02.mp3", 200)
        audio("Libro/03.mp3", 300)
        val book = started("03.mp3")
        db.bookmarks().upsert(Bookmark("lost", book.id, "/400/400000/04.mp3", 1_000, createdAt = 1, updatedAt = 1))
        db.corrections().insert(Correction(type = CorrectionType.SPLIT, identityKeys = listOf(book.identityKey), splitStartFiles = listOf("02.mp3"), createdAt = 1, label = ""))
        scan()
        val pieces = db.books().all().associateBy { b -> db.books().files(b.id).size }
        assertEquals(setOf(1, 2), pieces.keys)
        assertTrue(pieces.values.none { it.inaccessible })
        // Va con el trozo que se queda con más archivos, apartado como estaba.
        assertEquals(pieces.getValue(2).id to "/400/400000/04.mp3", db.bookmarks().get("lost")!!.let { it.bookId to it.file })
    }

    @Test
    fun renamedDiscFoldersKeepTheirPlace() = runBlocking {
        audio("Libro/CD1/01.mp3", 100)
        audio("Libro/CD2/01.mp3", 200)
        val book = started("CD2/01.mp3")
        rename("Libro/CD1", "Libro/Disc 1")
        rename("Libro/CD2", "Libro/Disc 2")
        scan()
        assertPlace(book.id, "Disc 2/01.mp3")
    }
}

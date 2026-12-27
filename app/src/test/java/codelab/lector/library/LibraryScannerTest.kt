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

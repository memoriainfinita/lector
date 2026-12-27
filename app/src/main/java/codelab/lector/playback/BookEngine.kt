package codelab.lector.playback

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import codelab.lector.data.db.Book
import codelab.lector.data.db.BookFile
import codelab.lector.data.db.BookmarkKind
import codelab.lector.data.db.Bookmark
import codelab.lector.data.db.LectorDatabase
import codelab.lector.data.db.SegmentPosition
import codelab.lector.data.db.playable
import codelab.lector.data.settings.PlaybackSettings
import codelab.lector.data.settings.PlaybackSettingsRepository
import codelab.lector.library.CoverStore
import codelab.lector.library.FileMoves
import codelab.lector.library.FilePlace
import codelab.lector.library.bookWithFile
import codelab.lector.library.normalizePath
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID

/**
 * Motor de reproducción: un libro como lista de archivos sobre ExoPlayer, con posición global,
 * navegación por tramos, deshacer salto, tramo repetido al reanudar y final según la clase de carpeta.
 * Todo en el hilo principal. [scope] vive con el servicio; [appScope] guarda lo pendiente al cerrarlo.
 */
@OptIn(UnstableApi::class)
class BookEngine(
    private val exo: ExoPlayer,
    private val db: LectorDatabase,
    private val covers: CoverStore,
    private val settings: PlaybackSettingsRepository,
    private val holder: PlaybackStateHolder,
    private val sound: SoundProcessor,
    private val scope: CoroutineScope,
    private val appScope: CoroutineScope,
) : Player.Listener {

    private var book: Book? = null
    private var files: List<BookFile> = emptyList()
    private var baseDir: File? = null
    private var timeline = BookTimeline(emptyList())
    private val undo = JumpUndo(UndoWindowMs)
    private var rewindPending = false
    private var segmentIndex = -1
    private var prefs = PlaybackSettings()
    private var ticker: Job? = null
    private var lastSaveAt = 0L
    /** La posición que ya está en la base: guardarla otra vez solo la haría parecer más reciente. */
    private var stored: FilePosition? = null
    /** Última vez que se guardó la posición de este libro; 0 si aún no. */
    private var savedAt = 0L
    private var saving: Job? = null
    /** Una búsqueda ha terminado y el libro se está pasando a sus archivos de ahora. */
    private var following = false
    private var globalSound = SoundSettings()
    /** Posición guardada de cada tramo, en ms de su archivo (design.md › Reproducción). */
    private val memory = mutableMapOf<SegmentKey, Long>()
    /** El último cambio de posición fue un salto: un cambio de tramo no es paso natural. */
    private var seeked = false
    /** Abrir lee la base antes de cambiar de libro: de uno en uno, o dos a la vez mezclarían sus archivos. */
    private val opening = Mutex()

    val loaded: Boolean get() = book != null
    val bookId: String? get() = book?.id
    val currentPrefs: PlaybackSettings get() = prefs

    init {
        exo.addListener(this)
        scope.launch {
            settings.settings.collect {
                val coverChanged = it.coverOutside != prefs.coverOutside
                prefs = it
                // Portada fuera de la app: se ve al momento en la notificación y el bloqueo.
                if (coverChanged && loaded && exo.mediaItemCount > 0) {
                    val i = exo.currentMediaItemIndex
                    exo.replaceMediaItem(i, mediaItem(i, timeline.segments.getOrNull(timeline.segmentIndexAt(position()))))
                }
            }
        }
        scope.launch {
            settings.globalSound.collect {
                globalSound = it
                applySound()
            }
        }
    }

    // ---- Abrir ----

    suspend fun open(bookId: String, play: Boolean) = opening.withLock {
        if (book?.id != bookId) load(bookId, play) else if (play) play()
    }

    private suspend fun load(bookId: String, play: Boolean) {
        save()
        val b = db.books().get(bookId) ?: return holder.fail(PlaybackError.Failed("book not found"))
        // La Biblioteca no lo ofrece; esto cubre lo que llegue por otro camino (un marcador, el coche).
        b.unsupportedFormat?.let { return holder.fail(PlaybackError.Failed("unsupported format: $it")) }
        val fs = db.books().files(bookId)
        val dir = baseDirOf(b, fs)
        if (fs.isEmpty() || fs.any { !File(dir, it.relativePath).isFile }) {
            markInaccessible(b.id)
            return
        }
        if (b.inaccessible) db.books().setInaccessible(b.id, false)
        val chapters = db.books().chapters(bookId).groupBy { it.fileId }
        val saved = db.segmentPositions().forBook(bookId)
        // Desde aquí hasta tener los archivos puestos, sin esperas: nada ve el libro a medio cambiar.
        timeline = BookTimeline(
            fs.map { f ->
                TimelineFile(f.relativePath, f.durationMs, chapters[f.id].orEmpty().map { FileChapter(it.title, it.startMs, it.endMs) })
            },
        )
        book = b.copy(inaccessible = false)
        files = fs
        baseDir = dir
        undo.clear()
        rewindPending = false
        segmentIndex = -1
        memory.clear()
        saved.forEach { memory[SegmentKey(it.file, it.startMs)] = it.positionMs }
        holder.fail(null)

        var start = b.positionFile?.let(timeline::indexOfFile)?.takeIf { it >= 0 }
            ?.let { FilePosition(it, b.positionMs) } ?: FilePosition(0, 0)
        // Terminado y parado al final: vuelve a empezar.
        if (timeline.totalMs > 0 && timeline.toBook(start) >= timeline.totalMs - EndToleranceMs) start = FilePosition(0, 0)

        val segment = timeline.segments.getOrNull(timeline.segmentIndexAt(timeline.toBook(start)))
        stored = start
        savedAt = 0
        exo.setMediaItems(fs.indices.map { mediaItem(it, segment) }, start.index, start.ms)
        exo.setPlaybackSpeed(b.speed.coerceIn(MinSpeed, MaxSpeed))
        exo.skipSilenceEnabled = b.skipSilence
        applySound()
        exo.prepare()
        settings.setLastBook(bookId)
        if (play) play() else publish()
    }

    /** Carpeta a la que son relativas las rutas de los archivos. En un libro de un archivo, la ruta es el archivo. */
    private fun baseDirOf(b: Book, fs: List<BookFile>): File {
        val single = fs.singleOrNull()
        return if (single != null && b.path.endsWith("/" + single.relativePath)) File(b.path).parentFile!! else File(b.path)
    }

    private fun mediaItem(index: Int, segment: Segment?): MediaItem {
        val b = book!!
        val file = File(baseDir, files[index].relativePath)
        return MediaItem.Builder()
            .setMediaId("${b.id}/$index")
            .setUri(Uri.fromFile(file))
            .setMediaMetadata(metadata(b, segment))
            .build()
    }

    /** Título del libro; debajo, el capítulo si lo hay, si no el autor. Portada para notificación y bloqueo, si está activada. */
    private fun metadata(b: Book, segment: Segment?): MediaMetadata {
        val title = b.customName ?: b.title
        val cover = if (prefs.coverOutside) covers.uri(b.id) else null
        return MediaMetadata.Builder()
            .setTitle(title)
            .setAlbumTitle(title)
            .setArtist(if (timeline.hasChapters && segment != null) segment.title else b.author)
            .setArtworkUri(cover)
            .setMediaType(MediaMetadata.MEDIA_TYPE_AUDIO_BOOK_CHAPTER)
            .setIsBrowsable(false)
            .setIsPlayable(true)
            .build()
    }

    // ---- Acciones ----

    suspend fun perform(call: ActionCall) {
        if (!loaded && call.action != PlayerAction.NONE) return
        when (call.action) {
            PlayerAction.SKIP_BACK -> skip(-(call.seconds.takeIf { it > 0 } ?: prefs.appSkipBackSec))
            PlayerAction.SKIP_FORWARD -> skip(call.seconds.takeIf { it > 0 } ?: prefs.appSkipForwardSec)
            PlayerAction.PREVIOUS -> previous()
            PlayerAction.NEXT -> next()
            PlayerAction.PLAY_PAUSE -> if (exo.playWhenReady) exo.pause() else play()
            PlayerAction.ADD_BOOKMARK -> addBookmark()
            PlayerAction.PREVIOUS_BOOKMARK -> previousBookmark()
            PlayerAction.UNDO_JUMP -> undoJump()
            PlayerAction.NEXT_BOOK -> nextBook(play = exo.playWhenReady)
            PlayerAction.NONE -> Unit
        }
    }

    fun play() {
        beforePlay()
        exo.play()
    }

    /** Antes de reanudar: repite el tramo si venía de una pausa; tras el final, vuelve al inicio. */
    fun beforePlay() {
        if (!loaded) return
        if (exo.playbackState == Player.STATE_ENDED) {
            seekToBook(0)
        } else if (rewindPending && prefs.rewindOnResumeMs > 0) {
            seekToBook((position() - prefs.rewindOnResumeMs).coerceAtLeast(0))
        }
        rewindPending = false
    }

    fun skip(seconds: Int) {
        val amount = skipAmountMs(kotlin.math.abs(seconds), exo.playbackParameters.speed, prefs.skipDividedBySpeed)
        val target = position() + if (seconds < 0) -amount else amount
        seekToBook(target.coerceIn(0, timeline.totalMs))
    }

    /** Con más de 3 s dentro del tramo, a su inicio; si no, al tramo anterior, donde se dejó. */
    fun previous() {
        val pos = position()
        val i = timeline.segmentIndexAt(pos)
        if (i < 0) return
        val back = timeline.previousSegment(pos)
        if (back == null) jumpTo(timeline.segments[i].startMs) else jumpToSegment(back)
    }

    fun next() {
        val i = timeline.segmentIndexAt(position())
        if (i + 1 < timeline.segments.size) jumpToSegment(i + 1)
    }

    /** Ir a un tramo (anterior, siguiente, lista de capítulos): retoma su posición guardada. */
    fun jumpToSegment(index: Int) {
        val seg = timeline.segments.getOrNull(index) ?: return
        jumpTo(entryPoint(seg, savedBookMs(index)))
    }

    /**
     * "Escuchar desde aquí" de un marcador: carga el libro si no es el actual, salta (con
     * "Deshacer", que vuelve a donde estaba el libro) y reproduce.
     */
    suspend fun playFrom(bookId: String, bookMs: Long) {
        open(bookId, play = false)
        if (book?.id != bookId) return
        jumpTo(bookMs)
        play()
    }

    /** Salto grande: barra, capítulo, archivo o marcador. Se puede deshacer. */
    fun jumpTo(bookMs: Long) {
        if (!loaded) return
        recordJump()
        seekToBook(bookMs)
    }

    /** Registra el origen de un salto grande que ejecuta otro (la barra de la notificación). */
    fun recordJump() {
        undo.onJump(position(), System.currentTimeMillis())
        rewindPending = false
    }

    fun undoJump() {
        undo.take(System.currentTimeMillis())?.let(::seekToBook)
    }

    // ---- Menú del libro ----

    /** Reiniciar posición del libro cargado: al inicio, en pausa. */
    fun reset(bookId: String) {
        if (book?.id != bookId) return
        exo.pause()
        clearMemory()
        // Uno terminado se abre ya en el inicio, con el final en la base: se guarda aunque no se mueva.
        stored = null
        seekToBook(0)
    }

    /** Cambios hechos fuera del motor (nombre, terminado): relee el libro y el título de la notificación. */
    suspend fun refresh(bookId: String) {
        if (book?.id != bookId) return
        book = db.books().get(bookId) ?: return
        if (exo.mediaItemCount > 0) {
            val i = exo.currentMediaItemIndex
            exo.replaceMediaItem(i, mediaItem(i, timeline.segments.getOrNull(timeline.segmentIndexAt(position()))))
        }
        publish()
    }

    /** Posición cambiada fuera del motor (importar una copia): vuelve a abrir el libro en ella. */
    suspend fun reload(bookId: String) = opening.withLock {
        if (book?.id == bookId) reopen(bookId)
    }

    /** Borrar del móvil el libro cargado: primero se descarga del reproductor. */
    fun unload(bookId: String) {
        if (book?.id != bookId) return
        drop()
    }

    /**
     * Tras una búsqueda: si el libro cargado ya no existe (unido, separado o reagrupado por cambio de
     * clase), pasa al libro que tiene ahora su archivo, en el mismo punto y sonando si sonaba. Si existe
     * pero su carpeta o sus archivos cambiaron de nombre, lo recarga igual.
     */
    suspend fun followScan() = opening.withLock {
        // Hasta volver a abrir el libro no se guarda nada: sería con los nombres antiguos.
        following = true
        try {
            saving?.join()
            follow()
        } finally {
            following = false
        }
    }

    private suspend fun follow() {
        val b = book ?: return
        val now = db.books().get(b.id)
        if (now != null) return followFiles(now)
        val dir = baseDir
        val file = files.getOrNull(exo.currentMediaItemIndex)
        val to = if (dir != null && file != null) bookWithFile(db, normalizePath("${dir.path}/${file.relativePath}")) else null
        if (to == null) return drop()
        // Sin haberse movido, la búsqueda ya ha dejado la buena (un duplicado sin empezar no pisa la del libro).
        if (stored != FilePosition(exo.currentMediaItemIndex, exo.currentPosition)) {
            db.books().savePosition(to.bookId, to.relativePath, exo.currentPosition, System.currentTimeMillis())
        }
        reopen(to.bookId)
    }

    /** El libro cargado con otra ruta u otros archivos: con los antiguos no se podría seguir. */
    private suspend fun followFiles(now: Book) {
        if (!now.playable) return
        val fs = db.books().files(now.id)
        if (baseDirOf(now, fs) == baseDir && fs.map { it.relativePath } == files.map { it.relativePath }) return
        val index = exo.currentMediaItemIndex
        val ms = exo.currentPosition
        val file = files.getOrNull(index)?.relativePath
        val moves = FileMoves(files, fs)
        val place = file?.let { moves.place(it, ms) }
        if (file != null && place != null) {
            // En pausa, la búsqueda ya ha movido la guardada, salvo si se guardó mientras buscaba: con el
            // nombre antiguo, o antes de que la búsqueda escribiera la que había leído.
            val oldName = FilePlace(file, ms) == FilePlace(now.positionFile.orEmpty(), now.positionMs) && place != FilePlace(file, ms)
            val overwritten = savedAt > (now.positionUpdatedAt ?: 0)
            if (exo.playWhenReady || oldName || overwritten) {
                val at = if (exo.playWhenReady) System.currentTimeMillis() else maxOf(savedAt, now.positionUpdatedAt ?: 0)
                val starts = timeline.files[index].chapters.map { it.startMs }
                moves.leftBehind(now.id, file, ms, at, starts)?.let { db.segmentPositions().save(it) }
                if (exo.playWhenReady) db.books().savePosition(now.id, place.file, place.ms, at)
                else db.books().movePosition(now.id, place.file, place.ms, at)
            }
        }
        reopen(now.id)
    }

    /** Vuelve a abrir el libro cargado desde la base, sin guardar antes la posición del reproductor. Con [opening] tomado. */
    private suspend fun reopen(bookId: String) {
        val play = exo.playWhenReady
        book = null
        load(bookId, play)
        if (book == null) drop()
    }

    private fun drop() {
        exo.stop()
        exo.clearMediaItems()
        book = null
        files = emptyList()
        timeline = BookTimeline(emptyList())
        publish()
    }

    /** Marcador en la posición actual. Devuelve su id, o null sin libro cargado. */
    suspend fun addBookmark(): String? {
        val b = book ?: return null
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        db.bookmarks().upsert(
            Bookmark(
                id = id,
                bookId = b.id,
                file = files[exo.currentMediaItemIndex].relativePath,
                positionMs = exo.currentPosition,
                createdAt = now,
                updatedAt = now,
            ),
        )
        return id
    }

    /** Pausa diferida: marcador de pausa en la posición, solo el último por libro. */
    suspend fun addPauseBookmark() {
        val b = book ?: return
        val now = System.currentTimeMillis()
        db.bookmarks().replacePauseMarker(
            Bookmark(
                id = UUID.randomUUID().toString(),
                bookId = b.id,
                file = files[exo.currentMediaItemIndex].relativePath,
                positionMs = exo.currentPosition,
                createdAt = now,
                updatedAt = now,
            ),
        )
    }

    /** Fin del tramo que suena, en ms del libro (pausa diferida al terminar el capítulo). */
    fun currentSegmentEnd(): Long? {
        if (!loaded) return null
        return timeline.segments.getOrNull(timeline.segmentIndexAt(position()))?.endMs
    }

    /** Fin del tramo siguiente al que suena, en ms del libro; null si es el último. */
    fun nextSegmentEnd(): Long? {
        if (!loaded) return null
        val i = timeline.segmentIndexAt(position()).takeIf { it >= 0 } ?: return null
        return timeline.segments.getOrNull(i + 1)?.endMs
    }

    private suspend fun previousBookmark() {
        val b = book ?: return
        val marks = db.bookmarks().ofKind(b.id, BookmarkKind.NORMAL).mapNotNull { m ->
            timeline.indexOfFile(m.file).takeIf { it >= 0 }?.let { timeline.toBook(FilePosition(it, m.positionMs)) }
        }
        previousBookmarkTarget(marks, position())?.let(::jumpTo)
    }

    private suspend fun nextBook(play: Boolean) {
        val b = book ?: return
        // Solo los de las carpetas actuales de la biblioteca, como la Biblioteca.
        nextBook(b, db.books().observeLibrary().first().map { it.book })?.let { open(it.id, play) }
    }

    // ---- Velocidad y sonido ----

    /** Velocidad del libro, de 0.5x a 3.5x en pasos de 0.05. Se guarda en el libro. */
    fun setSpeed(speed: Float) {
        val b = book ?: return
        val s = (Math.round(speed * 20) / 20f).coerceIn(MinSpeed, MaxSpeed)
        exo.setPlaybackSpeed(s)
        book = b.copy(speed = s)
        appScope.launch { db.books().setSpeed(b.id, s) }
        publish()
    }

    fun setSkipSilence(enabled: Boolean) {
        val b = book ?: return
        exo.skipSilenceEnabled = enabled
        book = b.copy(skipSilence = enabled)
        appScope.launch { db.books().setSkipSilence(b.id, enabled) }
        publish()
    }

    /** Sonido propio: al activarlo parte del global; al desactivarlo el libro vuelve al global. */
    fun setOwnSound(enabled: Boolean) {
        val b = book ?: return
        val updated = if (enabled) {
            b.copy(ownSound = true, preampDb = globalSound.preampDb, eqEnabled = globalSound.eqEnabled, eqBands = globalSound.bandsDb)
        } else b.copy(ownSound = false)
        storeSound(updated)
    }

    /** Cambia el sonido propio del libro; sin sonido propio no hace nada (se edita el global). */
    fun setBookSound(value: SoundSettings) {
        val b = book ?: return
        if (!b.ownSound) return
        val s = value.clamped()
        storeSound(b.copy(preampDb = s.preampDb, eqEnabled = s.eqEnabled, eqBands = s.bandsDb))
    }

    private fun storeSound(b: Book) {
        book = b
        appScope.launch { db.books().setSound(b.id, b.ownSound, b.preampDb, b.eqEnabled, b.eqBands) }
        applySound()
        publish()
    }

    private fun effectiveSound(): SoundSettings {
        val b = book
        return if (b != null && b.ownSound) {
            SoundSettings(b.preampDb ?: 0f, b.eqEnabled, b.eqBands ?: SoundSettings().bandsDb).clamped()
        } else globalSound
    }

    private fun applySound() = sound.setSettings(effectiveSound())

    // ---- Posición ----

    fun position(): Long =
        if (!loaded || exo.mediaItemCount == 0) 0 else timeline.toBook(FilePosition(exo.currentMediaItemIndex, exo.currentPosition))

    private fun seekToBook(bookMs: Long) {
        val p = timeline.toFile(bookMs)
        exo.seekTo(p.index, p.ms)
        rewindPending = false
        publish()
        save()
    }

    /** Guarda la posición actual si ha cambiado. La escritura va en [appScope] para que termine aunque el servicio se cierre. */
    fun save() {
        val b = book ?: return
        if (following || exo.mediaItemCount == 0) return
        val index = exo.currentMediaItemIndex
        val file = files.getOrNull(index)?.relativePath ?: return
        val ms = exo.currentPosition
        val now = System.currentTimeMillis()
        lastSaveAt = now
        val at = FilePosition(index, ms)
        if (at == stored) return
        stored = at
        savedAt = now
        saving = appScope.launch { db.books().savePosition(b.id, file, ms, now) }
    }

    // ---- Posición por tramo ----

    private fun savedBookMs(index: Int): Long? {
        val key = timeline.segmentKey(index) ?: return null
        return memory[key]?.let { timeline.savedBookMs(key, it) }
    }

    /** Al salir del tramo [index] en [bookMs] con un salto. */
    private fun leave(index: Int, bookMs: Long) {
        val seg = timeline.segments.getOrNull(index) ?: return
        when (leaveAction(seg, bookMs)) {
            LeaveAction.REMEMBER -> remember(index, bookMs)
            LeaveAction.FORGET -> forget(index)
            LeaveAction.KEEP -> Unit
        }
    }

    private fun remember(index: Int, bookMs: Long) {
        val b = book ?: return
        val key = timeline.segmentKey(index) ?: return
        val ms = timeline.toFile(bookMs).ms
        memory[key] = ms
        val now = System.currentTimeMillis()
        appScope.launch { db.segmentPositions().save(SegmentPosition(b.id, key.file, key.startMs, ms, now)) }
    }

    private fun forget(index: Int) {
        val b = book ?: return
        val key = timeline.segmentKey(index) ?: return
        if (memory.remove(key) == null) return
        appScope.launch { db.segmentPositions().forget(b.id, key.file, key.startMs) }
    }

    private fun clearMemory() {
        val b = book ?: return
        memory.clear()
        appScope.launch { db.segmentPositions().clear(b.id) }
    }

    // ---- Eventos del reproductor ----

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        if (!playWhenReady) {
            rewindPending = reason == Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST ||
                reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY ||
                reason == Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS
            save()
        }
        publish()
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        val id = book?.id
        appScope.launch { settings.setPlaying(if (isPlaying) id else null) }
        ticker?.cancel()
        if (isPlaying) {
            ticker = scope.launch {
                while (isActive) {
                    tick()
                    delay(TickMs)
                }
            }
        }
        publish()
    }

    private fun tick() {
        updateSegment()
        publish()
        if (System.currentTimeMillis() - lastSaveAt >= SaveEveryMs) save()
    }

    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
        updateSegment()
        // Archivo terminado sonando: con "Siguiente archivo desde su posición", el siguiente
        // retoma la suya. No es un salto: no se deshace.
        if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && prefs.nextFileFromPosition) {
            val i = timeline.segmentIndexAt(position())
            val seg = timeline.segments.getOrNull(i)
            if (seg != null) {
                val target = entryPoint(seg, savedBookMs(i))
                if (target != seg.startMs) seekToBook(target)
            }
        }
        publish()
        save()
    }

    override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
        if (loaded && reason == Player.DISCONTINUITY_REASON_SEEK) {
            val from = timeline.toBook(FilePosition(oldPosition.mediaItemIndex, oldPosition.positionMs))
            val to = timeline.toBook(FilePosition(newPosition.mediaItemIndex, newPosition.positionMs))
            val left = timeline.segmentIndexAt(from)
            if (left >= 0 && left != timeline.segmentIndexAt(to)) leave(left, from)
            seeked = true
        }
        updateSegment()
        publish()
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        when (playbackState) {
            Player.STATE_READY -> fixUnknownDuration()
            Player.STATE_ENDED -> scope.launch { onFinished() }
        }
        publish()
    }

    override fun onPlayerError(error: PlaybackException) {
        val b = book ?: return holder.fail(PlaybackError.Failed(error.errorCodeName))
        if (error.errorCode == PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NO_PERMISSION
        ) {
            scope.launch { markInaccessible(b.id) }
        } else {
            holder.fail(PlaybackError.Failed(error.errorCodeName))
        }
    }

    private suspend fun markInaccessible(bookId: String) {
        db.books().setInaccessible(bookId, true)
        if (book?.id == bookId) {
            save()
            drop()
        }
        holder.fail(PlaybackError.Inaccessible(bookId))
    }

    /**
     * Cambio de tramo: actualiza el subtítulo de la notificación sin cortar el audio. Pasar al
     * siguiente sonando, sin salto, es haber escuchado el anterior entero: se borra su posición.
     */
    private fun updateSegment() {
        if (!loaded) return
        val i = timeline.segmentIndexAt(position())
        val jumped = seeked
        seeked = false
        if (i == segmentIndex) return
        val previous = segmentIndex
        segmentIndex = i
        if (!jumped && previous >= 0 && i == previous + 1) forget(previous)
        if (timeline.hasChapters && exo.mediaItemCount > 0) {
            exo.replaceMediaItem(exo.currentMediaItemIndex, mediaItem(exo.currentMediaItemIndex, timeline.segments.getOrNull(i)))
        }
    }

    /** El escaneo no obtuvo la duración (Mentats of Dune): se toma la del reproductor y se guarda. */
    private fun fixUnknownDuration() {
        val b = book ?: return
        val index = exo.currentMediaItemIndex
        val f = files.getOrNull(index) ?: return
        val d = exo.duration
        if (f.durationMs > 0 || d == C.TIME_UNSET || d <= 0) return
        timeline = timeline.withFileDuration(index, d)
        files = files.toMutableList().also { it[index] = f.copy(durationMs = d) }
        val path = File(baseDir, f.relativePath).path
        appScope.launch {
            db.books().fixFileDuration(f.id, b.id, d)
            db.fileMeta().setDuration(path, d)
        }
        segmentIndex = -1
        updateSegment()
    }

    private suspend fun onFinished() {
        val b = book ?: return
        clearMemory()
        when (finishActionFor(db.folders().ruleFor(b.path))) {
            // Sin pasar a otro libro se pausa: Media3 deja playWhenReady al llegar al final, y el botón
            // seguía en pausa (hacían falta dos toques para volver a empezar).
            FinishAction.FINISH_THEN_NEXT -> {
                if (!prefs.autoNextBook) exo.pause()
                setFinished(b, true)
                if (prefs.autoNextBook) nextBook(play = true)
            }
            FinishAction.FINISH -> {
                exo.pause()
                setFinished(b, true)
            }
            FinishAction.RESTART -> {
                exo.pause()
                seekToBook(0)
                setFinished(b, false)
            }
        }
    }

    private suspend fun setFinished(b: Book, finished: Boolean) {
        db.books().setFinished(b.id, finished)
        if (book?.id == b.id) book = b.copy(finished = finished)
        save()
        publish()
    }

    // ---- Estado publicado ----

    fun publish() {
        val b = book
        if (b == null || exo.mediaItemCount == 0) return holder.publish(null)
        val pos = position()
        val segIndex = timeline.segmentIndexAt(pos)
        val seg = timeline.segments.getOrNull(segIndex)
        holder.publish(
            NowPlaying(
                bookId = b.id,
                title = b.customName ?: b.title,
                author = b.author,
                narrator = b.narrator,
                coverPath = covers.file(b.id).takeIf { it.exists() }?.path,
                positionMs = pos,
                durationMs = timeline.totalMs,
                fileIndex = exo.currentMediaItemIndex,
                fileCount = files.size,
                segmentTitle = seg?.title.orEmpty(),
                segmentIndex = segIndex,
                segmentCount = timeline.segments.size,
                segmentStartMs = seg?.startMs ?: 0,
                segmentEndMs = seg?.endMs ?: 0,
                hasChapters = timeline.hasChapters,
                finished = b.finished,
                segments = timeline.segments,
                isPlaying = exo.isPlaying,
                playWhenReady = exo.playWhenReady,
                speed = exo.playbackParameters.speed,
                skipSilence = exo.skipSilenceEnabled,
                ownSound = b.ownSound,
                sound = effectiveSound(),
                undoUntil = undo.origin?.let { undo.lastJumpAt + UndoWindowMs },
                undoFromMs = undo.origin,
            ),
        )
    }

    /** Cierre normal del servicio: guarda y quita la marca de "sonando". */
    fun release() {
        save()
        ticker?.cancel()
        exo.removeListener(this)
        appScope.launch { settings.setPlaying(null) }
        holder.publish(null)
    }

    private companion object {
        const val TickMs = 500L
        const val SaveEveryMs = 5_000L
        /** Deshacer un salto grande: más que los demás avisos (5 s). */
        const val UndoWindowMs = 10_000L
        const val EndToleranceMs = 1_000L
        const val MinSpeed = 0.5f
        const val MaxSpeed = 3.5f
    }
}

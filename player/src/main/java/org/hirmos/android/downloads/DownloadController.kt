package org.hirmos.android.downloads

import android.app.Application
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.hirmos.android.network.AccessRecord
import org.hirmos.android.network.OnlineFailure
import org.hirmos.android.network.OnlineGateway
import org.hirmos.android.network.RemoteAlbum
import org.hirmos.android.network.PlaylistSummary
import java.io.File
import java.util.UUID

internal data class TransferProgress(val title: String, val bytes: Long, val total: Long?)
internal data class Downloads(
    val owner: String? = null,
    val inventory: Inventory? = null,
    val busy: Boolean = false,
    val scheduled: Boolean = false,
    val progress: TransferProgress? = null,
    val notice: String? = null,
    val preparing: Boolean = false,
    val assetNote: String? = null,
    val preparingList: String? = null,
    val removing: Boolean = false,
) {
    val enabled get() = inventory != null && !busy && !scheduled
}

/** A transfer can only start for a fresh, visible user action and its original access generation. */
internal class DownloadController(
    private val app: Application,
    private val access: StateFlow<AccessRecord?>,
    private val scope: CoroutineScope,
    private val schedule: (String) -> Boolean = { TransferHost.schedule(app, it) },
    private val cancelPending: () -> Unit = { TransferHost.cancel(app) },
    internal val shelf: OriginalShelf = OriginalShelf(OriginalIndex.open(app),
        File(app.noBackupFilesDir, "originals"), OriginalTransport(org.hirmos.android.BuildConfig.ALLOW_LAB_HTTP)),
    private val assets: AssetReader? = null,
    private val albumReader: (suspend (AccessRecord, String) -> RemoteAlbum)? = null,
    private val selectionReader: OnlineGateway? = null,
    private val canRemove: () -> Boolean = { true },
) {
    private val mutable = MutableStateFlow(Downloads())
    val state = mutable.asStateFlow()
    // Transfer ticks belong only to the progress strip, never to the whole catalog.
    val overview = state.map { it.copy(progress = null) }.distinctUntilChanged()
    private val serial = Mutex()
    private class Run(val access: AccessRecord, val owner: String, val files: List<String>,
        val token: String = UUID.randomUUID().toString()) {
        var job: Job? = null
    }
    @Volatile private var run: Run? = null

    init {
        scope.launch {
            access.collect { credential ->
                updating?.cancel()
                cancelAssets()
                val old = run
                if (old != null && old.access !== credential) stop(old)
                mutable.value = Downloads()
                if (credential != null) {
                    val owner = credential.ownerKey()
                    mutable.value = Downloads(owner, busy = true)
                    scope.launch { read(credential, owner, verify = false) }
                }
            }
        }
    }

    private suspend fun read(credential: AccessRecord, owner: String, verify: Boolean) {
        serial.withLock {
            if (access.value !== credential) return
            try {
                shelf.recover(owner, verify)
                val snapshot = withContext(Dispatchers.IO) { shelf.inventory(owner) }
                if (access.value === credential) mutable.value = Downloads(owner, snapshot,
                    notice = if (verify) "Comprobación terminada. " + summary(snapshot) else null)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (access.value === credential) mutable.value = Downloads(owner, notice = Problem.STORAGE.text)
            }
        }
    }

    // Attachments are optional, sequential work. They cannot own a download slot or block audio.
    private val preparing = Mutex()
    private val retry = mutableMapOf<String, Long>()
    private var preparation: Job? = null
    private var updating: Job? = null
    private val nextSnapshot = mutableMapOf<String, Long>()

    fun cancelAssets() {
        preparation?.cancel()
        preparation = null
        if (state.value.preparing) mutable.value = state.value.copy(preparing = false)
    }

    fun prepareAll() {
        val inventory = state.value.inventory ?: return
        prepare(inventory.songs.values.filter { it.ready }, manual = true)
    }

    private fun prepare(files: List<Original>, manual: Boolean) {
        val fetch = assets ?: return
        val current = state.value
        val auth = access.value ?: return
        val owner = auth.ownerKey()
        if (files.isEmpty() || !current.enabled || current.owner != owner || current.preparing) return
        val expired = "Renueva el acceso para terminar de preparar las portadas y letras."
        if (auth.session.expiresAt <= System.currentTimeMillis()) {
            mutable.value = current.copy(assetNote = expired)
            return
        }
        if ((retry[owner] ?: 0L) > SystemClock.elapsedRealtime()) {
            if (manual) mutable.value = current.copy(assetNote = "Espera un momento para volver a preparar las portadas y letras.")
            return
        }
        mutable.value = current.copy(preparing = true, assetNote = null)
        val task = scope.launch(start = CoroutineStart.LAZY) {
            val job = currentCoroutineContext().job
            var note: String? = if (manual) "Se revisaron las portadas y letras disponibles." else null
            try {
                preparing.withLock {
                    val valid = { job.isActive && access.value === auth && auth.session.expiresAt > System.currentTimeMillis() }
                    for (row in files) {
                        if (!valid()) { note = expired; break }
                        shelf.assets.prepare(auth, row, fetch, valid)
                    }
                    if (!valid()) note = expired
                }
            } catch (e: CancellationException) { throw e }
            catch (failure: Exception) {
                if (access.value === auth) {
                    val cooldown = (failure as? OnlineFailure)?.retryAfterMs ?: 0
                    retry[owner] = SystemClock.elapsedRealtime() + maxOf(cooldown, 15_000)
                    note = if (failure is OnlineFailure && failure.kind == OnlineFailure.Kind.SESSION) expired
                        else "Algunas portadas o letras quedaron pendientes. Puedes volver a prepararlas aquí."
                }
            } finally {
                if (preparation === job) {
                    preparation = null
                    if (access.value === auth) mutable.value = state.value.copy(preparing = false, assetNote = note)
                }
            }
        }
        preparation = task
        task.start()
    }

    /** Only invoked by the owner, never by opening a detail or resuming a download. */
    fun updateCredits() {
        val fetch = albumReader ?: return
        val before = state.value
        val auth = access.value ?: return
        val owner = auth.ownerKey()
        if (!before.enabled || before.owner != owner || before.preparing) return
        val missing = before.inventory?.selections.orEmpty().map { it.info }.filter { it.owner == owner && it.needsCredit }
        if (missing.isEmpty()) return
        if ((retry[owner] ?: 0L) > SystemClock.elapsedRealtime()) {
            mutable.value = before.copy(notice = "Espera un momento para volver a actualizar las fichas.")
            return
        }
        mutable.value = before.copy(busy = true, notice = "Actualizando fichas…")
        updating = scope.launch {
            var changed = 0
            var note: String? = null
            try {
                for (plan in missing) {
                    ensureActive()
                    if (access.value !== auth) return@launch
                    if (auth.session.expiresAt <= System.currentTimeMillis()) throw OnlineFailure(OnlineFailure.Kind.SESSION)
                    val album = fetch(auth, requireNotNull(plan.albumId))
                    ensureActive()
                    if (access.value !== auth) return@launch
                    val filled = withContext(Dispatchers.IO) {
                        ensureActive()
                        access.value === auth && auth.session.expiresAt > System.currentTimeMillis() &&
                            shelf.fillCredit(owner, plan, album)
                    }
                    if (filled) changed++
                }
            } catch (e: CancellationException) { throw e }
            catch (e: OnlineFailure) {
                retry[owner] = SystemClock.elapsedRealtime() + maxOf(e.retryAfterMs, 15_000L)
                note = e.userMessage
            } catch (_: Exception) { note = Problem.STORAGE.text }
            if (access.value !== auth) return@launch
            try {
                val updated = withContext(Dispatchers.IO) { shelf.inventory(owner) }
                val summary = "Fichas actualizadas · $changed de ${missing.size}"
                if (access.value === auth) mutable.value = state.value.copy(inventory = updated, busy = false,
                    notice = note?.let { "$summary. $it" } ?: if (changed == missing.size) summary
                        else "$summary. Hay créditos sin identificar o que han cambiado.")
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                if (access.value === auth) mutable.value = state.value.copy(busy = false, notice = Problem.STORAGE.text)
            }
        }
    }

    fun verify() {
        val auth = access.value ?: return
        val before = state.value
        if (before.busy || before.scheduled || before.owner != auth.ownerKey()) return
        cancelAssets()
        mutable.value = state.value.copy(busy = true)
        scope.launch { read(auth, auth.ownerKey(), verify = true) }
    }

    fun saveFavorites(owner: String) = saveSelection(owner, null)
    fun savePlaylist(owner: String, list: PlaylistSummary) = saveSelection(owner, list)
    private fun saveSelection(owner: String, list: PlaylistSummary?) {
        val reader = selectionReader ?: return
        val key = list?.let { SavePlan.playlist(it.id) } ?: SavePlan.FAVORITES
        val name = if (list == null) "Favoritos" else "la playlist"
        val auth = access.value ?: return
        val before = state.value
        if (!before.enabled || before.owner != owner || auth.ownerKey() != owner) return
        if ((nextSnapshot[owner] ?: 0) > SystemClock.elapsedRealtime()) {
            mutable.value = before.copy(notice = "Espera un momento antes de volver a descargar $name.")
            return
        }
        val expected = before.inventory?.byKey?.get(key)?.info?.requestId
        cancelAssets()
        mutable.value = state.value.copy(busy = true, preparingList = name, notice = null)
        updating = scope.launch {
            fun done(note: String?) {
                if (access.value === auth) mutable.value = state.value.copy(busy = false, preparingList = null, notice = note)
            }
            try {
                val plan = withTimeout(60_000) {
                    if (list == null) reader.favoritePlan(auth) { access.value === auth }
                    else reader.playlistPlan(auth, list) { access.value === auth }
                }
                ensureActive()
                if (access.value !== auth) return@launch
                if (plan == null) {
                    done(if (list == null) "Favoritos está vacío. La copia guardada no cambió."
                        else "La playlist está vacía. La copia guardada no cambió.")
                    return@launch
                }
                done(null)
                change(owner) {
                    shelf.keep(owner, plan) { current ->
                        current == expected && access.value === auth && auth.session.expiresAt > System.currentTimeMillis()
                    }
                }
            } catch (_: TimeoutCancellationException) {
                done("Se agotó el tiempo de preparación. No se cambió la copia de $name.")
            } catch (e: CancellationException) { throw e }
            catch (e: OnlineFailure) {
                nextSnapshot[owner] = SystemClock.elapsedRealtime() + e.retryAfterMs
                done(if (list == null && e.kind == OnlineFailure.Kind.UNAVAILABLE)
                    "No pudimos obtener todos tus favoritos. No se cambió la copia guardada." else e.userMessage)
            } catch (_: Exception) { done("No pudimos preparar $name. La copia guardada no cambió.") }
        }
    }

    fun cancelSelection() {
        val name = state.value.preparingList ?: return
        updating?.cancel()
        mutable.value = state.value.copy(busy = false, preparingList = null, notice = "Preparación de $name cancelada.")
    }

    fun save(owner: String, plan: SavePlan) = change(owner) { shelf.keep(owner, plan) }
    fun resume(plan: Selection) = change(plan.owner) { shelf.resume(plan) }
    fun remove(plan: RemovalPlan) {
        val auth = access.value ?: return
        val owner = plan.owner
        val before = state.value
        if (auth.ownerKey() != owner || before.owner != owner) return
        if (!before.enabled || before.preparing || plan.inProgress || !canRemove()) {
            mutable.value = before.copy(notice = "Espera a que terminen las transferencias y sal de la reproducción sin conexión para quitar descargas.")
            return
        }
        // This flag also gates opening the local player while the file transaction is running.
        mutable.value = before.copy(busy = true, removing = true, notice = null)
        scope.launch {
            serial.withLock {
                if (access.value !== auth) return@withLock
                try {
                    val after = withContext(Dispatchers.IO) {
                        shelf.remove(plan) { access.value === auth && canRemove() }
                    }
                    if (access.value === auth) mutable.value = Downloads(owner, after,
                        notice = if (plan.selected.size == 1) "Selección retirada del dispositivo."
                            else "${plan.selected.size} selecciones retiradas del dispositivo.")
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) {
                    val latest = withContext(Dispatchers.IO) { runCatching { shelf.inventory(owner) }.getOrNull() }
                    if (access.value === auth) mutable.value = Downloads(owner, latest, notice =
                        if (e is SelectionChanged) "Las descargas cambiaron. Verifica los archivos y revisa el resumen antes de confirmar otra vez."
                        else "No se completó la limpieza. Pulsa Verificar para comprobar los archivos pendientes.")
                }
            }
        }
    }
    fun dismiss() { mutable.value = state.value.copy(notice = null) }
    private fun change(owner: String, block: () -> Unit) {
        val auth = access.value ?: return
        val before = state.value
        if (owner != auth.ownerKey() || owner != before.owner || !before.enabled) return
        cancelAssets()
        mutable.value = state.value.copy(busy = true, notice = null, assetNote = null)
        scope.launch {
            serial.withLock {
                if (access.value !== auth) return@withLock
                try {
                    val snapshot = withContext(Dispatchers.IO) {
                        block()
                        shelf.inventory(owner)
                    }
                    if (access.value !== auth) {
                        withContext(Dispatchers.IO) { shelf.pause(owner) }
                        return@withLock
                    }
                    if (snapshot.songs.values.none { it.state == FileState.QUEUED }) {
                        mutable.value = Downloads(owner, snapshot, notice = when {
                            snapshot.songs.values.any { it.retryAt > System.currentTimeMillis() } ->
                                "Espera a que termine la pausa del servidor para reintentar."
                            else -> "Guardado en Descargas."
                        })
                        return@withLock
                    }
                    val entry = Run(auth, owner, snapshot.songs.values.filter { it.state == FileState.QUEUED }.map { it.ref })
                    run = entry
                    mutable.value = Downloads(owner, snapshot, scheduled = true)
                    if (!runCatching { schedule(entry.token) }.getOrDefault(false)) {
                        run = null
                        finish(entry, "Android no pudo iniciar la descarga. Usa Continuar en Descargas.")
                    }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    if (access.value === auth) mutable.value = before.copy(preparing = false,
                        notice = "No se pudo actualizar Descargas. Comprueba los archivos.")
                }
            }
        }
    }

    private fun valid(entry: Run) = run === entry && access.value === entry.access
    private fun summary(inventory: Inventory) =
        if (inventory.ready == 1) "1 canción guardada en el dispositivo." else "${inventory.ready} canciones guardadas en el dispositivo."

    private suspend fun finish(entry: Run, message: String?) {
        try {
            val snapshot = withContext(Dispatchers.IO) {
                shelf.pause(entry.owner)
                shelf.inventory(entry.owner)
            }
            if (access.value === entry.access) mutable.value = Downloads(entry.owner, snapshot, notice = message)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            if (access.value === entry.access) mutable.value = Downloads(entry.owner, notice = Problem.STORAGE.text)
        }
    }

    /** Called on the main thread by exactly one Android host. No durable credential in JobInfo. */
    fun execute(token: String, notify: (TransferProgress) -> Unit, done: () -> Unit): Boolean {
        val entry = run?.takeIf { it.token == token && it.job == null && valid(it) } ?: return false
        val progress = MutableStateFlow<TransferProgress?>(null)
        entry.job = scope.launch(start = CoroutineStart.LAZY) {
            val update = launch {
                progress.filterNotNull().collect {
                    if (valid(entry)) {
                        mutable.value = state.value.copy(progress = it)
                        runCatching { notify(it) }
                        // Conflate ticks across the whole batch, including very short files.
                        delay(250)
                    }
                }
            }
            var error: String? = null
            try {
                serial.withLock {
                    var refreshed = SystemClock.elapsedRealtime()
                    while (valid(entry) && shelf.next(entry.access, { valid(entry) }) { row, bytes, total ->
                        progress.value = TransferProgress(row.title, bytes, total)
                    }) {
                        val now = SystemClock.elapsedRealtime()
                        if (now - refreshed >= 1500) {
                            val inventory = withContext(Dispatchers.IO) { shelf.inventory(entry.owner) }
                            if (valid(entry)) mutable.value = state.value.copy(inventory = inventory)
                            refreshed = now
                        }
                    }
                }
            } catch (_: CancellationException) { error = "Descarga pausada. Se conservan las canciones completas." }
            catch (e: TransferFailure) { error = e.problem.text }
            catch (_: Exception) { error = Problem.STORAGE.text }
            finally {
                update.cancel()
                withContext(NonCancellable) {
                    serial.withLock {
                        if (run === entry) {
                            run = null
                            finish(entry, error)
                            val items = state.value.inventory
                            if (error == null && access.value === entry.access && items?.owner == entry.owner)
                                prepare(entry.files.mapNotNull { items.songs[it]?.takeIf { file -> file.ready } }, manual = false)
                        }
                    }
                    done()
                }
            }
        }
        entry.job!!.start()
        return true
    }

    fun pause(token: String? = null) {
        if (token == null) { cancelSelection(); cancelAssets() }
        val entry = run ?: return
        if (token == null || token == entry.token) stop(entry)
    }

    /** Called after revoking the in-memory credential. Wait until the writer has actually stopped. */
    suspend fun quiesce() {
        updating?.cancelAndJoin()
        cancelAssets()
        preparing.withLock { }
        val active = run
        if (active != null) {
            stop(active)
            active.job?.join()
        }
        serial.withLock { }
    }

    private fun stop(entry: Run) {
        if (run !== entry) return
        run = null
        if (entry.job == null) runCatching { cancelPending() }
        entry.job?.cancel()
        scope.launch {
            serial.withLock { finish(entry, "Descarga pausada. Se conservan las canciones completas.") }
        }
    }
}

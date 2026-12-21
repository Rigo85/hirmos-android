package org.hirmos.android.network

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.hirmos.android.data.AccessStore

enum class AccessPhase { INITIAL, LOGIN, READY, UNREACHABLE }
data class OnlineState(
    val phase: AccessPhase = AccessPhase.INITIAL, val server: String = "", val account: Account? = null,
    val busy: Boolean = false, val message: String? = null, val retryAt: Long = 0,
    val albums: List<RemoteAlbum> = emptyList(), val nextCursor: String? = null, val libraryLoaded: Boolean = false,
    val album: RemoteAlbum? = null, val focusTrackId: String? = null,
    val results: LibraryResults? = null, val artistResults: LibraryResults? = null,
)
data class LibraryResults(val term: String, val page: SearchPage, val artist: ArtistCard? = null)

/** One account generation at a time. Destroying a screen cannot own or revoke a session. */
class OnlineRepository(private val gateway: OnlineGateway, private val store: AccessStore,
    private val scope: CoroutineScope, private val allowLabHttp: Boolean = false,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val mutable = MutableStateFlow(OnlineState())
    val state = mutable.asStateFlow()
    private val credential = MutableStateFlow<AccessRecord?>(null)
    // Internal service input only; never placed in UI state, Bundles or logs.
    val authenticatedAccess = credential.asStateFlow()
    private var record: AccessRecord? = null
    private var work: Job? = null
    private var generation = 0L

    fun initialize() {
        if (state.value.phase != AccessPhase.INITIAL || state.value.busy) return
        submit {
            record = storage { store.read() }
            val access = record
            if (access == null) mutable.value = OnlineState(phase = AccessPhase.LOGIN, busy = true)
            else {
                mutable.value = OnlineState(phase = AccessPhase.LOGIN, server = access.server, account = access.session.account, busy = true)
                // Keep the profile visible even if this build no longer accepts its origin,
                // so the user can explicitly forget it and configure another server.
                ServerAddress.parse(access.server, allowLabHttp)
                if (access.cookie != null && access.session.expiresAt > System.currentTimeMillis()) checkSession(access)
                else invalidate()
            }
        }
    }

    fun login(serverText: String, email: String, password: String) {
        if (state.value.phase == AccessPhase.READY || state.value.retryAt > now()) return
        submit {
            val server = ServerAddress.parse(serverText, allowLabHttp)
            require(email.trim().isNotEmpty() && email.length <= 320 && password.isNotEmpty() && password.length <= 1024) { "Revisa el correo y la contraseña." }
            val previous = record
            require(previous == null || (previous.server == server.origin && previous.session.account.email.equals(email.trim(), true))) {
                "Renueva la misma cuenta o elige Usar otra cuenta."
            }
            val result = gateway.login(server, email, password, previous)
            currentCoroutineContext().ensureActive()
            storage { store.write(result) }
            record = result
            credential.value = result
            mutable.value = OnlineState(phase = AccessPhase.READY, server = result.server, account = result.session.account, busy = true)
        }
    }
    fun retrySession() {
        if (state.value.retryAt > now()) return
        submit { record?.let { checkSession(it) } }
    }
    private suspend fun checkSession(access: AccessRecord) {
        val session = gateway.session(access)
        currentCoroutineContext().ensureActive()
        if (session.account.id != access.session.account.id) throw OnlineFailure(OnlineFailure.Kind.ACCOUNT_CHANGED)
        if (session.expiresAt <= System.currentTimeMillis()) throw OnlineFailure(OnlineFailure.Kind.SESSION)
        val renewed = AccessRecord(access.server, session, access.cookie)
        storage { store.write(renewed) }; record = renewed
        credential.value = renewed
        mutable.value = mutable.value.copy(phase = AccessPhase.READY, server = renewed.server, account = session.account)
    }
    fun loadAlbums(more: Boolean = false) {
        if (state.value.phase != AccessPhase.READY || state.value.retryAt > now()) return
        val cursor = if (more) state.value.nextCursor ?: return else null
        submit {
            val page = gateway.albums(requireNotNull(record), cursor)
            currentCoroutineContext().ensureActive()
            // A repeated cursor must not create an endless pagination loop.
            if (page.nextCursor != null && page.nextCursor == cursor) throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
            val albums = if (more) (state.value.albums + page.albums).distinctBy { it.id } else page.albums
            mutable.value = mutable.value.copy(albums = albums, nextCursor = page.nextCursor, libraryLoaded = true)
        }
    }
    suspend fun previewTrack(id: String): RemoteTrack? {
        val access = credential.value ?: return null
        return try {
            val track = gateway.track(access, id)
            currentCoroutineContext().ensureActive()
            track.takeIf { credential.value === access && it.id == id }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: OnlineFailure) { null } // The remote presentation is optional, never an audio permit.
    }

    fun search(query: String) {
        val term = query.trim()
        if (term.length in 1..200) fetchResults(term, null, null)
    }
    fun openArtist(artist: ArtistCard) {
        val results = state.value.results ?: return
        if (artist in results.page.artists) fetchResults(results.term, artist, null)
    }
    fun moreResults() {
        val results = state.value.artistResults ?: state.value.results ?: return
        if (results.page.nextCursor != null) fetchResults(results.term, results.artist, results.page)
    }
    private fun fetchResults(term: String, artist: ArtistCard?, previous: SearchPage?) {
        if (state.value.phase != AccessPhase.READY || state.value.retryAt > now() || state.value.album != null) return
        submit {
            val access = requireNotNull(credential.value)
            val cursor = previous?.nextCursor
            val page = if (artist == null) gateway.search(access, term, cursor)
                else gateway.artistTracks(access, artist.id, cursor)
            currentCoroutineContext().ensureActive()
            if (page.nextCursor != null && page.nextCursor == cursor) throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
            val results = LibraryResults(term, previous?.append(page) ?: page, artist)
            mutable.value = if (artist == null) mutable.value.copy(results = results, artistResults = null)
                else mutable.value.copy(artistResults = results)
        }
    }
    fun closeResults() {
        if (state.value.busy) return
        mutable.value = if (state.value.artistResults != null) mutable.value.copy(artistResults = null, message = null)
            else mutable.value.copy(results = null, message = null)
    }

    fun openAlbum(id: String, focusTrackId: String? = null) {
        if (state.value.phase != AccessPhase.READY || state.value.retryAt > now()) return
        submit {
            val album = gateway.album(requireNotNull(record), id)
            currentCoroutineContext().ensureActive()
            if (album.id != id || (focusTrackId != null && album.startIndex(focusTrackId) == null)) {
                mutable.value = mutable.value.copy(message = "El álbum cambió. Actualiza los resultados para volver a elegir.")
                return@submit
            }
            mutable.value = mutable.value.copy(album = album, focusTrackId = focusTrackId)
        }
    }
    fun closeAlbum() { if (!state.value.busy) mutable.value = mutable.value.copy(album = null, focusTrackId = null, message = null) }

    fun logout(forgetAccount: Boolean = false) {
        credential.value = null
        submit(replace = true) {
            // Join the cancelled writer first. A late login can never undo logout.
            val previous = try { storage { store.read() } ?: record }
                catch (e: OnlineFailure) { if (!forgetAccount) throw e else record }
            val retained = if (forgetAccount) null else previous?.withoutToken()
            storage { store.write(retained) }; record = retained
            mutable.value = OnlineState(phase = AccessPhase.LOGIN, server = retained?.server.orEmpty(),
                account = retained?.session?.account, busy = true)
            if (previous?.cookie != null) {
                try { gateway.logout(previous) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { mutable.value = mutable.value.copy(message =
                    "El acceso se cerró en este dispositivo. No pudimos confirmar el cierre en el servidor; puedes cerrarlo desde tus sesiones.") }
            }
        }
    }
    private suspend fun invalidate() {
        val retained = record?.withoutToken()
        // Remove credentials from memory even if disk persistence fails. It is not a valid online session.
        record = retained
        credential.value = null
        mutable.value = mutable.value.copy(phase = AccessPhase.LOGIN, albums = emptyList(), nextCursor = null,
            libraryLoaded = false, album = null, focusTrackId = null, results = null, artistResults = null)
        storage { store.write(retained) }
    }
    private fun submit(replace: Boolean = false, action: suspend () -> Unit) {
        if (!replace && state.value.busy) return
        val old = work
        if (replace) old?.cancel()
        val own = ++generation
        mutable.value = mutable.value.copy(busy = true, message = null)
        work = scope.launch {
            try {
                if (replace) old?.join()
                ensureActive(); action()
            } catch (e: CancellationException) { throw e }
            catch (e: OnlineFailure) {
                ensureActive()
                if (e.kind in setOf(OnlineFailure.Kind.SESSION, OnlineFailure.Kind.ACCOUNT_CHANGED)) {
                    try { invalidate() }
                    catch (cancelled: CancellationException) { throw cancelled }
                    catch (_: Exception) { /* the error below still denies online access */ }
                } else if (state.value.phase == AccessPhase.INITIAL ||
                    (record?.cookie != null && state.value.phase != AccessPhase.READY)) {
                    mutable.value = mutable.value.copy(phase = AccessPhase.UNREACHABLE)
                }
                mutable.value = mutable.value.copy(message = e.userMessage, retryAt = now() + e.retryAfterMs)
            } catch (e: IllegalArgumentException) {
                mutable.value = mutable.value.copy(phase = if (state.value.phase == AccessPhase.INITIAL) AccessPhase.LOGIN else state.value.phase,
                    message = e.message ?: "Revisa los datos ingresados.")
            } finally { if (generation == own) mutable.value = mutable.value.copy(busy = false) }
        }
    }
    private suspend fun <T> storage(block: () -> T): T = try { withContext(Dispatchers.IO) { block() } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { throw OnlineFailure(OnlineFailure.Kind.STORAGE) }
}

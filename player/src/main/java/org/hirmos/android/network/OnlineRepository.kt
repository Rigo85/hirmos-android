package org.hirmos.android.network

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.hirmos.android.data.AccessStore

enum class AccessPhase { INITIAL, LOGIN, READY, UNREACHABLE }
enum class Destination { HOME, SEARCH, LIBRARY }
enum class LibrarySection { ALBUMS, ARTISTS, TRACKS, GENRES }

sealed interface Detail {
    val key: Long
    data class Album(override val key: Long, val album: RemoteAlbum, val focus: String?) : Detail
    // A link into the current profile's inventory, never an online playback selection.
    data class Saved(override val key: Long, val id: String, val isAlbum: Boolean,
        val focus: String?, val reason: OnlineFailure.Kind? = null) : Detail
    data class Artist(override val key: Long, val info: ArtistDetail, val songs: SongPage?,
        val songError: String? = null) : Detail
    data class Style(override val key: Long, val genre: GenreDetail) : Detail
    data class Year(override val key: Long, val year: Int, val page: AlbumPage) : Detail
    data class Recent(override val key: Long, val page: SongPage) : Detail
    data class Listening(override val key: Long, val page: Habits) : Detail
}

data class OnlineState(
    val phase: AccessPhase = AccessPhase.INITIAL, val server: String = "", val account: Account? = null,
    val busy: Boolean = false, val message: String? = null, val retryAt: Long = 0,
    val validatingSession: Boolean = false,
    val reading: Boolean = false, val pending: Detail.Saved? = null, val failure: OnlineFailure.Kind? = null,
    val searchTerm: String = "",
    val albums: List<RemoteAlbum> = emptyList(), val nextCursor: String? = null, val libraryLoaded: Boolean = false,
    val destination: Destination = Destination.HOME, val section: LibrarySection = LibrarySection.ALBUMS,
    val withAlbums: Boolean = false, val artists: ArtistPage? = null, val songs: SongPage? = null,
    val genres: List<Genre>? = null, val home: LibraryHome? = null, val results: LibraryResults? = null,
    val history: List<Detail> = emptyList(), val catalogRevision: Long = 0,
    // Only navigation or an explicit filter changes the selected library. A radio event never does.
    val deviceRoot: Boolean = false,
) {
    val canNavigate get() = phase == AccessPhase.READY && (!busy || reading)
    val detail get() = history.lastOrNull()
    val album get() = (detail as? Detail.Album)?.album
    val focusTrackId get() = (detail as? Detail.Album)?.focus
    val artistResults get() = detail as? Detail.Artist
    val loaded get() = when (destination) {
        Destination.HOME -> home != null
        Destination.SEARCH -> true
        Destination.LIBRARY -> when (section) {
            LibrarySection.ALBUMS -> libraryLoaded
            LibrarySection.ARTISTS -> artists != null
            LibrarySection.TRACKS -> songs != null
            LibrarySection.GENRES -> genres != null
        }
    }
    fun browsingSaved(network: Boolean): Boolean {
        val page = detail
        if (page != null) return page is Detail.Saved
        val visible = if (destination == Destination.SEARCH) results?.term == searchTerm else loaded
        return deviceRoot || (!network && !visible)
    }
    fun push(page: Detail) = copy(history = history.takeLast(11) + page)
}
data class LibraryResults(val term: String, val page: SearchPage)

/** One account generation at a time. Destroying a screen cannot own or revoke a session. */
class OnlineRepository(private val gateway: OnlineGateway, private val store: AccessStore,
    private val scope: CoroutineScope, private val allowLabHttp: Boolean = false,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private val mutable = MutableStateFlow(OnlineState())
    val state = mutable.asStateFlow()
    private val credential = MutableStateFlow<AccessRecord?>(null)
    // Internal service input only; never placed in UI state, Bundles or logs.
    val authenticatedAccess = credential.asStateFlow()
    internal var artworkPool = ArtworkPool(scope, ::artwork)
        private set

    internal var lastSong: org.hirmos.android.online.LastSong? = null
    private fun replaceAccess(access: AccessRecord?) {
        lastSong = null
        artworkPool.close()
        artworkPool = ArtworkPool(scope, ::artwork)
        credential.value = access
    }

    private var record: AccessRecord? = null
    private var work: Job? = null
    private var generation = 0L
    private var parked = false

    /** Preserve the credential envelope, including an expired profile, without starting session validation. */
    internal suspend fun park(): AccessRecord? {
        parked = true
        generation++
        val old = work
        work = null
        old?.cancel()
        replaceAccess(null)
        old?.join()
        val profile = storage { store.read() }
        record = profile
        mutable.value = OnlineState(phase = AccessPhase.LOGIN, server = profile?.server.orEmpty(),
            account = profile?.session?.account, retryAt = state.value.retryAt)
        return profile
    }

    /** The explicit return may validate the stored account. It never takes playback ownership. */
    internal fun requestReturn() {
        parked = false
        val profile = record ?: return
        if (profile.cookie != null && profile.session.expiresAt > System.currentTimeMillis()) retrySession()
    }

    internal fun restartLogin() {
        parked = false
        mutable.value = OnlineState()
        initialize()
    }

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
            replaceAccess(result)
            mutable.value = OnlineState(phase = AccessPhase.READY, server = result.server, account = result.session.account, busy = true)
        }
    }
    fun retrySession() {
        if (state.value.retryAt > now()) return
        submit(session = true) { record?.let { checkSession(it) } }
    }
    private suspend fun checkSession(access: AccessRecord) {
        // A read-only access check may yield immediately to an explicit offline entry.
        mutable.value = state.value.copy(validatingSession = true)
        val session = try { gateway.session(access) }
        finally {
            // Only the pending read may yield. Do not interrupt storage or session invalidation.
            if (currentCoroutineContext().isActive) mutable.value = state.value.copy(validatingSession = false)
        }
        currentCoroutineContext().ensureActive()
        if (session.account.id != access.session.account.id) throw OnlineFailure(OnlineFailure.Kind.ACCOUNT_CHANGED)
        if (session.expiresAt <= System.currentTimeMillis()) throw OnlineFailure(OnlineFailure.Kind.SESSION)
        val renewed = AccessRecord(access.server, session, access.cookie)
        storage { store.write(renewed) }; record = renewed
        replaceAccess(renewed)
        mutable.value = mutable.value.copy(phase = AccessPhase.READY, server = renewed.server, account = session.account)
    }
    private fun ready() = state.value.phase == AccessPhase.READY && !state.value.busy && state.value.retryAt <= now()
    private fun validateCursor(cursor: String?, next: String?) {
        if (next != null && (next == cursor || next.isBlank())) throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
    }

    /** Only catalogue reads are replaceable. Account transitions and playback have separate lifetimes. */
    fun cancelRead(): Boolean {
        if (!state.value.reading || !state.value.canNavigate) return false
        generation++
        val old = work
        work = null
        old?.cancel()
        mutable.value = state.value.copy(busy = false, reading = false, pending = null)
        return true
    }

    fun navigate(destination: Destination, section: LibrarySection = state.value.section, device: Boolean = false) {
        if (!state.value.canNavigate) return
        cancelRead()
        val before = state.value
        mutable.value = before.copy(destination = destination, section = section, history = emptyList(),
            deviceRoot = device, message = null, failure = null)
        if (!device && destination == Destination.HOME && before.home != null) loadPage()
    }

    fun selectDeviceRoot(selected: Boolean) {
        if (!state.value.canNavigate || state.value.detail != null) return
        cancelRead()
        mutable.value = state.value.copy(deviceRoot = selected)
    }

    fun openSaved(id: String, isAlbum: Boolean, focus: String? = null) {
        if (id.isBlank() || !state.value.canNavigate) return
        cancelRead()
        val snapshot = state.value
        val current = snapshot.detail as? Detail.Saved
        if (current?.id == id && current.isAlbum == isAlbum && current.focus == focus) return
        mutable.value = snapshot.push(Detail.Saved(++generation, id, isAlbum, focus))
            .copy(message = null, failure = null)
    }

    /** Resolve only a pending tap locally. A loaded page and its history survive any outage. */
    fun useDevice() {
        val before = state.value
        if (!before.canNavigate) return
        val target = before.pending
        cancelRead()
        if (target != null) openSaved(target.id, target.isAlbum, target.focus)
    }

    fun back(): Boolean {
        if (state.value.phase != AccessPhase.READY) return false
        if (cancelRead()) return true
        val before = state.value
        if (before.busy) return true
        mutable.value = when {
            before.detail != null -> before.copy(history = before.history.dropLast(1), message = null, failure = null)
            before.destination != Destination.HOME -> before.copy(destination = Destination.HOME, message = null, failure = null)
            else -> return false
        }
        return true
    }
    fun loadPage(more: Boolean = false, filter: Boolean = state.value.withAlbums, refresh: Boolean = false) {
        if (!ready() || state.value.detail != null) return
        val before = state.value
        submit {
            val access = requireNotNull(credential.value)
            val result = when (before.destination) {
                Destination.HOME -> before.copy(home = gateway.home(access))
                Destination.SEARCH -> return@submit
                Destination.LIBRARY -> when (before.section) {
                    LibrarySection.ALBUMS -> {
                        val cursor = if (more) before.nextCursor ?: return@submit else null
                        val page = gateway.albums(access, cursor)
                        validateCursor(cursor, page.nextCursor)
                        val albums = (if (more) before.albums else emptyList()) + page.albums
                        before.copy(albums = albums.distinctBy { it.id }, nextCursor = page.nextCursor, libraryLoaded = true)
                    }
                    LibrarySection.ARTISTS -> {
                        if (more && before.withAlbums != filter) return@submit
                        val cursor = if (more) before.artists?.nextCursor ?: return@submit else null
                        val page = gateway.artists(access, cursor, filter)
                        validateCursor(cursor, page.nextCursor)
                        val artists = (if (more) before.artists?.artists.orEmpty() else emptyList()) + page.artists
                        before.copy(artists = page.copy(artists = artists.distinctBy { it.id }), withAlbums = filter)
                    }
                    LibrarySection.TRACKS -> {
                        val cursor = if (more) before.songs?.nextCursor ?: return@submit else null
                        val page = gateway.songs(access, cursor)
                        validateCursor(cursor, page.nextCursor)
                        val songs = (if (more) before.songs?.tracks.orEmpty() else emptyList()) + page.tracks
                        before.copy(songs = page.copy(tracks = songs.distinctBy { it.id }))
                    }
                    LibrarySection.GENRES -> before.copy(genres = gateway.genres(access))
                }
            }
            currentCoroutineContext().ensureActive()
            mutable.value = result.copy(message = null, busy = true,
                catalogRevision = before.catalogRevision + if (refresh) 1 else 0)
        }
    }
    suspend fun artwork(key: ArtworkKey, tag: String?): ArtworkReply {
        val access = credential.value ?: return ArtworkReply.Absent
        val image = gateway.artwork(access, key, tag)
        currentCoroutineContext().ensureActive()
        return if (credential.value === access) image else ArtworkReply.Absent
    }
    suspend fun stats(): LibraryStats? {
        val access = credential.value ?: return null
        return try { gateway.stats(access)?.takeIf { credential.value === access } }
            catch (_: OnlineFailure) { null } // Counts are optional. Never claim there are zero items on failure.
    }
    private suspend fun <T> authorized(load: suspend (AccessRecord) -> T): T {
        val access = credential.value ?: throw OnlineFailure(OnlineFailure.Kind.SESSION)
        val result = load(access)
        currentCoroutineContext().ensureActive()
        if (credential.value !== access) throw OnlineFailure(OnlineFailure.Kind.SESSION)
        return result
    }
    suspend fun lyrics(track: String) = authorized { gateway.lyrics(it, track) }
    suspend fun lookup(ids: List<String>) = authorized { gateway.lookup(it, ids.distinct()) }

    suspend fun previewTrack(id: String): RemoteTrack? {
        val access = credential.value ?: return null
        return try {
            val track = gateway.track(access, id)
            currentCoroutineContext().ensureActive()
            track.takeIf { credential.value === access && it.id == id }
        } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: OnlineFailure) { null } // The remote presentation is optional, never an audio permit.
    }

    fun search(query: String, device: Boolean = false) {
        val term = query.trim()
        if (term.length in 1..200 && state.value.canNavigate) {
            navigate(Destination.SEARCH, device = device)
            mutable.value = state.value.copy(searchTerm = term)
            if (!device && ready()) fetchResults(term, null)
        }
    }
    fun openGenre(genre: Genre) {
        if (state.value.genres?.contains(genre) == true) fetchGenre(genre.name)
    }
    fun openRecent(more: Boolean = false) {
        if (!ready()) return
        val previous = (state.value.detail as? Detail.Recent)?.takeIf { more }
        val cursor = if (more) previous?.page?.nextCursor ?: return else null
        submit {
            val page = gateway.recent(requireNotNull(credential.value), cursor)
            currentCoroutineContext().ensureActive()
            validateCursor(cursor, page.nextCursor)
            mutable.value = if (previous == null) state.value.push(Detail.Recent(generation, page))
                else state.value.copy(history = state.value.history.dropLast(1) +
                    previous.copy(page = SongPage((previous.page.tracks + page.tracks).distinctBy { it.id }, page.nextCursor)))
        }
    }
    fun openHabits(query: HabitQuery = HabitQuery(), more: Boolean = false) {
        if (!ready()) return
        val previous = state.value.detail as? Detail.Listening
        val cursor = if (more) previous?.page?.takeIf { it.query == query }?.nextCursor ?: return else null
        submit {
            val page = gateway.habits(requireNotNull(credential.value), query, cursor)
            currentCoroutineContext().ensureActive()
            validateCursor(cursor, page.nextCursor)
            val detail = if (more && previous != null) previous.copy(page = previous.page.append(page))
                else Detail.Listening(generation, page)
            mutable.value = if (previous == null) state.value.push(detail)
                else state.value.copy(history = state.value.history.dropLast(1) + detail)
        }
    }
    fun openDetailGenre(reference: String) {
        val current = state.value
        if (reference.isNotBlank() && (current.artistResults?.info?.genreLinks?.containsValue(reference) == true ||
                current.album?.genres?.contains(reference) == true)) fetchGenre(reference)
    }
    fun openAlbumYear(more: Boolean = false) {
        if (!ready()) return
        val previous = state.value.detail as? Detail.Year
        val year = if (more) previous?.year ?: return else state.value.album?.year ?: return
        if (year !in 1..9999) return
        val cursor = if (more) previous?.page?.nextCursor ?: return else null
        submit {
            val page = gateway.albums(requireNotNull(credential.value), cursor, year)
            currentCoroutineContext().ensureActive()
            validateCursor(cursor, page.nextCursor)
            if (page.albums.any { it.year != year }) throw OnlineFailure(OnlineFailure.Kind.RESPONSE)
            val albums = (previous?.page?.albums.orEmpty() + page.albums).distinctBy { it.id }
            val detail = Detail.Year(previous?.key ?: generation, year, AlbumPage(albums, page.nextCursor))
            mutable.value = if (previous == null) state.value.push(detail)
                else state.value.copy(history = state.value.history.dropLast(1) + detail)
        }
    }
    private fun fetchGenre(name: String) {
        if (!ready()) return
        submit {
            val page = gateway.genre(requireNotNull(credential.value), name)
            currentCoroutineContext().ensureActive()
            mutable.value = state.value.push(Detail.Style(generation, page))
        }
    }
    fun openArtist(artist: ArtistCard) = openArtist(artist.id)
    fun openArtist(id: String) {
        if (!state.value.canNavigate || state.value.retryAt > now() || id.isBlank()) return
        cancelRead()
        submit(target = Detail.Saved(generation + 1, id, false, null)) { showArtist(requireNotNull(credential.value), id) }
    }
    private suspend fun <T : Any> readDetail(id: String, isAlbum: Boolean, focus: String? = null,
        read: suspend () -> T): T? = try {
        read()
    } catch (e: OnlineFailure) {
        currentCoroutineContext().ensureActive()
        if (e.kind != OnlineFailure.Kind.NETWORK && e.kind != OnlineFailure.Kind.UNAVAILABLE) throw e
        val before = state.value
        val current = before.detail as? Detail.Saved
        // "Ver ficha online" may fail repeatedly. Update the notice in place so one
        // Back still reaches the previous screen and the current scroll position survives.
        val local = if (current?.id == id && current.isAlbum == isAlbum && current.focus == focus)
            before.copy(history = before.history.dropLast(1) + current.copy(reason = e.kind))
        else before.push(Detail.Saved(generation, id, isAlbum, focus, e.kind))
        mutable.value = local.copy(retryAt = now() + e.retryAfterMs)
        null
    }
    private suspend fun showArtist(access: AccessRecord, id: String) {
        val artist = readDetail(id, isAlbum = false) { gateway.artist(access, id) } ?: return
        currentCoroutineContext().ensureActive()
        // Use the canonical reference chosen by Hirmos, even if we came from a variant.
        val detail = Detail.Artist(generation, artist, null)
        val result = loadArtistSongs(access, detail)
        currentCoroutineContext().ensureActive()
        mutable.value = state.value.push(result)
    }
    private suspend fun loadArtistSongs(access: AccessRecord, artist: Detail.Artist): Detail.Artist {
        val cursor = artist.songs?.nextCursor
        return try {
            val page = gateway.artistTracks(access, artist.info.artist.id, cursor)
            validateCursor(cursor, page.nextCursor)
            val tracks = (artist.songs?.tracks.orEmpty() + page.tracks).distinctBy { it.id }
            artist.copy(songs = SongPage(tracks, page.nextCursor), songError = null)
        } catch (e: OnlineFailure) {
            currentCoroutineContext().ensureActive()
            if (e.kind in setOf(OnlineFailure.Kind.ACCOUNT_CHANGED, OnlineFailure.Kind.SESSION)) throw e
            mutable.value = state.value.copy(retryAt = now() + e.retryAfterMs)
            artist.copy(songError = e.userMessage)
        }
    }
    fun moreArtistSongs() {
        val artist = state.value.artistResults ?: return
        if (!ready() || (artist.songs != null && artist.songs.nextCursor == null)) return
        submit {
            val result = loadArtistSongs(requireNotNull(credential.value), artist)
            currentCoroutineContext().ensureActive()
            mutable.value = state.value.copy(history = state.value.history.dropLast(1) + result)
        }
    }
    fun moreResults() {
        val results = state.value.results ?: return
        if (ready() && results.page.nextCursor != null) fetchResults(results.term, results.page)
    }
    private fun fetchResults(term: String, previous: SearchPage?) {
        submit {
            val cursor = previous?.nextCursor
            val page = gateway.search(requireNotNull(credential.value), term, cursor)
            currentCoroutineContext().ensureActive()
            validateCursor(cursor, page.nextCursor)
            mutable.value = mutable.value.copy(results = LibraryResults(term, previous?.append(page) ?: page))
        }
    }
    fun openAlbum(id: String, focusTrackId: String? = null) = readAlbum(id, focusTrackId, null)

    // Saved album headers have an album ID and display credit, but no album artist ID.
    // Resolve that reference only on tap. The first track may belong to a guest.
    internal fun openAlbumArtist(id: String, credit: String) = readAlbum(id, null, credit)

    private fun readAlbum(id: String, focusTrackId: String?, credit: String?) {
        if (!state.value.canNavigate || state.value.retryAt > now() || id.isBlank()) return
        cancelRead()
        submit(target = if (credit == null) Detail.Saved(generation + 1, id, true, focusTrackId) else null) {
            val access = requireNotNull(record)
            val album = readDetail(id, isAlbum = true, focus = focusTrackId) { gateway.album(access, id) } ?: return@submit
            currentCoroutineContext().ensureActive()
            if (album.id != id || (focusTrackId != null && album.startIndex(focusTrackId) == null)) {
                mutable.value = mutable.value.copy(message = "El álbum cambió. Actualiza los resultados para volver a elegir.")
                return@submit
            }
            if (credit != null && credit.isNotBlank() && credit == album.artist && !album.artistId.isNullOrBlank()) {
                showArtist(access, album.artistId)
                return@submit
            }
            val note = when {
                credit == null -> null
                credit != album.artist -> "Cambió el artista del álbum. Revisa los créditos actuales."
                else -> "Este álbum no tiene un artista vinculado."
            }
            mutable.value = state.value.push(Detail.Album(generation, album, focusTrackId)).copy(message = note)
        }
    }

    fun logout(forgetAccount: Boolean = false) {
        if (parked) return
        replaceAccess(null)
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
        replaceAccess(null)
        mutable.value = OnlineState(phase = AccessPhase.LOGIN, server = state.value.server, account = retained?.session?.account, busy = true)
        storage { store.write(retained) }
    }
    private fun submit(replace: Boolean = false, session: Boolean = false,
        target: Detail.Saved? = null, action: suspend () -> Unit) {
        if (parked || !replace && state.value.busy) return
        val old = work
        if (replace) old?.cancel()
        val own = ++generation
        val reading = !replace && !session && state.value.phase == AccessPhase.READY
        mutable.value = mutable.value.copy(busy = true, validatingSession = false, reading = reading, pending = target, message = null, failure = null)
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
                mutable.value = mutable.value.copy(message = e.userMessage, failure = e.kind, retryAt = now() + e.retryAfterMs)
            } catch (e: IllegalArgumentException) {
                ensureActive()
                mutable.value = mutable.value.copy(phase = if (state.value.phase == AccessPhase.INITIAL) AccessPhase.LOGIN else state.value.phase,
                    message = e.message ?: "Revisa los datos ingresados.")
            } finally { if (generation == own) mutable.value = mutable.value.copy(busy = false, validatingSession = false, pending = null, reading = false) }
        }
    }
    private suspend fun <T> storage(block: () -> T): T = try { withContext(Dispatchers.IO) { block() } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { throw OnlineFailure(OnlineFailure.Kind.STORAGE) }
}

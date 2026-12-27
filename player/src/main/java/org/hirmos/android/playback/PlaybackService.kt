package org.hirmos.android.playback

import android.app.PendingIntent
import android.content.Intent
import android.net.TrafficStats
import android.os.BatteryManager
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.PowerManager
import android.os.SystemClock
import android.os.Bundle
import android.util.Log
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.preload.DefaultPreloadManager
import androidx.media3.session.*
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import org.hirmos.android.HirmosApplication
import org.hirmos.android.MainActivity
import org.hirmos.android.R
import org.hirmos.android.data.PlaybackCheckpoint
import org.hirmos.android.data.PlaybackModeStore
import org.hirmos.android.BuildConfig
import org.hirmos.android.network.*
import org.hirmos.android.online.*
import org.hirmos.android.downloads.ownerKey
import org.hirmos.android.offline.LocalPhase
import org.hirmos.android.offline.LocalView
import org.hirmos.android.offline.OfflinePlayer
import org.hirmos.android.offline.SavedGroup
import kotlinx.coroutines.*
import java.io.FileDescriptor
import java.io.PrintWriter

@UnstableApi
class PlaybackService : MediaSessionService() {
    private lateinit var player: ExoPlayer
    private lateinit var facade: CoordinatedPlayer
    private lateinit var mediaSource: AuthenticatedMediaSource
    private lateinit var preload: DefaultPreloadManager
    private lateinit var modeStore: PlaybackModeStore
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var onlineRequested = false
    private var local: OfflinePlayer? = null
    private var changingMode = false
    private var coordinator: OnlineCoordinator? = null
    private var metrics: PlaybackMetrics? = null
    private var connecting: Job? = null
    private var selectionRequest: Job? = null
    private var installedAccess: AccessRecord? = null
    private val app get() = application as HirmosApplication
    private var session: MediaSession? = null
    private val handler = Handler(Looper.getMainLooper())
    private val restored = SettableFuture.create<PlaybackCheckpoint>()
    private var ready = false
    private var destroyed = false
    private val checkpoints get() = (application as HirmosApplication).checkpoints
    private val checkpointTick = object : Runnable {
        override fun run() {
            if (!destroyed && player.isPlaying) {
                saveCheckpoint()
                handler.postDelayed(this, 5_000)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        app.offline.show(LocalView())
        modeStore = PlaybackModeStore(this)
        mediaSource = AuthenticatedMediaSource(this, BuildConfig.ALLOW_LAB_HTTP)
        val builder = DefaultPreloadManager.Builder(this) {
            DefaultPreloadManager.PreloadStatus.specifiedRangeLoaded(NEXT_AUDIO_MS)
        }.setMediaSourceFactory(mediaSource.factory)
        preload = builder.build()
        player = builder.buildExoPlayer(ExoPlayer.Builder(this).setMaxSeekToPreviousPositionMs(3_000)).apply {
            setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA)
                .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            setHandleAudioBecomingNoisy(true)
            setWakeMode(C.WAKE_MODE_LOCAL)
            // Audio offload stays disabled (Media3 default) until background coordination is measured.
            addListener(object : Player.Listener {
                override fun onEvents(player: Player, events: Player.Events) {
                    if (events.containsAny(Player.EVENT_MEDIA_ITEM_TRANSITION, Player.EVENT_POSITION_DISCONTINUITY,
                            Player.EVENT_PLAY_WHEN_READY_CHANGED, Player.EVENT_REPEAT_MODE_CHANGED,
                            Player.EVENT_PLAYBACK_STATE_CHANGED)) saveCheckpoint()
                    coordinator?.audioChanged()
                }
                override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                    if (!playWhenReady && reason in setOf(Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_FOCUS_LOSS,
                            Player.PLAY_WHEN_READY_CHANGE_REASON_AUDIO_BECOMING_NOISY)) coordinator?.systemPause()
                }
                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    handler.removeCallbacks(checkpointTick)
                    if (isPlaying) handler.postDelayed(checkpointTick, 5_000)
                    metrics?.let {
                        it.playing(isPlaying)
                        if (isPlaying || !playWhenReady) sampleResources(it)
                    }
                    Log.i(TAG, "playing=$isPlaying position=$currentPosition")
                }
                override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                    Log.i(TAG, "transition reason=$reason")
                }
                override fun onPlayerError(error: PlaybackException) {
                    Log.e(TAG, "playback_failed code=${error.errorCodeName}")
                    val response = generateSequence(error.cause) { it.cause }
                        .filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>().firstOrNull()
                    coordinator?.audioFailed(when {
                        response?.responseCode in setOf(401, 403) -> "authentication"
                        response?.responseCode == 404 -> "not_found"
                        response != null -> "service_unavailable"
                        error.errorCode in 3000..3999 -> "decode"
                        error.errorCode in 4000..4999 -> "unsupported"
                        else -> "service_unavailable"
                    }, response?.headerFields?.entries?.firstOrNull { it.key.equals("Retry-After", true) }
                        ?.value?.firstOrNull()?.let { HirmosHttp.retryAfter(it) } ?: 0)
                }
            })
        }
        val artwork = SessionArtwork(serviceScope) { resources.openRawResource(R.raw.hirmos_cover).use { it.readBytes() } }
        facade = CoordinatedPlayer(player, { onlineRequested }, { coordinator }, app.onlinePlayback,
            { app.online.artworkPool.takeIf { installedAccess != null && installedAccess === app.online.authenticatedAccess.value } },
            artwork)
        setMediaNotificationProvider(DefaultMediaNotificationProvider(this).apply { setSmallIcon(R.drawable.hirmos_mark) })
        val activity = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        session = MediaSession.Builder(this, facade).setSessionActivity(activity)
            .setCallback(SessionCallback()).build()
        val saved = checkpoints.load()
        saved.addListener({
            if (!destroyed) {
                val checkpoint = try { saved.get() } catch (_: Exception) { PlaybackCheckpoint() }
                serviceScope.launch {
                    try {
                        val mode = modeStore.read()
                        onlineRequested = mode.online
                        if (mode.owner != null) restoreDownloads(mode.owner)
                        else {
                            if (onlineRequested) {
                                app.onlinePlayback.mutable.value = OnlinePlaybackState(active = true, connecting = true)
                                app.online.initialize()
                            } else restoreLocal(checkpoint)
                            app.offline.show(LocalView(LocalPhase.STANDARD))
                        }
                        ready = true; restored.set(checkpoint); facade.refresh()
                        if (onlineRequested) app.online.authenticatedAccess.value?.let(::connectOnline)
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) {
                        onlineRequested = false
                        ready = true; restored.set(checkpoint)
                        unavailable()
                    }
                }
            }
        }, mainExecutor)
        serviceScope.launch { app.online.authenticatedAccess.collect { access ->
            if (ready && onlineRequested) {
                if (access == null) {
                    app.stopReports()
                    connecting?.cancel(); selectionRequest?.cancel(); coordinator?.close(); coordinator = null
                    metrics = null; installedAccess = null; player.pause(); player.clearMediaItems()
                    app.onlinePlayback.mutable.value = OnlinePlaybackState(active = true, message = "Renueva el acceso online para continuar.")
                    facade.refresh()
                } else if (installedAccess?.cookie != access.cookie || installedAccess?.server != access.server) connectOnline(access)
            }
        } }
        Log.i(TAG, "service_created")
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? =
        session.takeIf { controllerInfo.uid == Process.myUid() || controllerInfo.isTrusted }

    private inner class SessionCallback : MediaSession.Callback {
        override fun onConnectAsync(session: MediaSession, controller: MediaSession.ControllerInfo): ListenableFuture<MediaSession.ConnectionResult> {
            if (controller.uid != Process.myUid() && !controller.isTrusted)
                return Futures.immediateFuture(MediaSession.ConnectionResult.reject())
            // Explicit capabilities: future library defaults cannot silently grant catalog/URI mutation.
            val commands = Player.Commands.Builder().addAll(
                Player.COMMAND_PLAY_PAUSE, Player.COMMAND_PREPARE, Player.COMMAND_STOP,
                Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM, Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
                Player.COMMAND_SEEK_BACK, Player.COMMAND_SEEK_FORWARD, Player.COMMAND_SEEK_TO_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_NEXT, Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
                Player.COMMAND_SEEK_TO_PREVIOUS, Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
                Player.COMMAND_SET_REPEAT_MODE, Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
                Player.COMMAND_GET_TIMELINE, Player.COMMAND_GET_METADATA,
                Player.COMMAND_GET_AUDIO_ATTRIBUTES, Player.COMMAND_GET_VOLUME, Player.COMMAND_GET_DEVICE_VOLUME,
            ).build()
            return Futures.immediateFuture(MediaSession.ConnectionResult.AcceptedResultBuilder(session, controller)
                .setAvailablePlayerCommands(commands).setAvailableSessionCommands(if (controller.uid == Process.myUid())
                    SessionCommands.Builder().apply { ONLINE_COMMANDS.forEach { add(SessionCommand(it, Bundle.EMPTY)) } }.build()
                    else SessionCommands.EMPTY).build())
        }

        override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo,
            customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
            if (controller.uid != Process.myUid() || customCommand.customAction !in ONLINE_COMMANDS)
                return Futures.immediateFuture(SessionResult(SessionError.ERROR_PERMISSION_DENIED))
            val future = SettableFuture.create<SessionResult>()
            serviceScope.launch {
                try {
                    withTimeout(15_000) { while (!ready) delay(20) }
                    val action = customCommand.customAction
                    if (changingMode || !allowed(action)) {
                        future.set(SessionResult(SessionError.ERROR_INVALID_STATE))
                        return@launch
                    }
                    when (customCommand.customAction) {
                        OPEN_DOWNLOADS, REQUEST_ONLINE, CANCEL_RETURN, FINISH_RETURN, CHANGE_PROFILE, RESET_MODE ->
                            switch(action, args)
                        PLAY_DOWNLOADS -> app.offline.take(args.getString("choice"))?.let { local?.play(it) }
                        CONNECT_ONLINE -> {
                            val automatic = args.getBoolean("restoreControl")
                            if (automatic && (!onlineRequested || !app.onlinePlayback.state.value.automaticReconnect ||
                                    installedAccess !== app.online.authenticatedAccess.value)) {
                                future.set(SessionResult(SessionResult.RESULT_SUCCESS))
                                return@launch
                            }
                            if (!onlineRequested) {
                                if (app.online.authenticatedAccess.value == null) error("No authenticated access")
                                changingMode = true
                                try { saveCheckpoint(); modeStore.save(true); onlineRequested = true }
                                finally { changingMode = false }
                            }
                            app.onlinePlayback.mutable.value = app.onlinePlayback.state.value.copy(active = true)
                            app.online.authenticatedAccess.value?.let {
                                // Never replace a healthy coordinator, its audio buffer, or a handshake in progress.
                                if (coordinator?.active != true && connecting?.isActive != true) connectOnline(it)
                            }
                            facade.refresh()
                        }
                        LOCAL_SAMPLES -> {
                            changingMode = true
                            try {
                                app.stopReports()
                                connecting?.cancelAndJoin(); selectionRequest?.cancelAndJoin()
                                val old = coordinator
                                try { old?.detach() } finally {
                                    old?.close()
                                    if (coordinator === old) coordinator = null
                                }
                                modeStore.save(false); onlineRequested = false; installedAccess = null; metrics = null
                                val checkpoint = withContext(Dispatchers.IO) { checkpoints.load().get() }
                                restoreLocal(checkpoint); app.onlinePlayback.mutable.value = OnlinePlaybackState(); facade.refresh()
                            } finally { changingMode = false }
                        }
                        SELECT_TRACK, SELECT_QUEUE_ITEM, SELECT_LIST, SELECT_ALBUM -> prepareSelection(customCommand.customAction, args)
                        ONLINE_CONTROL -> coordinator?.control(requireNotNull(args.getString("action")),
                            if (args.containsKey("position")) args.getLong("position") else null,
                            args.getBundle("remote")?.remoteTarget())
                        ONLINE_CLAIM -> {
                            val target = coordinator
                            if (target?.connected != true) {
                                metrics?.claim(PlaybackMetrics.Claim.UNAVAILABLE)
                                connectionUnavailable("Vuelve a conectar antes de tomar el control.")
                                future.set(SessionResult(SessionError.ERROR_UNKNOWN))
                                return@launch
                            }
                            target.claim()
                        }
                        ONLINE_REPEAT -> coordinator?.repeat(requireNotNull(args.getString("mode")))
                        CONFIRM_REPLACE -> coordinator?.confirmReplace()
                        KEEP_QUEUE -> coordinator?.keepQueue()
                    }
                    future.set(SessionResult(SessionResult.RESULT_SUCCESS))
                } catch (_: TimeoutCancellationException) {
                    showOnlineMessage("El reproductor tardó en iniciar. Vuelve a intentarlo.")
                    future.set(SessionResult(SessionError.ERROR_UNKNOWN))
                } catch (e: CancellationException) { future.cancel(false); throw e }
                catch (failure: Exception) {
                    // Never log arguments or exception text. The message may contain private endpoint information.
                    val action = customCommand.customAction
                    val category = if (failure is android.os.NetworkOnMainThreadException) "thread" else "service"
                    Log.w(TAG, "command=${action.substringAfterLast('.')} outcome=$category")
                    if (action in LOCAL_COMMANDS) {
                        if (action == PLAY_DOWNLOADS) app.offline.message("No pudimos abrir la selección de este dispositivo.")
                        else unavailable()
                        future.set(SessionResult(SessionError.ERROR_UNKNOWN))
                        return@launch
                    }
                    if (action == ONLINE_CLAIM) metrics?.claim(PlaybackMetrics.Claim.FAILED)
                    if (coordinator?.connected != true) connectionUnavailable("Se perdió la conexión con el reproductor. Vuelve a conectar.")
                    else showOnlineMessage(if (action == ONLINE_CLAIM) "No pudimos tomar el control. Inténtalo de nuevo."
                        else "No pudimos completar esta operación.")
                    future.set(SessionResult(SessionError.ERROR_UNKNOWN))
                }
            }
            return future
        }

        override fun onPlaybackResumption(session: MediaSession, controller: MediaSession.ControllerInfo,
            isForPlayback: Boolean): ListenableFuture<MediaSession.MediaItemsWithStartPosition> =
            if (onlineRequested) Futures.immediateFailedFuture(IllegalStateException("Open Hirmos to explicitly resume online playback"))
            else Futures.transform(restored, { checkpoint ->
                check(!onlineRequested && !changingMode) { "Open Hirmos to explicitly resume online playback" }
                local?.let { return@transform it.resumable() }
                check(app.offline.state.value.phase == LocalPhase.STANDARD)
                checkNotNull(checkpoint)
                MediaSession.MediaItemsWithStartPosition(LabCatalog.items(this@PlaybackService),
                    LabCatalog.ids.indexOf(checkpoint.mediaId), checkpoint.positionMs)
            }, mainExecutor)
    }

    private fun allowed(action: String) = when (app.offline.state.value.phase) {
        LocalPhase.STANDARD -> action == OPEN_DOWNLOADS || action !in LOCAL_COMMANDS
        LocalPhase.LOCAL -> action == PLAY_DOWNLOADS || action == REQUEST_ONLINE
        LocalPhase.RETURNING -> action == CANCEL_RETURN || action == FINISH_RETURN || action == CHANGE_PROFILE
        LocalPhase.UNAVAILABLE -> action == RESET_MODE
        else -> false
    }

    private suspend fun switch(action: String, args: Bundle) {
        changingMode = true
        try {
            when (action) {
                OPEN_DOWNLOADS -> {
                    val state = app.online.state.value
                    val account = state.account ?: return
                    val owner = ownerKey(state.server, account.id)
                    // Reject taps from an earlier profile, even when credentials just changed.
                    if (args.getString("owner") != owner || state.phase == AccessPhase.INITIAL ||
                        state.phase != AccessPhase.READY && state.busy) return
                    val choice = if (args.containsKey("choice")) {
                        if (state.phase != AccessPhase.READY) return
                        app.offline.takeForEntry(args.getString("choice"), owner) ?: return
                    } else null
                    if (!onlineRequested) saveCheckpoint()
                    app.offline.show(LocalView(LocalPhase.ENTERING))
                    try { modeStore.offline(owner) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) {
                        showOnlineMessage("No pudimos guardar el modo sin conexión. Revisa el almacenamiento.")
                        app.offline.show(LocalView(LocalPhase.STANDARD))
                        return
                    }
                    restoreDownloads(owner, choice?.entry)
                    // Only an explicit user selection can start audio. Mode restoration stays paused.
                    if (choice != null) local?.play(choice)
                    facade.refresh()
                }
                REQUEST_ONLINE -> {
                    app.offline.show(app.offline.state.value.copy(phase = LocalPhase.RETURNING, message = null, entry = null))
                    app.online.requestReturn()
                }
                CANCEL_RETURN -> {
                    val view = app.offline.state.value
                    app.offline.show(view.copy(phase = LocalPhase.COMMITTING))
                    check(app.online.park()?.ownerKey() == local?.owner)
                    app.offline.show(view.copy(phase = LocalPhase.LOCAL))
                }
                CHANGE_PROFILE, FINISH_RETURN -> {
                    val current = local ?: return
                    val access = app.online.authenticatedAccess.value
                    val changingProfile = action == CHANGE_PROFILE
                    if (changingProfile) {
                        // Only the confirmation dialog after a failed/expired validation can leave this profile.
                        val login = app.online.state.value
                        val account = login.account ?: return
                        if (login.busy || access != null || current.owner != ownerKey(login.server, account.id)) return
                    } else if (access == null || access.ownerKey() != current.owner ||
                        access.session.expiresAt <= System.currentTimeMillis()) {
                        app.online.park()
                        app.offline.show(app.offline.state.value.copy(phase = LocalPhase.LOCAL,
                            message = "No pudimos validar la cuenta de estas descargas."))
                        return
                    }
                    val view = app.offline.state.value
                    app.offline.show(view.copy(phase = LocalPhase.COMMITTING))
                    try { modeStore.save(true) }
                    catch (e: CancellationException) { throw e }
                    catch (_: Exception) {
                        app.online.park()
                        app.offline.show(view.copy(phase = LocalPhase.LOCAL, message = "No se pudo guardar el cambio de modo."))
                        return
                    }
                    check(app.online.authenticatedAccess.value === access)
                    current.close()
                    local = null
                    app.ledger.refresh(current.owner)
                    onlineRequested = true
                    if (changingProfile) {
                        app.onlinePlayback.mutable.value = OnlinePlaybackState(active = true)
                        app.online.logout(forgetAccount = true)
                    }
                    app.offline.show(LocalView(LocalPhase.STANDARD))
                    if (!changingProfile) connectOnline(checkNotNull(access))
                    facade.refresh()
                }
                RESET_MODE -> {
                    modeStore.save(true)
                    app.onlinePlayback.mutable.value = OnlinePlaybackState(active = true, connecting = true)
                    onlineRequested = true
                    app.online.restartLogin()
                    app.offline.show(LocalView(LocalPhase.STANDARD))
                    facade.refresh()
                }
            }
        } finally { changingMode = false }
    }

    private suspend fun restoreDownloads(owner: String, entry: SavedGroup? = null) {
        app.stopReports()
        app.downloads.pause()
        connecting?.cancelAndJoin()
        selectionRequest?.cancelAndJoin()
        val old = coordinator
        coordinator = null
        // detach() only releases a live lease held by this device. A lost ACK cannot stall local playback.
        try { withTimeoutOrNull(1500) { old?.detach() } }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { Log.w(TAG, "detach_unconfirmed") }
        finally { old?.close() }
        metrics = null
        installedAccess = null
        player.pause()
        player.clearMediaItems()
        onlineRequested = false
        app.onlinePlayback.mutable.value = OnlinePlaybackState()
        check(app.online.park()?.ownerKey() == owner)
        app.downloads.quiesce()
        val offline = OfflinePlayer(owner, player, mediaSource.originals, app.downloads.shelf, app.ledger, app.offline) {
            resources.openRawResource(R.raw.hirmos_cover).use { it.readBytes() }
        }
        local = offline
        offline.open(entry)
    }

    private fun unavailable() {
        onlineRequested = false
        app.stopReports()
        local?.close()
        local = null
        player.pause()
        player.clearMediaItems()
        app.offline.show(LocalView(LocalPhase.UNAVAILABLE,
            message = "No pudimos abrir los datos locales. Las descargas se conservan."))
        facade.refresh()
    }

    /** The most recent tap supersedes pending metadata work. Progress reports must not eat a selection. */
    private fun prepareSelection(action: String, args: Bundle) {
        val access = app.online.authenticatedAccess.value ?: error("No authenticated access")
        val target = coordinator
        selectionRequest?.cancel()
        if (target?.connected != true || !onlineRequested || installedAccess?.cookie != access.cookie ||
            installedAccess?.server != access.server) {
            showOnlineMessage("Reconecta el reproductor antes de elegir una canción.")
            return
        }
        val choice = if (action == SELECT_QUEUE_ITEM) args.queueChoice() else null
        val song = if (action == SELECT_LIST) args.songChoice() else null
        val single = if (action == SELECT_TRACK) requireNotNull(args.getString("trackId")) else null
        selectionRequest = serviceScope.launch {
            try {
                val album = if (action != SELECT_ALBUM) null else {
                    val id = requireNotNull(args.getString("albumId")).also { require(it.length in 1..2048) }
                    HirmosHttp(BuildConfig.ALLOW_LAB_HTTP, app::hasNetwork).album(access, id)
                }
                withTimeout(12_000) { while (app.onlinePlayback.state.value.busy) delay(20) }
                ensureActive()
                if (app.online.authenticatedAccess.value !== access || !onlineRequested || coordinator !== target) return@launch
                when {
                    !target.connected -> showOnlineMessage("Vuelve a conectar antes de elegir una canción.")
                    choice != null -> target.selectQueueItem(choice)
                    single != null -> target.selectTrack(single)
                    song != null -> {
                        val selection = song.resolve(app.online.state.value.detail)
                        if (selection != null) target.selectContext(selection)
                        else showOnlineMessage("La lista cambió. Vuelve a elegir la canción.")
                    }
                    album != null -> {
                        // Refresh the album before using a row. Shuffle only after resolving its real membership.
                        val trackId = args.getString("trackId")
                        val start = album.startIndex(trackId, args.getInt("index", 0))
                        if (start == null) showOnlineMessage("El álbum cambió. Vuelve a elegir la canción.")
                        else {
                            val shuffled = trackId == null && args.getBoolean("shuffle")
                            target.selectContext(PlaybackSelection("album", album.id,
                                if (shuffled) album.tracks.shuffled() else album.tracks, if (shuffled) 0 else start))
                        }
                    }
                }
            } catch (_: TimeoutCancellationException) {
                showOnlineMessage("El reproductor sigue ocupado. Vuelve a elegir la canción.")
            } catch (e: CancellationException) { throw e }
            catch (e: OnlineFailure) { showOnlineMessage(e.userMessage) }
            catch (_: Exception) { showOnlineMessage("No pudimos preparar la reproducción. Intenta nuevamente.") }
        }
    }

    private fun saveCheckpoint() {
        if (!ready || destroyed || onlineRequested) return
        local?.let { it.checkpoint(); return }
        if (app.offline.state.value.phase != LocalPhase.STANDARD) return
        val id = player.currentMediaItem?.mediaId ?: return
        if (id !in LabCatalog.ids) return
        checkpoints.save(PlaybackCheckpoint(mediaId = id, positionMs = player.currentPosition,
            repeatMode = player.repeatMode))
    }

    // Android's privileged service dump only. No diagnostics endpoint, file, or session command.
    override fun dump(fd: FileDescriptor, writer: PrintWriter, args: Array<out String>?) {
        if (args?.contains("hirmos-metrics") == true) {
            val rows = metrics?.snapshot()
            if (rows == null) writer.println("hirmosPlayback=inactive") else rows.forEach(writer::println)
        } else super.dump(fd, writer, args)
    }

    // Sample at playback boundaries, never on a periodic wakeup or on the player thread.
    private fun sampleResources(trace: PlaybackMetrics) {
        serviceScope.launch(Dispatchers.Default) {
            try {
                val battery = getSystemService(BatteryManager::class.java)
                val power = getSystemService(PowerManager::class.java)
                trace.resources(Process.getElapsedCpuTime(), Debug.getPss(), TrafficStats.getUidRxBytes(Process.myUid()),
                    battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER),
                    battery.isCharging, power.isInteractive)
            } catch (_: RuntimeException) {
                // An unavailable device counter must not affect playback.
            }
        }
    }

    override fun onDestroy() {
        saveCheckpoint()
        destroyed = true
        local?.close(); local = null
        coordinator?.close(); serviceScope.cancel(); mediaSource.close()
        handler.removeCallbacksAndMessages(null)
        restored.cancel(false)
        session?.release()
        facade.release()
        preload.release()
        session = null
        Log.i(TAG, "service_destroyed")
        super.onDestroy()
    }

    private fun restoreLocal(checkpoint: PlaybackCheckpoint) {
        player.pause(); player.setWakeMode(C.WAKE_MODE_LOCAL)
        player.setMediaItems(LabCatalog.items(this), LabCatalog.ids.indexOf(checkpoint.mediaId), checkpoint.positionMs)
        player.repeatMode = checkpoint.repeatMode; player.prepare()
    }
    private fun connectOnline(access: AccessRecord) {
        connecting?.cancel(); selectionRequest?.cancel(); coordinator?.close(); coordinator = null
        metrics = null; player.pause(); player.clearMediaItems(); installedAccess = access
        player.setWakeMode(C.WAKE_MODE_NETWORK)
        player.repeatMode = Player.REPEAT_MODE_OFF
        app.reportOnline()
        app.onlinePlayback.mutable.value = OnlinePlaybackState(active = true, connecting = true)
        connecting = serviceScope.launch {
            try {
                val id = DeviceIdentity.load(this@PlaybackService, access)
                ensureActive()
                if (!onlineRequested || app.online.authenticatedAccess.value?.cookie != access.cookie) return@launch
                val clock = LeaseClock()
                val trace = PlaybackMetrics(SystemClock::elapsedRealtime)
                metrics = trace
                coordinator = OnlineCoordinator(id, clock, ExoOnlineAudio(player, access, BuildConfig.ALLOW_LAB_HTTP, preload, mediaSource, trace),
                    EndTransitionGuard(this@PlaybackService), app.onlinePlayback,
                    { ref -> HirmosHttp(BuildConfig.ALLOW_LAB_HTTP, app::hasNetwork).track(access, ref) },
                    { scope, snapshot, terminal -> PlaybackSocket(access, id, BuildConfig.ALLOW_LAB_HTTP, clock, scope, snapshot, terminal, metrics = trace) },
                    { facade.refresh() }, { selectionRequest?.cancel() }, metrics = trace)
                facade.refresh()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                app.onlinePlayback.mutable.value = OnlinePlaybackState(active = true,
                    message = "No pudimos conectar el reproductor online.")
            }
        }
    }
    private fun connectionUnavailable(message: String) {
        app.onlinePlayback.mutable.value = app.onlinePlayback.state.value.copy(active = onlineRequested,
            connected = false, busy = false, reporting = false, message = message)
    }
    private fun showOnlineMessage(message: String) { app.onlinePlayback.mutable.value = app.onlinePlayback.state.value.copy(message = message) }
    companion object {
        private const val TAG = "HirmosPlayback"
        const val CONNECT_ONLINE = "hirmos.online.connect"
        const val LOCAL_SAMPLES = "hirmos.online.samples"
        const val SELECT_ALBUM = "hirmos.online.album"
        const val SELECT_LIST = "hirmos.online.list"
        const val KEEP_QUEUE = "hirmos.online.keep-queue"
        const val SELECT_QUEUE_ITEM = "hirmos.online.queue-item"
        const val SELECT_TRACK = "hirmos.online.track"
        const val ONLINE_CONTROL = "hirmos.online.control"
        const val ONLINE_CLAIM = "hirmos.online.claim"
        const val ONLINE_REPEAT = "hirmos.online.repeat"
        const val CONFIRM_REPLACE = "hirmos.online.replace"
        internal const val OPEN_DOWNLOADS = "hirmos.local.enter"
        internal const val PLAY_DOWNLOADS = "hirmos.local.play"
        internal const val REQUEST_ONLINE = "hirmos.local.validate"
        internal const val CANCEL_RETURN = "hirmos.local.cancel-return"
        internal const val FINISH_RETURN = "hirmos.local.finish-return"
        internal const val CHANGE_PROFILE = "hirmos.local.change-profile"
        internal const val RESET_MODE = "hirmos.local.reset"
        private val LOCAL_COMMANDS = listOf(OPEN_DOWNLOADS, PLAY_DOWNLOADS, REQUEST_ONLINE, CANCEL_RETURN, FINISH_RETURN,
            CHANGE_PROFILE, RESET_MODE)
        val ONLINE_COMMANDS = listOf(CONNECT_ONLINE, LOCAL_SAMPLES, SELECT_ALBUM, SELECT_TRACK, SELECT_LIST,
            SELECT_QUEUE_ITEM, ONLINE_CONTROL, ONLINE_CLAIM, ONLINE_REPEAT, CONFIRM_REPLACE, KEEP_QUEUE) + LOCAL_COMMANDS
    }
}

package org.hirmos.android.online

import android.content.Context
import android.os.PowerManager
import android.os.Handler
import android.util.Log
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.*
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.preload.DefaultPreloadManager
import androidx.media3.exoplayer.source.preload.PreloadException
import androidx.media3.exoplayer.source.preload.PreloadManagerListener
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import okhttp3.Cookie
import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import org.hirmos.android.network.*
import org.hirmos.android.offline.OriginalResolver
import java.io.IOException
import java.io.InterruptedIOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap

@UnstableApi
class AuthenticatedMediaSource(context: Context, private val allowLabHttp: Boolean) {
    // Only the current and predicted requests are allowed. A delayed loader must never
    // inherit the cookie of a new account on the same server.
    private class Active(val access: AccessRecord, val stream: PlaybackMetrics.Stream, @Volatile var speculative: Boolean)
    private val requests = ConcurrentHashMap<String, Active>()
    internal fun authorize(url: String, access: AccessRecord, stream: PlaybackMetrics.Stream, speculative: Boolean = false) {
        requests[url] = Active(access, stream, speculative)
    }
    internal fun promote(item: MediaItem) {
        item.localConfiguration?.uri?.let { requests[it.toString()]?.speculative = false }
    }
    internal fun stream(item: MediaItem) = item.localConfiguration?.uri?.let { requests[it.toString()]?.stream }
    fun retire(item: MediaItem) { item.localConfiguration?.uri?.let { requests.remove(it.toString()) } }
    // Media3 drains long audio at playback speed. OkHttp's batched HTTP/2 window updates
    // can leave the proxy waiting longer than its send timeout. Only this client streams audio.
    private val client = OkHttpClient.Builder().protocols(listOf(Protocol.HTTP_1_1))
        .followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).connectTimeout(7, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(7, TimeUnit.SECONDS).callTimeout(0, TimeUnit.SECONDS)
        .eventListenerFactory { call ->
            val stream = requests[call.request().url.toString()]?.stream
            object : EventListener() {
                override fun callFailed(call: Call, ioe: IOException) {
                    stream?.failure(call.isCanceled(), ioe is InterruptedIOException)
                }
            }
        }
        .addInterceptor { chain ->
            val request = chain.request(); val url = request.url
            val active = requests[url.toString()] ?: throw IOException("No active Hirmos access")
            val credential = active.access
            val server = ServerAddress.parse(credential.server, allowLabHttp)
            if (url.scheme != server.url.scheme || url.host != server.url.host || url.port != server.url.port ||
                !url.encodedPath.startsWith("/api/music/tracks/") || !url.encodedPath.endsWith("/stream"))
                throw IOException("Unexpected audio origin")
            val cookie = credential.cookie?.let { Cookie.parse(server.url, it) } ?: throw IOException("No active Hirmos access")
            if (cookie.expiresAt <= System.currentTimeMillis()) throw IOException("Expired Hirmos access")
            val start = android.os.SystemClock.elapsedRealtime()
            try {
                // At the next preload the origin can already have closed an idle connection.
                // Keep a transfer open for its entire body, then release its socket.
                val authenticated = request.newBuilder().header("Cookie", "${cookie.name}=${cookie.value}")
                    .header("Connection", "close").build()
                chain.proceed(authenticated).also {
                    val elapsed = android.os.SystemClock.elapsedRealtime() - start
                    active.stream.headers(it.code, it.protocol == Protocol.HTTP_2, it.body.contentLength(), elapsed)
                    Log.d("HirmosOnline", "stream=${it.code} headersMs=$elapsed")
                }
            } catch (e: IOException) {
                Log.d("HirmosOnline", "stream=io elapsedMs=${android.os.SystemClock.elapsedRealtime() - start}")
                throw e
            }
        }.build()
    // A listener per loader keeps current and speculative reads separate, including after retirement.
    // Count only bytes delivered to Media3. Never log a DataSpec, URL, cookie or error message.
    private inner class Reads : TransferListener {
        private var stream: PlaybackMetrics.Stream? = null
        private var bytes = 0L
        override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
            stream = requests[dataSpec.uri.toString()]?.stream
            bytes = 0
        }
        override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
        override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
            if (bytes == 0L && bytesTransferred > 0) stream?.first(dataSpec.position)
            bytes += bytesTransferred
        }
        override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
            stream?.closed(dataSpec.position, bytes)
            stream = null
        }
    }
    private val http = OkHttpDataSource.Factory(client)
    internal val streams = DataSource.Factory {
        PreloadDataSource(http.createDataSource().apply { addTransferListener(Reads()) }) { uri ->
            requests[uri.toString()]?.speculative == true
        }
    }
    internal val originals = OriginalResolver()
    val factory = DefaultMediaSourceFactory(ResolvingDataSource.Factory(DefaultDataSource.Factory(context, streams), originals))
        .setLoadErrorHandlingPolicy(object : DefaultLoadErrorHandlingPolicy(2) {
            override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
                if (info.loadEventInfo.dataSpec.uri.scheme == OriginalResolver.SCHEME) return C.TIME_UNSET
                if (info.exception is PreloadDataSource.InvalidPreload) return C.TIME_UNSET
                val code = (info.exception as? HttpDataSource.InvalidResponseCodeException)?.responseCode
                if (code != null && !HirmosHttp.recoverable(code)) return C.TIME_UNSET
                val requested = (info.exception as? HttpDataSource.InvalidResponseCodeException)?.headerFields
                    ?.entries?.firstOrNull { it.key.equals("Retry-After", true) }?.value?.firstOrNull()
                    ?.let { HirmosHttp.retryAfter(it) } ?: 0
                // Longer waits go to the server's explicit retry state; don't stall a stream indefinitely.
                if (requested > 2000 || info.errorCount > 2) return C.TIME_UNSET
                val base = super.getRetryDelayMsFor(info)
                if (base == C.TIME_UNSET) return base
                return maxOf(requested, 250L * (1L shl (info.errorCount - 1).coerceIn(0, 3)) + kotlin.random.Random.nextLong(250))
            }
        })
    fun close() { requests.clear(); client.retireConnections() }
}

@UnstableApi
class ExoOnlineAudio(private val player: ExoPlayer, private val access: AccessRecord, private val allowLabHttp: Boolean,
    private val manager: DefaultPreloadManager, private val source: AuthenticatedMediaSource,
    private val metrics: PlaybackMetrics) : OnlineAudio {
    private val handler = Handler(player.applicationLooper)
    private var pending: MediaItem? = null
    private var current: MediaItem? = null
    private val timeout = Runnable { discard("timeout") }
    private val listener = object : PreloadManagerListener {
        override fun onCompleted(mediaItem: MediaItem) {
            if (pending != mediaItem) return
            handler.removeCallbacks(timeout)
            source.stream(mediaItem)?.ready()
            Log.d("HirmosOnline", "preload=ready")
        }
        override fun onError(exception: PreloadException) {
            if (pending == exception.mediaItem) discard("failed")
        }
    }
    init { manager.addListener(listener) }
    override val bufferedAheadMs get() = (player.bufferedPosition - position).coerceAtLeast(0L)
    override val bufferedToEnd get() = player.duration > 0 && player.bufferedPosition >= player.duration - 250
    override val position get() = player.currentPosition.coerceAtLeast(0)
    override val playing get() = player.isPlaying
    override val wantsPlayback get() = player.playWhenReady
    override val buffering get() = player.playbackState == Player.STATE_BUFFERING
    override val ended get() = player.playbackState == Player.STATE_ENDED
    override val suppressed get() = player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE
    private fun item(track: RemoteTrack, attempt: Int, speculative: Boolean = false): MediaItem {
        val url = ServerAddress.parse(access.server, allowLabHttp).path("api", "music", "tracks", track.id, "stream")
            .newBuilder().addQueryParameter("attempt", attempt.toString())
            .addQueryParameter("playbackRequest", UUID.randomUUID().toString()).build()
        val item = MediaItem.Builder().setMediaId(track.id).setUri(url.toString())
            .setMediaMetadata(MediaMetadata.Builder().setTitle(track.title).setArtist(track.artist)
                .setAlbumTitle(track.album).setIsPlayable(true).setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC).build()).build()
        source.authorize(url.toString(), access, metrics.stream(), speculative)
        return item
    }
    override fun preload(track: RemoteTrack) {
        cancelPreload()
        val next = item(track, 0, speculative = true)
        pending = next
        handler.postDelayed(timeout, 10_000)
        manager.add(next, 0)
        manager.invalidate()
        Log.d("HirmosOnline", "preload=start")
    }
    private fun discard(reason: String) {
        val item = pending ?: return
        pending = null
        handler.removeCallbacks(timeout)
        source.retire(item)
        manager.remove(item)
        Log.d("HirmosOnline", "preload=$reason")
    }
    override fun cancelPreload() = discard("cancelled")
    override fun load(track: RemoteTrack, attempt: Int, position: Long) {
        player.repeatMode = Player.REPEAT_MODE_OFF
        val next = pending?.takeIf { it.mediaId == track.id && attempt == 0 && position == 0L }
        val prepared = next?.let { manager.getMediaSource(it) }
        metrics.loading(prepared != null)
        if (prepared != null) {
            handler.removeCallbacks(timeout)
            current = next
            pending = null
            source.promote(next)
            player.setMediaSource(prepared, position)
            Log.d("HirmosOnline", "preload=reused")
        } else {
            cancelPreload()
            val fresh = item(track, attempt)
            current = fresh
            player.setMediaItem(fresh, position)
        }
        current?.let { source.stream(it)?.selected(prepared != null) }
        player.prepare()
    }
    override fun acceptsFailure(source: String?): Boolean {
        val selected = current?.localConfiguration?.uri ?: return false
        // Each load has a distinct playbackRequest, even consecutive copies of the same song.
        return player.currentMediaItem?.localConfiguration?.uri == selected &&
            (source == null || selected.toString() == source)
    }
    override fun play() = player.play()
    override fun pause() = player.pause()
    override fun clear() {
        val previous = current
        current = null
        player.pause()
        player.clearMediaItems()
        previous?.let { source.retire(it); manager.remove(it) }
    }
    override fun close() {
        manager.removeListener(listener)
        super.close()
    }
}

class EndTransitionGuard(context: Context) : TransitionGuard {
    private val lock = (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Hirmos:online-transition").apply { setReferenceCounted(false) }
    override fun acquire(timeoutMs: Long) { release(); if (timeoutMs > 0) lock.acquire(timeoutMs.coerceAtMost(12_000)) }
    override fun release() { if (lock.isHeld) lock.release() }
}

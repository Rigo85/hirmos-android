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
import okhttp3.OkHttpClient
import org.hirmos.android.network.*
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.ConcurrentHashMap

@UnstableApi
class AuthenticatedMediaSource(context: Context, private val allowLabHttp: Boolean) {
    // Only the current and predicted requests are allowed. A delayed loader must never
    // inherit the cookie of a new account on the same server.
    private val requests = ConcurrentHashMap<String, AccessRecord>()
    fun authorize(url: String, access: AccessRecord) { requests[url] = access }
    fun retire(item: MediaItem) { item.localConfiguration?.uri?.let { requests.remove(it.toString()) } }
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).connectTimeout(7, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(7, TimeUnit.SECONDS).callTimeout(0, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val request = chain.request(); val url = request.url
            val credential = requests[url.toString()] ?: throw IOException("No active Hirmos access")
            val server = ServerAddress.parse(credential.server, allowLabHttp)
            if (url.scheme != server.url.scheme || url.host != server.url.host || url.port != server.url.port ||
                !url.encodedPath.startsWith("/api/music/tracks/") || !url.encodedPath.endsWith("/stream"))
                throw IOException("Unexpected audio origin")
            val cookie = credential.cookie?.let { Cookie.parse(server.url, it) } ?: throw IOException("No active Hirmos access")
            if (cookie.expiresAt <= System.currentTimeMillis()) throw IOException("Expired Hirmos access")
            val start = android.os.SystemClock.elapsedRealtime()
            try {
                chain.proceed(request.newBuilder().header("Cookie", "${cookie.name}=${cookie.value}").build()).also {
                    Log.d("HirmosOnline", "stream=${it.code} headersMs=${android.os.SystemClock.elapsedRealtime() - start}")
                }
            } catch (e: IOException) {
                Log.d("HirmosOnline", "stream=io elapsedMs=${android.os.SystemClock.elapsedRealtime() - start}")
                throw e
            }
        }.build()
    val factory = DefaultMediaSourceFactory(DefaultDataSource.Factory(context, OkHttpDataSource.Factory(client)))
        .setLoadErrorHandlingPolicy(object : DefaultLoadErrorHandlingPolicy(2) {
            override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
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
    fun close() { requests.clear(); client.dispatcher.cancelAll(); client.connectionPool.evictAll() }
}

@UnstableApi
class ExoOnlineAudio(private val player: ExoPlayer, private val access: AccessRecord, private val allowLabHttp: Boolean,
    private val manager: DefaultPreloadManager, private val source: AuthenticatedMediaSource) : OnlineAudio {
    private val handler = Handler(player.applicationLooper)
    private var pending: MediaItem? = null
    private var current: MediaItem? = null
    private val timeout = Runnable { discard("timeout") }
    private val listener = object : PreloadManagerListener {
        override fun onCompleted(mediaItem: MediaItem) {
            if (pending != mediaItem) return
            handler.removeCallbacks(timeout)
            Log.d("HirmosOnline", "preload=ready")
        }
        override fun onError(exception: PreloadException) {
            if (pending == exception.mediaItem) discard("failed")
        }
    }
    init { manager.addListener(listener) }
    override val duration get() = player.duration
    override val bufferedToEnd get() = duration > 0 && player.bufferedPosition >= duration - 250
    override val position get() = player.currentPosition.coerceAtLeast(0)
    override val playing get() = player.isPlaying
    override val wantsPlayback get() = player.playWhenReady
    override val buffering get() = player.playbackState == Player.STATE_BUFFERING
    override val ended get() = player.playbackState == Player.STATE_ENDED
    override val suppressed get() = player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE
    private fun item(track: RemoteTrack, attempt: Int): MediaItem {
        val url = ServerAddress.parse(access.server, allowLabHttp).path("api", "music", "tracks", track.id, "stream")
            .newBuilder().addQueryParameter("attempt", attempt.toString())
            .addQueryParameter("playbackRequest", UUID.randomUUID().toString()).build()
        val item = MediaItem.Builder().setMediaId(track.id).setUri(url.toString())
            .setMediaMetadata(MediaMetadata.Builder().setTitle(track.title).setArtist(track.artist)
                .setAlbumTitle(track.album).setIsPlayable(true).setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC).build()).build()
        source.authorize(url.toString(), access)
        return item
    }
    override fun preload(track: RemoteTrack) {
        cancelPreload()
        val next = item(track, 0)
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
        if (prepared != null) {
            handler.removeCallbacks(timeout)
            current = next
            pending = null
            player.setMediaSource(prepared, position)
            Log.d("HirmosOnline", "preload=reused")
        } else {
            cancelPreload()
            val fresh = item(track, attempt)
            current = fresh
            player.setMediaItem(fresh, position)
        }
        player.prepare()
    }
    override fun play() = player.play()
    override fun pause() = player.pause()
    override fun clear() {
        player.pause()
        player.clearMediaItems()
        current?.let { source.retire(it); manager.remove(it) }
        current = null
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

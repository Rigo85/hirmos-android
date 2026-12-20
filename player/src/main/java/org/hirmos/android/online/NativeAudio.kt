package org.hirmos.android.online

import android.content.Context
import android.os.PowerManager
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.*
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import okhttp3.Cookie
import okhttp3.OkHttpClient
import org.hirmos.android.network.*
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

@UnstableApi
class AuthenticatedMediaSource(context: Context, private val allowLabHttp: Boolean) {
    val access = AtomicReference<AccessRecord?>(null)
    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .retryOnConnectionFailure(false).connectTimeout(7, TimeUnit.SECONDS).readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(7, TimeUnit.SECONDS).callTimeout(0, TimeUnit.SECONDS)
        .addInterceptor { chain ->
            val credential = access.get() ?: throw IOException("No active Hirmos access")
            val server = ServerAddress.parse(credential.server, allowLabHttp)
            val request = chain.request(); val url = request.url
            if (url.scheme != server.url.scheme || url.host != server.url.host || url.port != server.url.port ||
                !url.encodedPath.startsWith("/api/music/tracks/") || !url.encodedPath.endsWith("/stream"))
                throw IOException("Unexpected audio origin")
            val cookie = credential.cookie?.let { Cookie.parse(server.url, it) } ?: throw IOException("No active Hirmos access")
            if (cookie.expiresAt <= System.currentTimeMillis()) throw IOException("Expired Hirmos access")
            chain.proceed(request.newBuilder().header("Cookie", "${cookie.name}=${cookie.value}").build())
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
    fun close() { access.set(null); client.dispatcher.cancelAll(); client.connectionPool.evictAll() }
}

@UnstableApi
class ExoOnlineAudio(private val player: ExoPlayer, private val access: AccessRecord, private val allowLabHttp: Boolean) : OnlineAudio {
    override val position get() = player.currentPosition.coerceAtLeast(0)
    override val playing get() = player.isPlaying
    override val wantsPlayback get() = player.playWhenReady
    override val buffering get() = player.playbackState == Player.STATE_BUFFERING
    override val ended get() = player.playbackState == Player.STATE_ENDED
    override val suppressed get() = player.playbackSuppressionReason != Player.PLAYBACK_SUPPRESSION_REASON_NONE
    override fun load(track: RemoteTrack, attempt: Int, position: Long) {
        val url = ServerAddress.parse(access.server, allowLabHttp).path("api", "music", "tracks", track.id, "stream")
            .newBuilder().addQueryParameter("attempt", attempt.toString())
            .addQueryParameter("playbackRequest", UUID.randomUUID().toString()).build()
        player.repeatMode = Player.REPEAT_MODE_OFF
        player.setMediaItem(MediaItem.Builder().setMediaId(track.id).setUri(url.toString())
            .setMediaMetadata(MediaMetadata.Builder().setTitle(track.title).setArtist(track.artist)
                .setAlbumTitle(track.album).setIsPlayable(true).setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC).build()).build(), position)
        player.prepare()
    }
    override fun play() = player.play()
    override fun pause() = player.pause()
    override fun clear() { player.pause(); player.clearMediaItems() }
}

class EndTransitionGuard(context: Context) : TransitionGuard {
    private val lock = (context.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Hirmos:online-transition").apply { setReferenceCounted(false) }
    override fun acquire(timeoutMs: Long) { release(); if (timeoutMs > 0) lock.acquire(timeoutMs.coerceAtMost(12_000)) }
    override fun release() { if (lock.isHeld) lock.release() }
}

package org.hirmos.android

import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.util.Log
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.DatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.NoOpCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.offline.DefaultDownloadIndex
import androidx.media3.exoplayer.offline.DefaultDownloaderFactory
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadManager
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.scheduler.Requirements
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import okhttp3.Cookie
import okhttp3.OkHttpClient
import org.hirmos.android.downloads.*
import org.hirmos.android.network.*
import org.hirmos.android.offline.Heard
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Deliberately interrupt just the client read. The real API and its range policy are unchanged. */
@UnstableApi
@RunWith(AndroidJUnit4::class)
class OriginalDownloadIntegrationTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private fun fixture(test: suspend (AccessRecord, RemoteAlbum) -> Unit) = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val server = args.getString("hirmosTestServer")
        assumeTrue("Needs the isolated Hirmos fixture", server != null)
        require(BuildConfig.ALLOW_LAB_HTTP)
        val origin = ServerAddress.parse(server!!, true)
        require(origin.url.host in setOf("10.0.2.2", "127.0.0.1"))
        val email = requireNotNull(args.getString("hirmosTestEmail"))
        require(email.endsWith("@example.test"))
        val http = HirmosHttp(true)
        val access = http.login(origin, email, requireNotNull(args.getString("hirmosTestPassword")), null)
        try {
            val album = http.album(access, http.albums(access, null).albums.first().id)
            test(access, album)
        } finally { http.logout(access) }
    }

    @Test fun offlineReceiptsAreIdempotentAndProtectBothReportAndExecutionIds() = fixture { access, album ->
        val http = HirmosHttp(true)
        val now = System.currentTimeMillis()
        val first = Heard(UUID.randomUUID().toString(), UUID.randomUUID().toString(),
            album.tracks[0].id, now - 15_000, now - 10_000, 5_000)
        val second = first.copy(id = UUID.randomUUID().toString(), at = now - 5_000)
        val batch = listOf(first, second)
        repeat(2) {
            val ack = http.offline(access, batch)
            assertEquals(batch.map { it.id }, ack.accepted)
            assertTrue(ack.rejected.isEmpty())
        }
        val changed = first.copy(heardMs = 1000)
        val wrongSong = second.copy(id = UUID.randomUUID().toString(), reference = album.tracks[1].id)
        val ack = http.offline(access, listOf(changed, wrongSong, second))
        assertEquals(listOf(second.id), ack.accepted)
        assertEquals(mapOf(changed.id to "ID_CONFLICT", wrongSong.id to "ID_CONFLICT"), ack.rejected)
    }

    @Test fun completeFilesSurviveARestartAndOnlyTheInterruptedOneDownloadsAgain() = fixture { access, album ->
        val dir = File(context.noBackupFilesDir, "test-" + UUID.randomUUID())
        val name = dir.name + ".db"
        val transport = OriginalTransport(true)
        val owner = access.ownerKey()
        val pair = album.tracks.take(2)
        assertEquals(2, pair.size)
        val requested = mutableListOf<String>()
        var interrupted = false
        val reader = OriginalReader { auth, ref, part, progress ->
            requested.add(ref)
            transport.receive(auth, ref, part) { size, total ->
                progress(size, total)
                if (ref == pair[1].id && !interrupted && size > 0 && size < requireNotNull(total)) {
                    interrupted = true
                    throw TransferFailure(Problem.NETWORK)
                }
            }
        }
        fun open() = androidx.room.Room.databaseBuilder(context, OriginalIndex::class.java, name).build()
        try {
            val db = open()
            val shelf = OriginalShelf(db, dir, reader)
            val plan = SavePlan.album(album.copy(songCount = 2, tracks = pair))
            try {
                shelf.keep(owner, plan)
                assertTrue(shelf.next(access, { true }) { _, _, _ -> })
                val failure = runCatching { shelf.next(access, { true }) { _, _, _ -> } }.exceptionOrNull()
                assertEquals(Problem.NETWORK, (failure as? TransferFailure)?.problem)
                assertEquals(1, shelf.inventory(owner).ready)
                assertFalse(dir.walk().any { it.extension == "part" })
            } finally { db.close() }
            val reopened = open()
            try {
                val restored = OriginalShelf(reopened, dir, reader)
                restored.recover(owner, verify = true)
                val before = restored.inventory(owner)
                assertEquals(1, before.ready)
                restored.resume(before.selections.single().info)
                assertTrue(restored.next(access, { true }) { _, _, _ -> })
                assertFalse(restored.next(access, { true }) { _, _, _ -> })
                assertEquals(listOf(pair[0].id, pair[1].id, pair[1].id), requested)
                val after = restored.inventory(owner)
                assertEquals(2, after.ready)
                assertEquals(before.songs[pair.first().id], after.songs[pair.first().id])
                assertTrue(after.songs.values.all { it.bytes > 131072 })
                Log.i("HirmosOriginalTest", "original requests=1+2 ready=2 bytes=" + after.bytes)
            } finally { reopened.close() }
        } finally { context.deleteDatabase(name); dir.deleteRecursively() }
    }

    @Test fun media3ResumeNeedsRangesOnTheFullFileRoute() = fixture { access, album ->
        val server = ServerAddress.parse(access.server, true)
        val url = server.path("api", "music", "tracks", album.tracks.first().id, "download")
        val cookie = requireNotNull(Cookie.parse(server.url, requireNotNull(access.cookie)))
        val requests = CopyOnWriteArrayList<Pair<String?, Int>>()
        val http = OkHttpClient.Builder()
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(15, TimeUnit.SECONDS).addInterceptor { chain ->
                val request = chain.request()
                require(request.url == url)
                chain.proceed(request.newBuilder().header("Cookie", cookie.name + "=" + cookie.value).build())
                    .also { requests.add(request.header("Range") to it.code) }
            }.build()
        val root = File(context.cacheDir, "probe-" + UUID.randomUUID())
        check(root.mkdir())
        val db = SQLiteDatabase.openOrCreateDatabase(File(root, "probe.db"), null)
        val provider = object : DatabaseProvider {
            override fun getWritableDatabase() = db
            override fun getReadableDatabase() = db
        }
        val cacheRoot = File(root, "cache")
        val key = "original"
        val request = DownloadRequest.Builder(key, Uri.parse(url.toString())).setCustomCacheKey(key).build()
        fun attempt(cut: Boolean): Long {
            val cache = SimpleCache(cacheRoot, NoOpCacheEvictor(), provider)
            val index = DefaultDownloadIndex(provider)
            val upstream = DataSource.Factory {
                val source = OkHttpDataSource.Factory(http).createDataSource()
                if (!cut) source else object : DataSource by source {
                    var remaining = 131072
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        if (remaining == 0) throw IOException("Fixture interrupted")
                        return source.read(buffer, offset, minOf(remaining, length)).also { if (it > 0) remaining -= it }
                    }
                }
            }
            val finished = CountDownLatch(1)
            val factory = CacheDataSource.Factory().setCache(cache).setUpstreamDataSourceFactory(upstream)
            lateinit var manager: DownloadManager
            try {
                instrumentation.runOnMainSync {
                    manager = DownloadManager(context, index, DefaultDownloaderFactory(factory) { it.run() })
                    manager.setRequirements(Requirements(0))
                    manager.minRetryCount = 0
                    manager.addListener(object : DownloadManager.Listener {
                        override fun onDownloadChanged(manager: DownloadManager, download: Download, finalException: Exception?) {
                            if (download.isTerminalState) finished.countDown()
                        }
                    })
                    manager.addDownload(request)
                    manager.resumeDownloads()
                }
                assertTrue(finished.await(30, TimeUnit.SECONDS))
                assertEquals(Download.STATE_FAILED, index.getDownload(key)?.state)
                return cache.cacheSpace
            } finally {
                instrumentation.runOnMainSync { manager.release() }
                cache.release()
            }
        }
        try {
            val bytes = attempt(true)
            assertEquals(131072L, bytes)
            assertEquals(listOf(null to 200), requests.toList())
            assertEquals(bytes, attempt(false))
            Log.i("HirmosOriginalTest", "Media3 partial=$bytes responses=$requests")
            assertTrue(requests.size > 1)
            assertTrue(requests.drop(1).all { it.first?.startsWith("bytes=$bytes-") == true && it.second == 400 })
        } finally {
            db.close()
            root.deleteRecursively()
            http.connectionPool.evictAll()
        }
    }
}

package org.hirmos.android

import android.content.Intent
import androidx.media3.common.util.UnstableApi
import kotlinx.coroutines.runBlocking
import org.hirmos.android.data.KeystoreAccessStore
import org.hirmos.android.data.PlaybackModeStore
import org.hirmos.android.downloads.*
import org.hirmos.android.network.*
import org.hirmos.android.offline.Checkpoint
import org.hirmos.android.offline.LocalOrder
import org.hirmos.android.playback.PlaybackService
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** Only the instrumentation APK has the sounds. Exercise the real offline service on an isolated target. */
@UnstableApi
internal object TestAlbum {
    private val app get() = DeviceTest.context.applicationContext as HirmosApplication
    private val account = Account("7e9fd5cb-dc18-4c54-b3ce-d1b4c026cf7d", "player@example.test", "Test", "user")
    private val profile = AccessRecord("https://audio.example.test", SessionInfo(account, 1), null)
    private val owner = profile.ownerKey()
    private fun tracks(count: Int) = ('a'..'z').take(count).map { "signal-$it" }.map {
        RemoteTrack(it, it, "Test", 18_000, "Signals", "signals")
    }

    fun copyWave(second: Boolean, target: File): Received {
        val name = if (second) "signal_b" else "signal_a"
        val bytes = DeviceTest.instrumentation.context.assets.open("raw/$name.wav").use { it.readBytes() }
        target.writeBytes(bytes)
        return Received(target.length(), MessageDigest.getInstance("SHA-256").digest(bytes).hexDigest(), "audio/wav")
    }

    fun seed(single: Boolean = false) = runBlocking {
        val tracks = tracks(if (single) 14 else 2)
        val access = KeystoreAccessStore(app)
        val mode = PlaybackModeStore(app)
        val current = access.read()
        check(current == null || current.ownerKey() == owner && current.cookie == null) {
            "Use a disposable instrumentation target without an account"
        }
        check(mode.read().owner.let { it == null || it == owner })
        val index = OriginalIndex.open(app)
        try {
            val shelf = OriginalShelf(index, File(app.noBackupFilesDir, "originals"), OriginalReader { _, ref, file, _ ->
                copyWave(ref == tracks[1].id, file)
            })
            shelf.keep(owner, SavePlan.album(RemoteAlbum("signals", "Signals", "Test", tracks.size, null, tracks)))
            repeat(tracks.size) { shelf.next(profile, { true }) { _, _, _ -> } }
            check(shelf.inventory(owner).songs.values.count { it.ready } == tracks.size)
        } finally { index.close() }
        access.write(profile)
        val ids = if (single) listOf(tracks[1].id) else tracks.map { it.id }
        val point = Checkpoint(owner, ids.first(), if (single) 7000 else 0,
            if (single) androidx.media3.common.Player.REPEAT_MODE_ONE else 0, UUID.randomUUID().toString(), null)
        app.ledger.save(point, emptyList(), LocalOrder(ids))
        check(checkpoint() == point)
        mode.offline(owner)
    }

    suspend fun saved() = app.ledger.restore(owner)

    suspend fun checkpoint(): Checkpoint? {
        // Read what survived on disk, never an uncommitted fallback in ListeningStore.
        app.ledger.refresh(owner)
        return app.ledger.db.rows().cursor(owner)
    }

    fun finish() = runBlocking {
        val access = KeystoreAccessStore(app)
        if (access.read()?.ownerKey() == owner) {
            app.stopService(Intent(app, PlaybackService::class.java))
            DeviceTest.instrumentation.waitForIdleSync()
            val shelf = app.downloads.shelf
            shelf.inventory(owner).byKey["album:signals"]?.info?.let(shelf::remove)
            check(shelf.inventory(owner).songs.isEmpty())
            access.write(null)
            PlaybackModeStore(app).saveOnline()
        }
    }
}

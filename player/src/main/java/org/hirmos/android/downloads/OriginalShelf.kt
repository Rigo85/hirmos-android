package org.hirmos.android.downloads

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.hirmos.android.network.AccessRecord
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

internal class MalformedAsset : IOException("Invalid saved attachment")

/** All calls run on IO. Short journal operations serialize with publication, not with the network. */
internal class OriginalShelf(
    private val db: OriginalIndex,
    private val root: File,
    private val reader: OriginalReader,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private val rows get() = db.rows()
    private val writer = Mutex()
    internal val assets = SavedAssets(this)

    /** Read and publish only for the same surviving original. No network or decoding under the shelf lock. */
    private fun owns(row: Original) = row.ready && rows.get(row.owner, row.ref)?.let {
        it.ready && row.fileId == it.fileId && it.digest == row.digest && matches(it)
    } == true

    @Synchronized internal fun asset(row: Original, part: DownloadAsset): ByteArray? {
        if (!owns(row)) return null
        val source = file(row, part.suffix)
        if (!source.exists()) return null
        val size = source.length()
        if (size !in 1L..part.limit) throw MalformedAsset()
        return ByteArray(size.toInt()).also { bytes ->
            source.inputStream().use { java.io.DataInputStream(it).readFully(bytes) }
        }
    }

    @Synchronized internal fun saveAsset(row: Original, part: DownloadAsset, bytes: ByteArray, valid: () -> Boolean): Boolean {
        require(bytes.size.toLong() in 1L..part.limit)
        if (!valid() || !owns(row)) return false
        val partFile = file(row, part.suffix + ".part")
        try {
            partFile.outputStream().use { stream -> stream.write(bytes); stream.fd.sync() }
            if (!valid()) return false
            if (!partFile.renameTo(file(row, part.suffix))) throw IOException("Cannot publish attachment")
            return true
        } finally {
            if (partFile.exists()) partFile.delete()
        }
    }

    private val ownerPattern = Regex("[a-f0-9]{64}")
    private fun file(row: Original, suffix: String = ".audio"): File {
        require(ownerPattern.matches(row.owner) && UUID.fromString(row.fileId).toString() == row.fileId)
        return File(File(root, row.owner), row.fileId + suffix)
    }
    private fun File.discard() {
        if (exists() && !delete()) throw TransferFailure(Problem.STORAGE)
    }
    private fun matches(row: Original, full: Boolean = false): Boolean {
        val target = file(row)
        if (!target.isFile || row.bytes <= 0 || target.length() != row.bytes || row.digest == null) return false
        if (!full) return true
        val digest = MessageDigest.getInstance("SHA-256")
        target.inputStream().use { input ->
            val buffer = ByteArray(65536)
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().hexDigest() == row.digest
    }

    @Synchronized fun inventory(owner: String): Inventory {
        val byId = rows.all(owner).filter { it.state != FileState.REMOVING }.associateBy { it.ref }
        val members = rows.members(owner).groupBy { it.selection }
        val plans = rows.selections(owner).map { plan ->
            LocalSelection(plan, members[plan.key].orEmpty().map { byId.getValue(it.ref) })
        }
        return Inventory(owner, byId, plans)
    }

    @Synchronized fun availableForQueue(owner: String, expected: List<Original>): Boolean {
        val actual = rows.all(owner).associateBy { it.ref }
        return expected.all { row ->
            row.owner == owner && row.ready && actual[row.ref]?.let {
                it.ready && it.fileId == row.fileId && matches(it)
            } == true
        }
    }

    @Synchronized fun localFile(owner: String, ref: String): File? {
        val row = rows.get(owner, ref)?.takeIf { it.ready } ?: return null
        if (matches(row)) return file(row)
        rows.write(row.copy(state = FileState.FAILED, problem = Problem.MISSING))
        return null
    }

    /** Process restart never schedules work. A crash after rename can recover a validated original. */
    suspend fun recover(owner: String, verify: Boolean = false) = writer.withLock {
        withContext(Dispatchers.IO) { reconcile(owner, verify) }
    }

    @Synchronized private fun reconcile(owner: String, verify: Boolean) {
        rows.pause(owner)
        for (row in rows.all(owner)) {
            when (row.state) {
                FileState.REMOVING -> finishRemoval(row)
                FileState.PUBLISHING, FileState.READY -> {
                    if (matches(row, verify || !row.ready)) {
                        if (!row.ready) rows.write(row.copy(state = FileState.READY))
                    } else rows.write(row.copy(state = FileState.FAILED, problem = Problem.MISSING))
                }
                else -> Unit
            }
            file(row, ".part").discard()
            for (part in DownloadAsset.entries) file(row, part.suffix + ".part").delete()
        }
    }

    // An explicit metadata repair cannot change memberships or resurrect a removed selection.
    @Synchronized fun fillCredit(owner: String, selection: Selection, album: org.hirmos.android.network.RemoteAlbum): Boolean {
        if (selection.owner != owner || !selection.needsCredit || selection.albumId != album.id ||
            selection.subtitle != album.artist) return false
        val id = album.artistId?.takeIf(referencePattern::matches) ?: return false
        return rows.fillCredit(owner, selection.key, selection.requestId, selection.subtitle, id) == 1
    }

    /** Snapshot and all memberships are committed together. Never drop a previously kept song on refresh. */
    @Synchronized fun keep(owner: String, plan: SavePlan, guard: ((String?) -> Boolean)? = null) {
        db.runInTransaction {
            val request = if (guard != null) rows.selection(owner, plan.key)?.requestId else null
            if (guard != null) check(guard(request))
            val before = rows.membersOf(owner, plan.key)
            val refs = plan.songs.mapTo(hashSetOf()) { it.id }
            for (track in plan.songs) {
                val old = rows.get(owner, track.id)
                require(old?.state != FileState.REMOVING)
                val fresh = Original.from(owner, track)
                when {
                    old == null -> rows.write(fresh.copy(state = FileState.QUEUED))
                    old.ready && matches(old) -> rows.write(old.copy(title = track.title, artist = track.artist,
                        album = track.album, artistId = track.artistId, albumId = track.albumId,
                        durationMs = track.durationMs, cover = fresh.cover ?: old.cover))
                    old.state == FileState.PUBLISHING || old.state == FileState.FETCHING -> Unit
                    old.retryAt <= now() -> rows.write(old.copy(state = FileState.QUEUED, problem = null, retryAt = 0))
                }
            }
            rows.remove(owner, plan.key)
            rows.write(Selection(owner, plan.key, plan.title, plan.subtitle, albumArtistId = plan.albumArtistId))
            rows.insert(plan.songs.mapIndexed { i, song -> Member(owner, plan.key, song.id, i) })
            for (previous in before) {
                if (previous.ref in refs) continue
                val key = "track:" + previous.ref
                // Removing a song from a refreshed snapshot must preserve it even if a
                // shared album is later deleted. Keep an existing individual request intact.
                if (SavePlan.snapshot(plan.key)) {
                    if (rows.selection(owner, key) != null) continue
                } else if (rows.count(owner, previous.ref) > 0) continue
                val row = requireNotNull(rows.get(owner, previous.ref))
                rows.write(Selection(owner, key, row.title, row.artist))
                rows.insert(listOf(Member(owner, key, row.ref, 0)))
            }
            if (guard != null) check(guard(request))
        }
    }

    @Synchronized fun resume(plan: Selection) {
        db.runInTransaction {
            check(rows.selection(plan.owner, plan.key)?.requestId == plan.requestId)
            for (member in rows.membersOf(plan.owner, plan.key)) {
                val row = requireNotNull(rows.get(plan.owner, member.ref))
                if (row.state in setOf(FileState.PAUSED, FileState.FAILED) && row.retryAt <= now() ||
                    row.ready && !matches(row)) {
                    rows.write(row.copy(state = FileState.QUEUED, problem = null, retryAt = 0))
                }
            }
        }
    }

    @Synchronized fun pause(owner: String) = rows.pause(owner)

    @Synchronized fun remove(plan: Selection) {
        val current = inventory(plan.owner).removal(setOf(plan.key)) ?: throw SelectionChanged()
        if (current.selected[plan.key] != plan) throw SelectionChanged()
        remove(current)
    }

    @Synchronized fun remove(plan: RemovalPlan, allowed: () -> Boolean = { true }): Inventory {
        val owner = plan.owner
        val removed = mutableListOf<Original>()
        db.runInTransaction {
            val actual = inventory(owner).removal(plan.selected.keys)
            if (actual == null || actual != plan || actual.inProgress || !allowed()) throw SelectionChanged()
            if (actual.originals.values.any { it.ready && !matches(it) }) throw SelectionChanged()
            for (key in actual.selected.keys) rows.remove(owner, key)
            for (original in actual.released.values) {
                check(rows.count(owner, original.ref) == 0)
                val row = original.copy(state = FileState.REMOVING)
                rows.write(row)
                removed.add(row)
            }
            if (!allowed()) throw SelectionChanged()
        }
        // Failed unlinks leave recoverable REMOVING rows. Never report freed bytes for them.
        removed.forEach(::finishRemoval)
        return inventory(owner).also { after ->
            check(plan.complete(after) && removed.all { !file(it).exists() && rows.get(owner, it.ref) == null })
        }
    }

    private fun finishRemoval(row: Original) {
        for (part in DownloadAsset.entries) {
            file(row, part.suffix + ".part").discard()
            file(row, part.suffix).discard()
        }
        file(row, ".part").discard()
        file(row).discard()
        rows.forget(row.owner, row.ref)
    }

    @Synchronized private fun take(owner: String): Original? {
        val row = rows.next(owner) ?: return null
        return row.copy(state = FileState.FETCHING).also(rows::write)
    }

    private fun current(row: Original) = rows.get(row.owner, row.ref)?.let {
        it.fileId == row.fileId && it.state == FileState.FETCHING
    } == true

    @Synchronized private fun publish(row: Original, part: File, received: Received, allowed: () -> Boolean) {
        if (!allowed() || !current(row)) throw CancellationException("Stopped transfer")
        check(part.length() == received.bytes && received.bytes > 0)
        // Files and SQLite cannot commit atomically. Persist the expected size/digest before rename.
        val committing = row.copy(state = FileState.PUBLISHING, bytes = received.bytes,
            digest = received.sha256, mime = received.type)
        rows.write(committing)
        if (!part.renameTo(file(row))) {
            rows.write(row.copy(state = FileState.FAILED, problem = Problem.STORAGE))
            throw TransferFailure(Problem.STORAGE)
        }
        rows.write(committing.copy(state = FileState.READY))
    }

    /** One writer across all selections. No lock on the catalog, streaming client or playback queue. */
    suspend fun next(access: AccessRecord, allowed: () -> Boolean,
        progress: (Original, Long, Long?) -> Unit): Boolean = writer.withLock {
        withContext(Dispatchers.IO) {
            if (!allowed()) throw CancellationException("Access changed")
            val row = take(access.ownerKey()) ?: return@withContext false
            val part = file(row, ".part")
            var error: TransferFailure? = null
            try {
                val directory = requireNotNull(part.parentFile)
                if (!directory.isDirectory && !directory.mkdirs()) throw TransferFailure(Problem.STORAGE)
                part.discard()
                progress(row, 0, null)
                val receipt = reader.receive(access, row.ref, part) { size, total ->
                    if (!allowed()) throw CancellationException("Access changed")
                    progress(row, size, total)
                }
                val job = currentCoroutineContext().job
                publish(row, part, receipt) { job.isActive && allowed() }
                true
            } catch (e: TransferFailure) {
                error = e
                throw e
            } catch (_: IOException) {
                throw TransferFailure(Problem.STORAGE).also { error = it }
            } finally {
                synchronized(this@OriginalShelf) {
                    if (current(row)) {
                        rows.write(row.copy(state = if (error == null) FileState.PAUSED else FileState.FAILED,
                            problem = error?.problem, retryAt = error?.retryMs?.takeIf { it > 0 }?.plus(now()) ?: 0))
                    }
                    part.discard()
                }
            }
        }
    }
}

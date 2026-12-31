package org.hirmos.android.downloads

import android.content.Context
import androidx.room.*
import org.hirmos.android.network.AccessRecord
import org.hirmos.android.network.RemoteAlbum
import org.hirmos.android.network.RemoteTrack
import org.hirmos.android.network.validPlaylistId
import java.security.MessageDigest
import java.util.UUID

/** Only these identifiers determine ownership. No cookie, email, or request URL in the journal. */
internal fun ownerKey(server: String, account: String): String {
    require(server.isNotBlank() && account.isNotBlank())
    return MessageDigest.getInstance("SHA-256").digest((server + "\u0000" + account).toByteArray()).hexDigest()
}
internal fun AccessRecord.ownerKey() = ownerKey(server, session.account.id)

internal enum class FileState { PAUSED, QUEUED, FETCHING, PUBLISHING, READY, FAILED, REMOVING }

@Entity(tableName = "originals", primaryKeys = ["owner", "ref"])
internal data class Original(
    val owner: String, val ref: String, val title: String, val artist: String, val album: String,
    val artistId: String?, val albumId: String?, val durationMs: Long, val cover: String?,
    val fileId: String = UUID.randomUUID().toString(),
    val state: FileState = FileState.PAUSED, val bytes: Long = 0, val digest: String? = null,
    val mime: String? = null, val problem: Problem? = null, val retryAt: Long = 0,
) {
    val ready get() = state == FileState.READY
    companion object {
        fun from(owner: String, track: RemoteTrack) = Original(owner, track.id, track.title, track.artist,
            track.album, track.artistId, track.albumId, track.durationMs,
            track.cover?.path?.joinToString("/", prefix = "/"))
    }
}

@Entity(tableName = "selections", primaryKeys = ["owner", "key"])
internal data class Selection(val owner: String, val key: String, val title: String, val subtitle: String,
    val requestId: String = UUID.randomUUID().toString(), val albumArtistId: String? = null) {
    val albumId get() = key.takeIf { it.startsWith("album:") }?.removePrefix("album:")?.takeIf(referencePattern::matches)
    val needsCredit get() = albumId != null && albumArtistId == null && subtitle.isNotBlank()
}

@Entity(tableName = "members", primaryKeys = ["owner", "selection", "ref"],
    indices = [Index("owner", "ref")],
    foreignKeys = [ForeignKey(entity = Selection::class, parentColumns = ["owner","key"],
        childColumns = ["owner","selection"], onDelete = ForeignKey.CASCADE),
        ForeignKey(entity = Original::class, parentColumns = ["owner","ref"], childColumns = ["owner","ref"])])
internal data class Member(val owner: String, val selection: String, val ref: String, val position: Int)

internal data class SavePlan(val key: String, val title: String, val subtitle: String, val songs: List<RemoteTrack>,
    val albumArtistId: String? = null) {
    init {
        require(songs.size in 1..5000 && songs.all { referencePattern.matches(it.id) })
        require(songs.distinctBy { it.id }.size == songs.size)
    }
    companion object {
        const val FAVORITES = "favorites:favorites"
        fun playlist(id: String): String {
            require(validPlaylistId(id))
            return "playlist:$id"
        }
        fun personal(key: String) = key.startsWith("playlist:") && validPlaylistId(key.removePrefix("playlist:"))
        fun snapshot(key: String) = key == FAVORITES || personal(key)
        fun track(track: RemoteTrack) = SavePlan("track:" + track.id, track.title, track.artist, listOf(track))
        fun album(album: RemoteAlbum): SavePlan {
            require(album.songCount == album.tracks.size && album.tracks.all { it.albumId == album.id })
            return SavePlan("album:" + album.id, album.name, album.artist, album.tracks,
                album.artistId?.takeIf(referencePattern::matches))
        }
    }
}

internal data class LocalSelection(val info: Selection, val songs: List<Original>) {
    val completed get() = songs.count { it.ready }
}

internal data class Inventory(val owner: String, val songs: Map<String, Original>, val selections: List<LocalSelection>) {
    val ready = songs.values.count { it.ready }
    val bytes = songs.values.filter { it.ready }.sumOf { it.bytes }
    val byKey = selections.associateBy { it.info.key }
    val memberships = selections.flatMap { it.songs }.groupingBy { it.ref }.eachCount()
    val keptBy by lazy {
        selections.filter { it.info.owner == owner && !it.info.key.startsWith("track:") }
            .flatMap { group -> group.songs.map { it.ref to group.info.title } }
            .groupBy({ it.first }, { it.second })
    }
}

@Dao
internal interface OriginalDao {
    @Query("SELECT * FROM originals WHERE owner=:owner ORDER BY rowid")
    fun all(owner: String): List<Original>
    @Query("SELECT * FROM originals WHERE owner=:owner AND ref=:ref")
    fun get(owner: String, ref: String): Original?
    @Query("SELECT * FROM originals WHERE owner=:owner AND state='QUEUED' ORDER BY rowid LIMIT 1")
    fun next(owner: String): Original?
    @Upsert fun write(row: Original)
    @Query("DELETE FROM originals WHERE owner=:owner AND ref=:ref AND state='REMOVING'")
    fun forget(owner: String, ref: String)
    @Query("SELECT * FROM selections WHERE owner=:owner ORDER BY rowid DESC")
    fun selections(owner: String): List<Selection>
    @Query("SELECT * FROM selections WHERE owner=:owner AND `key`=:key")
    fun selection(owner: String, key: String): Selection?
    @Query("SELECT * FROM members WHERE owner=:owner ORDER BY selection, position")
    fun members(owner: String): List<Member>
    @Query("SELECT * FROM members WHERE owner=:owner AND selection=:key ORDER BY position")
    fun membersOf(owner: String, key: String): List<Member>
    @Query("SELECT count(*) FROM members WHERE owner=:owner AND ref=:ref")
    fun count(owner: String, ref: String): Int
    @Upsert fun write(row: Selection)
    @Query("""UPDATE selections SET albumArtistId = :artist
        WHERE owner = :owner AND `key` = :key AND requestId = :requestId
          AND subtitle = :credit AND albumArtistId IS NULL""")
    fun fillCredit(owner: String, key: String, requestId: String, credit: String, artist: String): Int
    @Insert fun insert(rows: List<Member>)
    @Query("DELETE FROM selections WHERE owner=:owner AND `key`=:key")
    fun remove(owner: String, key: String)
    @Query("UPDATE originals SET state='PAUSED' WHERE owner=:owner AND state IN ('QUEUED','FETCHING')")
    fun pause(owner: String)
}

@Database(entities = [Original::class, Selection::class, Member::class], version = 2, exportSchema = true,
    autoMigrations = [AutoMigration(from = 1, to = 2)])
internal abstract class OriginalIndex : RoomDatabase() {
    abstract fun rows(): OriginalDao
    companion object {
        fun open(context: Context): OriginalIndex =
            Room.databaseBuilder(context.applicationContext, OriginalIndex::class.java, "hirmos-originals.db").build()
    }
}

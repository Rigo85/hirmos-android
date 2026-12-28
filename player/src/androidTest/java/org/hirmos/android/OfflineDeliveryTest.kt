package org.hirmos.android

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.hirmos.android.downloads.ownerKey
import org.hirmos.android.network.*
import org.hirmos.android.offline.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class OfflineDeliveryTest {
    private val test = InstrumentationRegistry.getInstrumentation()
    private val account = Account(UUID.randomUUID().toString(), "listener@example.test", "Listener", "user")
    private val epoch = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
    private val session = AccessRecord("https://music.example.test", SessionInfo(account, epoch + 86_400_000), "unused")
    private val owner = session.ownerKey()
    private val execution = UUID.randomUUID().toString()
    private fun heard(i: Int = 1) = Heard(UUID.randomUUID().toString(), execution, "track-reference", epoch,
        epoch + i * 5000, 5000)
    private fun point(scope: String = owner) = Checkpoint(scope, "track-reference", 5000, 2, execution, epoch)
    private fun local(body: suspend ListeningStore.() -> Unit) = runBlocking {
        val database = Room.inMemoryDatabaseBuilder(test.targetContext, OfflineLedger::class.java).build()
        val store = ListeningStore(database)
        try { withTimeout(15_000) { store.body() } }
        finally { store.closeForTest(); database.close() }
    }

    @Test fun realHttpClientAndContractHeaderAndAck() = local {
        val fixture = JSONObject(test.context.assets.open("online-contract.json").bufferedReader().use { it.readText() })
        val record = heard().copy(id = "55555555-5555-4555-8555-555555555555", executionId = "66666666-6666-4666-8666-666666666666")
        val json = encodeReports(listOf(record))
        val expected = fixture.getJSONObject("offline").getJSONArray("reports").getJSONObject(0)
        val sent = json.getJSONArray("reports").getJSONObject(0)
        assertEquals(expected.length(), sent.length())
        expected.keys().forEach { assertEquals(expected.get(it).toString(), sent.get(it).toString()) }
        MockWebServer().use { server ->
            server.start()
            val access = AccessRecord(ServerAddress.parse(server.url("/").toString().replace("localhost", "127.0.0.1"), true).origin,
                SessionInfo(account, System.currentTimeMillis() + 60_000), "hirmos_session=test; Path=/; HttpOnly")
            server.enqueue(MockResponse.Builder().addHeader("Content-Type", "application/json")
                .body(fixture.getJSONObject("ack").toString()).build())
            val http = HirmosHttp(true)
            assertEquals(listOf(record.id), http.offline(access, listOf(record)).accepted)
            val request = server.takeRequest(1, TimeUnit.SECONDS)!!
            assertEquals("/api/activity/offline", request.url.encodedPath)
            assertEquals("POST", request.method)
            assertEquals(account.id, request.headers["x-hirmos-account-id"])
            assertNotNull(request.headers["Cookie"])
            assertFalse(json.has("userId"))
            for (code in listOf(400, 401, 403, 409, 503)) {
                server.enqueue(MockResponse.Builder().code(code).addHeader("Retry-After", "0").build())
                assertTrue(runCatching { http.offline(access, listOf(record)) }.exceptionOrNull() is OnlineFailure)
            }
            assertEquals(6, server.requestCount)
        }
    }

    @Test fun aMalformedOrPartialAckNeverDeletesAnyPart() = local {
        val one = heard()
        val two = heard(2)
        val batch = listOf(one, two)
        for (bad in listOf(
            JSONObject().put("accepted", org.json.JSONArray(listOf(one.id))).put("rejected", org.json.JSONArray()),
            JSONObject().put("accepted", org.json.JSONArray(listOf(one.id, one.id))).put("rejected", org.json.JSONArray()),
            JSONObject().put("accepted", org.json.JSONArray(listOf(one.id, heard().id))).put("rejected", org.json.JSONArray()),
            JSONObject().put("accepted", org.json.JSONArray(listOf(one.id))).put("rejected",
                org.json.JSONArray().put(JSONObject().put("id", two.id).put("code", "UNRECOGNIZED")))
        )) assertTrue(runCatching { BatchAck.parse(bad, batch) }.isFailure)
        save(point(), batch)
        ListenDelivery(this, { _, _ -> throw OnlineFailure(OnlineFailure.Kind.RESPONSE) }, { epoch + 15000 }).deliver(session) { true }
        assertEquals(batch, db.rows().batch(owner, epoch + 15000).map { it.report() })
        assertNotNull(status.value?.warning)
    }

    @Test fun cancelledOrLateReplyCannotAcknowledgeAnotherModeAndKeepsTheSameIds() = local {
        val original = heard()
        save(point(), listOf(original), LocalOrder(listOf("other","track-reference")))
        var authorized = true
        val sent = mutableListOf<Heard>()
        val sender = ListenDelivery(this, { _, batch ->
            sent += batch
            authorized = false
            BatchAck(batch.map { it.id }, emptyMap())
        }, { epoch + 10000 })
        sender.deliver(session) { authorized }
        assertEquals(1, db.rows().pending(owner))
        val other = AccessRecord("https://elsewhere.example.test", session.session, session.cookie)
        sender.deliver(other) { true }
        assertEquals(1, sent.size)
        assertTrue(restore(other.ownerKey()).order.ids.isEmpty())
        assertEquals(SavedQueue(LocalOrder(listOf("other","track-reference")), point()), restore(owner))
        ListenDelivery(this, { _, batch ->
            sent += batch
            BatchAck(batch.map { it.id }, emptyMap())
        }, { epoch + 10000 }).deliver(session) { true }
        assertEquals(listOf(original, original), sent)
        assertEquals(0, db.rows().pending(owner))
    }

    @Test fun networkRetryBudgetAndRateLimitAlsoApplyToNewReports() = local {
        var clock = epoch + 60_000
        val sent = mutableListOf<Long>()
        val first = heard()
        save(point(), listOf(first))
        ListenDelivery(this, { _, _ ->
            sent += clock
            throw OnlineFailure(OnlineFailure.Kind.RATE_LIMIT, 120000)
        }, { clock }, { clock += it }).deliver(session) { true }
        assertEquals(3, sent.size)
        assertEquals(listOf(120000L,120000L), sent.zipWithNext { a, b -> b - a })
        val later = heard(2)
        save(point(), listOf(later))
        val again = mutableListOf<Heard>()
        ListenDelivery(this, { _, batch ->
            assertTrue(clock >= sent.last() + 120000)
            again += batch
            BatchAck(batch.map { it.id }, emptyMap())
        }, { clock }, { clock += it }).deliver(session) { true }
        assertEquals(listOf(first, later), again)
        assertEquals(0, db.rows().pending(owner))
    }

    @Test fun batchesOfFiftyHeldRejectionsAndDelayedUnknownTracksStaySeparate() = local {
        val all = (1..53).map { heard(it) }
        save(point(), all)
        var clock = epoch + 500000
        val sizes = mutableListOf<Int>()
        ListenDelivery(this, { _, records ->
            sizes += records.size
            val unknown = all[0].id
            val rejected = records.filter { it.id == unknown || it.id == all[1].id }.associate {
                it.id to if (it.id == unknown) "UNKNOWN_TRACK" else "ID_CONFLICT"
            }
            BatchAck(records.map { it.id }.filterNot { it in rejected }, rejected)
        }, { clock }, { clock += it }).deliver(session) { true }
        assertEquals(listOf(50,3,1), sizes)
        assertEquals(1, db.rows().pending(owner))
        assertEquals(1, db.rows().held(owner))
        assertTrue(db.rows().batch(owner, clock).isEmpty())
        assertEquals(all.first(), db.rows().batch(owner, clock + 3600000).single().report())
    }

    @Test fun v1DatabaseKeepsItsOrderPositionAndUnsentListensWhenUpgraded() = runBlocking {
        val context = test.targetContext
        val filename = "offline-test-" + UUID.randomUUID() + ".db"
        val original = heard()
        try {
            // Frozen OfflineLedger v1 schema. No migration helper and no destructive fallback.
            context.openOrCreateDatabase(filename, 0, null).use { db ->
                db.execSQL("CREATE TABLE IF NOT EXISTS `queue_entries` (`owner` TEXT NOT NULL, `position` INTEGER NOT NULL, `reference` TEXT NOT NULL, PRIMARY KEY(`owner`, `position`))")
                db.execSQL("CREATE TABLE IF NOT EXISTS `checkpoints` (`owner` TEXT NOT NULL, `current` TEXT NOT NULL, `positionMs` INTEGER NOT NULL, `repeatMode` INTEGER NOT NULL, `executionId` TEXT NOT NULL, `startedAt` INTEGER, PRIMARY KEY(`owner`))")
                db.execSQL("CREATE TABLE IF NOT EXISTS `listens` (`owner` TEXT NOT NULL, `id` TEXT NOT NULL, `executionId` TEXT NOT NULL, `reference` TEXT NOT NULL, `startedAt` INTEGER NOT NULL, `at` INTEGER NOT NULL, `heardMs` INTEGER NOT NULL, `retryAt` INTEGER NOT NULL, `held` TEXT, PRIMARY KEY(`owner`, `id`))")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_listens_owner_held_retryAt` ON `listens` (`owner`, `held`, `retryAt`)")
                db.execSQL("CREATE TABLE IF NOT EXISTS `delivery_limits` (`owner` TEXT NOT NULL, `until` INTEGER NOT NULL, PRIMARY KEY(`owner`))")
                db.execSQL("INSERT INTO queue_entries VALUES (?,0,'first'), (?,1,'track-reference')", arrayOf(owner, owner))
                db.execSQL("INSERT INTO checkpoints VALUES (?, 'track-reference',5000,2,?,?)", arrayOf<Any>(owner, execution, epoch))
                db.execSQL("INSERT INTO listens VALUES (?,?,?,'track-reference',?,?,5000,0,NULL)",
                    arrayOf<Any>(owner, original.id, execution, epoch, original.at))
                db.version = 1
            }
            val store = ListeningStore(Room.databaseBuilder(context, OfflineLedger::class.java, filename).build())
            try {
                assertEquals(SavedQueue(LocalOrder(listOf("first", "track-reference")), point()), store.restore(owner))
                assertEquals(original, store.db.rows().batch(owner, Long.MAX_VALUE).single().report())
            } finally { store.closeForTest(); store.db.close() }
        } finally { context.deleteDatabase(filename) }
        Unit
    }

    @Test fun actualSqliteReopenRestoresQueueExecutionAndPendingReportsByOwner() = runBlocking {
        val context = test.targetContext
        val filename = "offline-test-" + UUID.randomUUID() + ".db"
        fun open() = ListeningStore(Room.databaseBuilder(context, OfflineLedger::class.java, filename).build())
        val original = heard()
        var store = open()
        try {
            val order = LocalOrder(listOf("first", "track-reference", "fourth", "third"),
                listOf("first", "track-reference", "third", "fourth"), shuffled = true)
            store.save(point().copy(shuffled = true), listOf(original), order)
            store.save(point().copy(positionMs = 5100, shuffled = true), emptyList())
            store.refresh(owner)
            store.closeForTest()
            store.db.close()
            store = open()
            assertEquals(point().copy(positionMs = 5100, shuffled = true), store.restore(owner).current)
            assertEquals(order, store.restore(owner).order)
            assertEquals(original, store.db.rows().batch(owner, epoch + 10000).single().report())
            val other = ownerKey(session.server, UUID.randomUUID().toString())
            assertNull(store.restore(other).current)
            assertEquals(0, store.db.rows().pending(other))
        } finally {
            store.closeForTest()
            store.db.close()
            context.deleteDatabase(filename)
        }
    }
}

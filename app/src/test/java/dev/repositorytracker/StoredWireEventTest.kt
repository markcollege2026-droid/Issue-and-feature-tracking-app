package dev.repositorytracker

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import android.content.Context
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class StoredWireEventTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val name = "stored-wire-event-test.db"
    @After fun cleanup() { context.deleteDatabase(name) }
    private fun open() = Room.databaseBuilder(context, TrackerDatabase::class.java, name).build()

    private fun event(id: String, operation: String, deleted: Boolean, parents: List<String> = emptyList(),
        logical: String = "logical-a", unknown: Boolean = false): WireEvent {
        val source = WireSource(10, 42, "category", "source-a")
        val payload = payloadJsonOf("category", categoryPayloadJson(CategoryPayload(
            source.sourceId, source.userId, source.repoId, "Timers", "Add:timers", ADD, 1, 2)))
        return WireEvent(id, source, logical, operation, parents, deleted, payload,
            SyncPackageV3Codec.payloadHash(payload), "device-a", 123, unknown)
    }

    @Test fun allEventStatesAndCompetingLogicalClaimsRoundTripAfterReopen() = runBlocking {
        context.deleteDatabase(name)
        val examples = listOf(
            event("create", "create", false),
            event("edit", "edit", false, listOf("create")),
            event("delete", "delete", true, listOf("edit")),
            event("restore", "restore", false, listOf("delete")),
            event("resolve-live", "resolve", false, listOf("restore", "delete")),
            event("resolve-deleted", "resolve", true, listOf("delete", "restore")),
            event("checkpoint-live", "checkpoint", false, unknown = true),
            event("checkpoint-deleted", "checkpoint", true, logical = "competing-logical", unknown = true)
        )
        var db = open()
        for (original in examples) {
            val stored = StoredWireEventCodec.store(original, original.operation == "checkpoint")
            db.syncEventDao().insertEvent(stored.row)
            stored.parents.forEach { db.syncEventDao().insertEventParent(it) }
        }
        db.close(); db = open()
        for (original in examples) {
            val dao = db.syncEventDao()
            val row = dao.event(original.eventId)!!
            val actual = StoredWireEventCodec.load(row, dao.parents(original.eventId))
            assertEquals(original, actual)
            assertEquals(SyncPackageV3Codec.canonicalPayload(original.payload), SyncPackageV3Codec.canonicalPayload(actual.payload))
            assertEquals(original.payloadHash, row.payloadDigest)
            assertEquals(original.parents, actual.parents)
        }
        db.close()
    }

    @Test fun mismatchedAndUnsupportedRowsFailClosed() {
        val original = event("one", "edit", false, listOf("p2", "p1"))
        val stored = StoredWireEventCodec.store(original)
        assertEquals(original, StoredWireEventCodec.load(stored.row, stored.parents.reversed()))
        fun rejects(row: SyncEventRow, parents: List<SyncEventParentRow> = stored.parents) {
            assertTrue(runCatching { StoredWireEventCodec.load(row, parents) }.isFailure)
        }
        rejects(stored.row.copy(payloadDigest = "0".repeat(64)))
        rejects(stored.row.copy(userId = 20))
        rejects(stored.row.copy(payloadJson = "{\"id\":\"old-unversioned\"}"))
        rejects(stored.row.copy(payloadJson = stored.row.payloadJson.replace("\"version\":1", "\"version\":2")))
        rejects(stored.row.copy(payloadJson = stored.row.payloadJson.replace("\"version\":1", "\"version\":1,\"version\":1")))
        rejects(stored.row, stored.parents.drop(1))
        rejects(stored.row, stored.parents.map { it.copy(repoId = 43) })
        assertTrue(runCatching { StoredWireEventCodec.store(original.copy(payloadHash = "0".repeat(64))) }.isFailure)
        assertTrue(runCatching { StoredWireEventCodec.store(original.copy(parents = listOf("p", "p"))) }.isFailure)
    }
}

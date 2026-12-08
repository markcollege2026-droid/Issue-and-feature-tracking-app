package dev.repositorytracker

import android.content.Context
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Exercises v7 storage mechanics only. This is not a production recorder or import test. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LegacyCheckpointStorageTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val names = mutableListOf<String>()
    private fun open(name: String): TrackerDatabase {
        if (name !in names) names += name
        return Room.databaseBuilder(context, TrackerDatabase::class.java, name).build()
    }
    @After fun cleanup() { names.forEach { context.deleteDatabase(it) } }
    private val source = WireSource(10, 42, "category", "cat")
    private val before = Category(id = "cat", userId = 10, repoId = 42, name = "Timers", nameKey = "Add:timers", sortOrder = 1, createdAt = 2)
    private val after = before.copy(name = "Timing", nameKey = "Add:timing")
    private fun event(id: String, device: String, category: Category, operation: String, parents: List<String>, deleted: Boolean = false): WireEvent {
        val payload = payloadJsonOf("category", categoryPayloadJson(category.toPayload()))
        return WireEvent(id, source, "logical-$device", operation, parents, deleted, payload,
            SyncPackageV3Codec.payloadHash(payload), device, 100, operation == "checkpoint")
    }
    private suspend fun insert(db: TrackerDatabase, event: WireEvent, legacy: Boolean) {
        val stored = StoredWireEventCodec.store(event, legacy)
        db.syncEventDao().insertEvent(stored.row)
        stored.parents.forEach { db.syncEventDao().insertEventParent(it) }
    }
    private fun count(db: TrackerDatabase, table: String): Int = db.openHelper.readableDatabase.query("SELECT COUNT(*) FROM `$table`").use {
        it.moveToFirst(); it.getInt(0)
    }
    private suspend fun recordFirstEdit(db: TrackerDatabase, device: String) {
        val checkpoint = event("checkpoint-$device", device, before, "checkpoint", emptyList())
        val child = event("edit-$device", device, after, "edit", listOf(checkpoint.eventId))
        val dao = db.syncEventDao()
        db.dao().saveCategory(after)
        dao.insertLogicalIdentity(SyncLogicalIdentityRow(10, 42, "category", child.logicalId, 100))
        dao.insertSourceIdentity(SyncSourceIdentityRow(10, 42, "category", "cat", child.logicalId))
        dao.insertProjection(SyncProjectionRow(10, 42, "category", child.logicalId, "cat"))
        insert(db, checkpoint, true)
        insert(db, child, false)
        dao.insertEventHead(SyncEventHeadRow(10, 42, "category", child.logicalId, child.eventId))
        dao.insertLegacyCheckpoint(SyncLegacyCheckpointRow(10, 42, "category", "cat", "live", device, checkpoint.eventId))
    }

    @Test fun checkpointAndChildSurviveReopenAndRemainDistinctOnTwoInstallations() = runBlocking {
        val aName = "legacy-checkpoint-a.db"; val bName = "legacy-checkpoint-b.db"
        context.deleteDatabase(aName); context.deleteDatabase(bName)
        var a = open(aName); var b = open(bName)
        a.dao().saveCategory(before); b.dao().saveCategory(before)
        a.withTransaction { recordFirstEdit(a, "device-a") }
        b.withTransaction { recordFirstEdit(b, "device-b") }
        a.close(); b.close(); a = open(aName); b = open(bName)
        val aId = a.syncEventDao().checkpoint(10, 42, "category", "cat", "live", "device-a")!!.eventId
        val bId = b.syncEventDao().checkpoint(10, 42, "category", "cat", "live", "device-b")!!.eventId
        val x = StoredWireEventCodec.load(a.syncEventDao().event(aId)!!, a.syncEventDao().parents(aId))
        val y = StoredWireEventCodec.load(b.syncEventDao().event(bId)!!, b.syncEventDao().parents(bId))
        assertNotEquals(x.eventId, y.eventId); assertEquals(x.payloadHash, y.payloadHash)
        assertTrue(x.ancestryUnknown && y.ancestryUnknown); assertTrue(x.parents.isEmpty() && y.parents.isEmpty())
        assertTrue(a.syncEventDao().event(aId)!!.legacyOrigin)
        val head = a.syncEventDao().heads(10, 42, "category", x.logicalId).single()
        val child = StoredWireEventCodec.load(a.syncEventDao().event(head.eventId)!!, a.syncEventDao().parents(head.eventId))
        assertEquals(listOf(aId), child.parents); assertEquals(after, a.syncDao().categoryById("cat"))
        assertNotEquals(x.payloadHash, child.payloadHash)
        a.close(); b.close()
    }

    @Test fun failedTransactionRollsBackWorkspaceCheckpointAndChild() = runBlocking {
        val name = "legacy-checkpoint-rollback.db"; context.deleteDatabase(name)
        val db = open(name); db.dao().saveCategory(before)
        val tables = listOf("sync_events", "sync_event_parents", "sync_logical_identities", "sync_source_identities", "sync_projections", "sync_event_heads", "sync_legacy_checkpoints")
        db.openHelper.writableDatabase.execSQL("CREATE TRIGGER fail_checkpoint BEFORE INSERT ON sync_legacy_checkpoints BEGIN SELECT RAISE(ABORT, 'injected'); END")
        assertTrue(runCatching { db.withTransaction { recordFirstEdit(db, "device-a") } }.isFailure)
        db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_checkpoint")
        assertEquals(before, db.syncDao().categoryById("cat"))
        tables.forEach { assertEquals("residue in $it", 0, count(db, it)) }
        assertTrue(runCatching { db.withTransaction { recordFirstEdit(db, "device-a"); error("injected after writes") } }.isFailure)
        assertEquals(before, db.syncDao().categoryById("cat"))
        tables.forEach { assertEquals("residue in $it", 0, count(db, it)) }
        db.close()
    }

    @Test fun deletedSnapshotAndCheckpointKeyAreImmutableUnderConflictingInsert() = runBlocking {
        val name = "legacy-checkpoint-deleted.db"; context.deleteDatabase(name)
        var db = open(name)
        val checkpoint = event("deleted-a", "device-a", before, "checkpoint", emptyList(), deleted = true)
        db.withTransaction {
            insert(db, checkpoint, true)
            db.syncEventDao().insertLegacyCheckpoint(SyncLegacyCheckpointRow(10, 42, "category", "cat", "deleted", "device-a", checkpoint.eventId))
        }
        assertTrue(runCatching {
            db.withTransaction {
                insert(db, event("deleted-other", "device-a", after, "checkpoint", emptyList(), deleted = true), true)
                db.syncEventDao().insertLegacyCheckpoint(SyncLegacyCheckpointRow(10, 42, "category", "cat", "deleted", "device-a", "deleted-other"))
            }
        }.isFailure)
        db.close(); db = open(name)
        val row = db.syncEventDao().checkpoint(10, 42, "category", "cat", "deleted", "device-a")!!
        assertEquals(checkpoint.eventId, row.eventId)
        assertEquals(checkpoint, StoredWireEventCodec.load(db.syncEventDao().event(row.eventId)!!, db.syncEventDao().parents(row.eventId)))
        assertEquals(1, count(db, "sync_events"))
        db.close()
    }
}

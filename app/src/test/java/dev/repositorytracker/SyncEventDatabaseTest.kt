package dev.repositorytracker

import android.content.Context
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Storage constraints only; causal and scope validation belong to a later service. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SyncEventDatabaseTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val names = mutableListOf<String>()
    private fun open(name: String, migration: Migration = MIGRATION_5_6): TrackerDatabase {
        if (name !in names) names += name
        return Room.databaseBuilder(context, TrackerDatabase::class.java, name)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, migration, MIGRATION_6_7, MIGRATION_7_8).build()
    }
    @After fun cleanup() { names.forEach { context.deleteDatabase(it) } }

    private val newTables = listOf("sync_events", "sync_event_parents", "sync_logical_identities", "sync_source_identities", "sync_event_heads",
        "sync_identity_decisions", "sync_identity_members", "sync_projections", "sync_identity_proposals", "sync_legacy_checkpoints", "sync_import_receipts", "sync_write_journal", "sync_record_alignment")
    private val oldTables = listOf("users", "repos", "categories", "features", "remote_issues", "heavy_bugs", "links",
        "sync_meta", "sync_tombstones", "sync_conflicts", "sync_imports", "sync_device", "sync_state")

    // Build all unchanged v5 tables using the current Room model, then remove only v6 tables.
    // This is a reconstructed v5-shaped fixture, not an archived historical database.
    private fun downgradeFixture(db: TrackerDatabase) {
        val sql = db.openHelper.writableDatabase
        sql.beginTransaction()
        try {
            newTables.forEach { sql.execSQL("DROP TABLE `$it`") }
            sql.version = 5
            sql.setTransactionSuccessful()
        } finally { sql.endTransaction() }
    }

    private fun snapshot(db: TrackerDatabase, tables: List<String> = oldTables): Map<String, List<String>> = tables.associateWith { table ->
        db.openHelper.readableDatabase.query("SELECT * FROM `$table`").use { cursor ->
            val rows = mutableListOf<String>()
            while (cursor.moveToNext()) rows += (0 until cursor.columnCount).joinToString("|") { i ->
                if (cursor.isNull(i)) "<null>" else cursor.getString(i)
            }
            rows.sorted()
        }
    }

    @Test fun populatedVersionFiveMigratesWithoutLosingAnyOldRows() = runBlocking {
        val name = "event-v5-populated.db"
        var db = open(name)
        val dao = db.dao(); val sync = db.syncDao()
        dao.saveUser(User(10, "one", null, 11)); dao.saveUser(User(20, "two", null, 12))
        dao.saveRepos(listOf(Repo(10, 42, "one", "repo", null, "private", null, "url", 0, 0),
            Repo(20, 42, "two", "repo", null, "private", null, "url", 0, 0),
            Repo(10, 43, "one", "other", null, "private", null, "url", 0, 0)))
        val cat = Category(id = "category-one", userId = 10, repoId = 42, name = "Timers", nameKey = "Add:timers")
        val cat2 = Category(id = "category-two", userId = 20, repoId = 42, name = "Timers", nameKey = "Add:timers")
        dao.saveCategory(cat); dao.saveCategory(cat2)
        val feature = Feature(id = "feature-one", userId = 10, repoId = 42, categoryId = cat.id, title = "keep", notes = "sentinel")
        dao.saveFeatures(listOf(feature))
        val bug = Bug(id = "bug-one", userId = 10, repoId = 42, title = "bug", notes = "keep")
        dao.saveBug(bug)
        dao.saveLinks(listOf(Link(id = "link-one", userId = 10, repoId = 42, sourceId = feature.id, target = bug.id, relationship = "test")))
        dao.saveIssues(listOf(RemoteIssue(10, 42, 123, 1, "issue", "description", "url", "open", "", "", null, 1, 2, false)))
        sync.saveMeta(SyncRecordMeta("feature", feature.id, 10, 42, 2, 1, "base", "hash", 3, "device", "previous", 1, "[]"))
        sync.saveTombstone(SyncTombstone("category", "deleted", 10, 42, 3, 1, "base", 4, "device", "deleted snapshot"))
        fun conflict(id: String, status: String) = SyncConflict(id, "key-$id", "feature", feature.id, 10, 42,
            "local", 2, 3, "device", false, "remote", 2, 4, "other", false,
            status, if (status == SyncConflict.RESOLVED) "kept_local" else null, 5, if (status == SyncConflict.RESOLVED) 6 else null)
        sync.saveConflict(conflict("open", SyncConflict.OPEN)); sync.saveConflict(conflict("resolved", SyncConflict.RESOLVED))
        sync.saveImport(SyncImport("old-package", "device", 10, 2, 4, "old summary without digest"))
        sync.saveDevice(SyncDeviceRow(1, "device", 1)); sync.saveState(SyncStateRow(lastImportAt = 4, lastImportPackageId = "old-package"))
        val before = snapshot(db)
        downgradeFixture(db); db.close()
        db = open(name)
        assertEquals(before, snapshot(db)) // Opening triggers the registered migration and Room schema validation.
        assertEquals(8, db.openHelper.readableDatabase.version)
        assertEquals("deleted snapshot", db.syncDao().tombstone("category", "deleted")!!.payloadJson)
        assertEquals(2, db.syncDao().conflictList(10).size)
        assertEquals("old summary without digest", db.syncDao().importById("old-package")!!.summary)
        assertNull(db.syncEventDao().receipt(10, "old-package"))
        assertEquals("keep", db.dao().feature(feature.id)!!.title)
        assertEquals(1, db.dao().categories(20).first().size)
        // Existing category primary IDs remain globally unique; multiple scoped source IDs are tested separately.
        assertTrue(runCatching { db.dao().saveFeatures(listOf(feature.copy(id = "invalid", categoryId = "missing"))) }.isFailure)
        assertTrue(runCatching {
            db.openHelper.writableDatabase.execSQL("INSERT INTO categories (id, userId, repoId, name, nameKey, type, sortOrder, createdAt) VALUES ('other', 10, 42, 'Timers', 'Add:timers', 'Add', 1, 1)")
        }.isFailure)
        db.close()
    }

    @Test fun emptyVersionFiveMigratesAndFailedMigrationRollsBack() {
        val name = "event-v5-empty.db"
        var db = open(name); downgradeFixture(db); db.close()
        val fail = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) { MIGRATION_5_6.migrate(db); error("injected failure") }
        }
        db = open(name, fail)
        assertTrue(runCatching { db.openHelper.writableDatabase }.isFailure)
        db.close()
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(5) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build()
        )
        val sql = helper.writableDatabase
        assertEquals(5, sql.version)
        sql.query("SELECT count(*) FROM sqlite_master WHERE type = 'table' AND name = 'sync_events'").use { cursor ->
            assertTrue(cursor.moveToFirst()); assertEquals(0, cursor.getInt(0))
        }
        helper.close()
        db = open(name)
        assertEquals(8, db.openHelper.writableDatabase.version)
        assertTrue(snapshot(db).values.all { it.isEmpty() })
        db.close()
    }

    // Reconstruct v6 from the current schema: all tables except receipts are unchanged.
    // The original Room v6 identity hash comes from the checked-in compiler-generated 6.json.
    private fun makeVersionSix(db: TrackerDatabase) {
        val sql = db.openHelper.writableDatabase
        sql.beginTransaction()
        try {
            sql.execSQL("DROP TABLE sync_write_journal")
            sql.execSQL("DROP TABLE sync_record_alignment")
            sql.execSQL("DROP TABLE sync_import_receipts")
            sql.execSQL("CREATE TABLE sync_import_receipts (packageId TEXT NOT NULL, userId INTEGER NOT NULL, packageDigest TEXT, status TEXT NOT NULL, details TEXT NOT NULL, updatedAt INTEGER NOT NULL, PRIMARY KEY(packageId))")
            sql.execSQL("CREATE INDEX index_sync_import_receipts_userId_status ON sync_import_receipts (userId, status)")
            sql.execSQL("UPDATE room_master_table SET identity_hash='7375284d441c32e60f1a864733a3d9ac' WHERE id=42")
            sql.version = 6
            sql.setTransactionSuccessful()
        } finally { sql.endTransaction() }
    }

    @Test fun versionSixReceiptsAndOtherDataSurviveUpgradeAndRollback() = runBlocking {
        val name = "event-v6-receipts.db"
        var db = open(name)
        db.dao().saveUser(User(10, "one", null, 1))
        db.syncDao().saveTombstone(SyncTombstone("feature", "old", 10, 42, 1, 0, null, 1, "device", "snapshot"))
        val event = SyncEventRow("event", 10, 42, "feature", "old", "checkpoint", "snapshot", "hash", "device", 1, true, true)
        db.syncEventDao().insertEvent(event)
        makeVersionSix(db)
        db.openHelper.writableDatabase.execSQL("INSERT INTO sync_import_receipts VALUES ('package',10,'digest','applied','details',9)")
        db.openHelper.writableDatabase.execSQL("INSERT INTO sync_import_receipts VALUES ('unknown',20,NULL,'legacy','old',10)")
        db.close()
        val fail = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) { MIGRATION_6_7.migrate(db); error("injected") }
        }
        db = Room.databaseBuilder(context, TrackerDatabase::class.java, name).addMigrations(fail, MIGRATION_7_8).build()
        assertTrue(runCatching { db.openHelper.writableDatabase }.isFailure)
        db.close()
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(6) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build()
        )
        assertEquals(6, helper.writableDatabase.version)
        helper.writableDatabase.query("SELECT count(*) FROM sync_import_receipts").use { c ->
            assertTrue(c.moveToFirst()); assertEquals(2, c.getInt(0))
        }
        helper.close()
        db = open(name)
        assertEquals(event, db.syncEventDao().event("event"))
        assertEquals("snapshot", db.syncDao().tombstone("feature", "old")!!.payloadJson)
        assertEquals(SyncImportReceiptRow("package", 10, "digest", "applied", "details", 9), db.syncEventDao().receipt(10, "package"))
        assertNull(db.syncEventDao().receipt(20, "package"))
        assertNull(db.syncEventDao().receipt(20, "unknown")!!.packageDigest)
        assertEquals(ReceiptRecordResult.UNVERIFIABLE, db.syncEventDao().recordReceipt(SyncImportReceiptRow("unknown", 20, "new-digest", "applied", "", 11)))
        db.close()
    }

    @Test fun emptyVersionSixMigrates() {
        val name = "empty-v6-receipts.db"
        var db = open(name); makeVersionSix(db); db.close()
        db = open(name)
        assertEquals(8, db.openHelper.writableDatabase.version)
        db.openHelper.readableDatabase.query("SELECT count(*) FROM sync_import_receipts").use { c ->
            assertTrue(c.moveToFirst()); assertEquals(0, c.getInt(0))
        }
        db.close()
    }

    @Test fun populatedVersionSevenMigratesWithoutChangingRowsAndPersistsNewStorage() = runBlocking {
        val name = "event-v7-populated.db"
        var db = open(name)
        db.dao().saveUser(User(10, "one", null, 1))
        db.dao().saveCategory(Category(id = "cat", userId = 10, repoId = 42, name = "Timers", nameKey = "Add:timers"))
        db.dao().saveFeatures(listOf(Feature(id = "feature", userId = 10, repoId = 42, categoryId = "cat", title = "kept")))
        db.syncDao().saveTombstone(SyncTombstone("feature", "deleted", 10, 42, 1, 0, null, 1, "device", "snapshot"))
        val events = db.syncEventDao()
        events.insertEvent(SyncEventRow("event", 10, 42, "feature", "feature", "checkpoint", "payload", "digest", "device", 1, true, true))
        events.insertEventParent(SyncEventParentRow("event", "missing-parent", 10, 42, "feature"))
        events.insertLogicalIdentity(SyncLogicalIdentityRow(10, 42, "feature", "logical", 1))
        events.insertSourceIdentity(SyncSourceIdentityRow(10, 42, "feature", "feature", "logical"))
        events.insertEventHead(SyncEventHeadRow(10, 42, "feature", "logical", "event"))
        events.insertProjection(SyncProjectionRow(10, 42, "feature", "logical", "feature"))
        events.insertLegacyCheckpoint(SyncLegacyCheckpointRow(10, 42, "feature", "feature", "live", "device", "event"))
        events.insertImportReceipt(SyncImportReceiptRow("receipt", 10, null, "legacy", "keep", 1))
        val previousTables = oldTables + newTables.filterNot { it == "sync_write_journal" || it == "sync_record_alignment" }
        val before = snapshot(db, previousTables)
        val sql = db.openHelper.writableDatabase
        sql.beginTransaction()
        try {
            sql.execSQL("DROP TABLE sync_write_journal")
            sql.execSQL("DROP TABLE sync_record_alignment")
            sql.execSQL("UPDATE room_master_table SET identity_hash='98069c1087f4a2569769a24972098300' WHERE id=42")
            sql.version = 7
            sql.setTransactionSuccessful()
        } finally { sql.endTransaction() }
        db.close(); db = open(name)
        assertEquals(8, db.openHelper.writableDatabase.version)
        assertEquals(before, snapshot(db, previousTables))
        assertNull(db.syncEventDao().journalEntry(10, 42, "feature", "feature"))
        assertNull(db.syncEventDao().alignment(10, 42, "feature", "feature"))
        val journal = SyncWriteJournalRow(10, 42, "feature", "feature")
        val alignment = SyncRecordAlignmentRow(10, 42, "feature", "feature", null, null, encodeExpectedHeads(listOf("z", "a")), null)
        assertEquals("[\"a\",\"z\"]", alignment.expectedHeads)
        db.syncEventDao().insertJournalEntry(journal)
        db.syncEventDao().insertAlignment(alignment)
        assertTrue(runCatching { db.syncEventDao().insertJournalEntry(journal) }.isFailure)
        assertTrue(runCatching { db.syncEventDao().insertAlignment(alignment) }.isFailure)
        db.syncEventDao().insertJournalEntry(journal.copy(userId = 20))
        db.close(); db = open(name)
        assertEquals(journal, db.syncEventDao().journalEntry(10, 42, "feature", "feature"))
        assertEquals(alignment, db.syncEventDao().alignment(10, 42, "feature", "feature"))
        assertNull(db.syncEventDao().alignment(20, 42, "feature", "feature"))
        assertEquals(before, snapshot(db, previousTables))
        db.close()
    }

    @Test fun versionSevenMigrationFailureRollsBackBothTables() {
        val name = "event-v7-rollback.db"
        var db = open(name)
        val sql = db.openHelper.writableDatabase
        sql.execSQL("DROP TABLE sync_write_journal")
        sql.execSQL("DROP TABLE sync_record_alignment")
        sql.version = 7
        db.close()
        val fail = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) { MIGRATION_7_8.migrate(db); error("injected") }
        }
        db = Room.databaseBuilder(context, TrackerDatabase::class.java, name).addMigrations(fail).build()
        assertTrue(runCatching { db.openHelper.writableDatabase }.isFailure)
        db.close()
        val helper = FrameworkSQLiteOpenHelperFactory().create(
            SupportSQLiteOpenHelper.Configuration.builder(context).name(name)
                .callback(object : SupportSQLiteOpenHelper.Callback(7) {
                    override fun onCreate(db: SupportSQLiteDatabase) = Unit
                    override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                }).build()
        )
        assertEquals(7, helper.writableDatabase.version)
        helper.writableDatabase.query("SELECT count(*) FROM sqlite_master WHERE type='table' AND name IN ('sync_write_journal','sync_record_alignment')").use { c ->
            assertTrue(c.moveToFirst()); assertEquals(0, c.getInt(0))
        }
        helper.close()
        db = open(name); assertEquals(8, db.openHelper.writableDatabase.version); db.close()
    }

    @Test fun accountScopedReceiptIdentityIsAtomicAndDoesNotOverwrite() = runBlocking {
        val name = "receipt-account-scope.db"
        var db = open(name)
        val dao = db.syncEventDao()
        val a = SyncImportReceiptRow("shared", 10, "digest-a", "applied", "original", 1)
        val b = SyncImportReceiptRow("shared", 20, "digest-b", "applied", "other", 2)
        assertEquals(ReceiptRecordResult.INSERTED, dao.recordReceipt(a))
        assertEquals(ReceiptRecordResult.INSERTED, dao.recordReceipt(b))
        assertEquals(ReceiptRecordResult.ALREADY_RECORDED, dao.recordReceipt(a.copy(status = "changed", details = "changed", updatedAt = 9)))
        assertEquals(ReceiptRecordResult.DIGEST_MISMATCH, dao.recordReceipt(a.copy(packageDigest = "digest-b")))
        assertEquals(a, dao.receipt(10, "shared")); assertEquals(b, dao.receipt(20, "shared"))
        assertNull(dao.receipt(30, "shared"))
        assertTrue(runCatching { dao.recordReceipt(a.copy(packageId = "unverified", packageDigest = null)) }.isFailure)
        assertTrue(runCatching { dao.recordReceipt(a.copy(packageId = "sample", userId = -1)) }.isFailure)
        assertTrue(runCatching { dao.insertImportReceipt(a.copy(packageDigest = "different")) }.isFailure)
        val racing = a.copy(packageId = "racing")
        val results = listOf(async { dao.recordReceipt(racing) }, async { dao.recordReceipt(racing) }).awaitAll()
        assertEquals(setOf(ReceiptRecordResult.INSERTED, ReceiptRecordResult.ALREADY_RECORDED), results.toSet())
        db.close(); db = open(name)
        assertEquals(a, db.syncEventDao().receipt(10, "shared")); assertEquals(b, db.syncEventDao().receipt(20, "shared"))
        db.close()
    }

    @Test fun graphsDecisionsAndProposalsPersistWithScopedProjections() = runBlocking {
        val aName = "event-device-a.db"; val bName = "event-device-b.db"
        var a = open(aName); var b = open(bName)
        val x = a.syncEventDao(); val y = b.syncEventDao()
        val legacy = SyncEventRow("event-a", 10, 42, "category", "source-a", "checkpoint", "old payload", "digest", "device-a", 1, true, true)
        x.insertEvent(legacy)
        x.insertEvent(legacy.copy(eventId = "other-scope-event", userId = 20))
        val checkpoint = SyncLegacyCheckpointRow(10, 42, "category", "source-a", "live", "device-a", "event-a")
        x.insertLegacyCheckpoint(checkpoint)
        assertTrue(runCatching { x.insertLegacyCheckpoint(checkpoint.copy(eventId = "another")) }.isFailure)
        assertTrue(runCatching { x.insertEvent(legacy.copy(payloadJson = "different")) }.isFailure)
        x.insertEvent(legacy.copy(eventId = "event-b", sourceRecordId = "source-b", legacyOrigin = false))
        x.insertEvent(legacy.copy(eventId = "resolve", operation = "resolve", legacyOrigin = false, ancestryUnknown = false))
        val edge1 = SyncEventParentRow("resolve", "event-a", 10, 42, "category")
        val edge2 = edge1.copy(parentEventId = "event-b")
        val edge3 = edge1.copy(parentEventId = "not-yet-present")
        x.insertEventParent(edge1); x.insertEventParent(edge2); x.insertEventParent(edge3)
        assertTrue(runCatching { x.insertEventParent(edge1) }.isFailure)
        assertEquals(3, x.parents("resolve").size)
        val logical = SyncLogicalIdentityRow(10, 42, "category", "logical-1", 1)
        x.insertLogicalIdentity(logical); y.insertLogicalIdentity(logical)
        x.insertSourceIdentity(SyncSourceIdentityRow(10, 42, "category", "source-a", "logical-1"))
        x.insertSourceIdentity(SyncSourceIdentityRow(10, 42, "category", "source-b", "logical-1"))
        x.insertSourceIdentity(SyncSourceIdentityRow(20, 42, "category", "source-a", "other"))
        assertEquals("logical-1", x.sources(10, 42, "category", "source-a").single().logicalId)
        assertEquals("other", x.sources(20, 42, "category", "source-a").single().logicalId)
        x.insertProjection(SyncProjectionRow(10, 42, "category", "logical-1", "local-a"))
        y.insertProjection(SyncProjectionRow(10, 42, "category", "logical-1", "local-b"))
        x.insertProjection(SyncProjectionRow(20, 42, "category", "logical-1", "local-a"))
        x.insertProjection(SyncProjectionRow(10, 43, "category", "logical-1", "local-a"))
        assertTrue(runCatching { x.insertProjection(SyncProjectionRow(10, 42, "category", "other", "local-a")) }.isFailure)
        x.insertEventHead(SyncEventHeadRow(10, 42, "category", "logical-1", "head-a"))
        x.insertEventHead(SyncEventHeadRow(10, 42, "category", "logical-1", "head-b"))
        assertEquals(2, x.heads(10, 42, "category", "logical-1").size)
        x.insertIdentityDecision(SyncIdentityDecisionRow("decision-1", 10, 42, "category", "logical-1", "device-a", 1, "decision-event-1"))
        x.insertIdentityDecision(SyncIdentityDecisionRow("decision-2", 10, 42, "category", "other-logical", "device-b", 2, "decision-event-2"))
        x.insertIdentityMember(SyncIdentityMemberRow("decision-1", 10, 42, "category", "source-a", "logical-1", "head-a", "snapshot-a"))
        x.insertIdentityMember(SyncIdentityMemberRow("decision-1", 10, 42, "category", "source-b", "logical-1", "head-b", "snapshot-b"))
        x.insertIdentityMember(SyncIdentityMemberRow("decision-2", 10, 42, "category", "source-a", "other-logical", "head-a", "snapshot-a"))
        x.insertIdentityMember(SyncIdentityMemberRow("other-scope", 20, 42, "category", "source-a", "other", "head-c", "snapshot-c"))
        assertEquals(2, x.membersForSource(10, 42, "category", "source-a").size)
        assertEquals(1, x.membersForSource(10, 42, "category", "source-b").size)
        assertEquals(1, x.membersForSource(20, 42, "category", "source-a").size)
        val proposal = SyncIdentityProposalRow("proposal", 10, 42, "category", "source-a", "source-b", "head-a", "head-b", "snapshot-a", "snapshot-b", "collision", "open", 1, 1)
        x.insertIdentityProposal(proposal)
        x.insertImportReceipt(SyncImportReceiptRow("receipt", 10, "digest", "applied", "", 3))
        assertNull(x.receipt(10, "proposal"))
        a.close(); b.close()
        a = open(aName); b = open(bName)
        assertEquals(legacy, a.syncEventDao().event("event-a"))
        assertTrue(a.syncEventDao().event("event-a")!!.ancestryUnknown)
        assertEquals(checkpoint, a.syncEventDao().checkpoint(10, 42, "category", "source-a", "live", "device-a"))
        assertEquals(3, a.syncEventDao().parents("resolve").size)
        assertEquals(2, a.syncEventDao().heads(10, 42, "category", "logical-1").size)
        assertEquals("local-a", a.syncEventDao().projection(10, 42, "category", "logical-1")!!.localRecordId)
        assertEquals("local-b", b.syncEventDao().projection(10, 42, "category", "logical-1")!!.localRecordId)
        assertEquals(proposal, a.syncEventDao().proposal("proposal"))
        assertNull(a.syncEventDao().receipt(10, "proposal"))
        assertEquals("digest", a.syncEventDao().receipt(10, "receipt")!!.packageDigest)
        assertEquals(2, a.syncEventDao().membersForSource(10, 42, "category", "source-a").size)
        a.close(); b.close()
    }
}

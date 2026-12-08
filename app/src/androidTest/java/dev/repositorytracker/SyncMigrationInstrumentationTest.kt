package dev.repositorytracker

import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Android SQLite/Room upgrade from a reconstructed full v5-shaped fixture, not an archived v5 DB. */
@RunWith(AndroidJUnit4::class)
class SyncMigrationInstrumentationTest {
    @Test fun androidRoomMigratesReconstructedVersionFiveAndPreservesRows() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "instrumented-sync-v5.db"
        context.deleteDatabase(name)
        fun open() = Room.databaseBuilder(context, TrackerDatabase::class.java, name)
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7).build()
        var db = open()
        try {
            val category = Category(id = "cat", userId = 10, repoId = 42, name = "Timers", nameKey = "Add:timers")
            db.dao().saveCategory(category)
            db.dao().saveFeatures(listOf(Feature(id = "feature", userId = 10, repoId = 42, categoryId = "cat", title = "kept")))
            db.syncDao().saveTombstone(SyncTombstone("category", "deleted", 10, 42, 1, 0, null, 1, "device", "snapshot"))
            val sql = db.openHelper.writableDatabase
            sql.beginTransaction()
            try {
                listOf("sync_events", "sync_event_parents", "sync_logical_identities", "sync_source_identities", "sync_event_heads", "sync_identity_decisions",
                    "sync_identity_members", "sync_projections", "sync_identity_proposals", "sync_legacy_checkpoints", "sync_import_receipts")
                    .forEach { sql.execSQL("DROP TABLE `$it`") }
                sql.version = 5
                sql.setTransactionSuccessful()
            } finally { sql.endTransaction() }
            db.close()
            db = open()
            assertEquals("kept", db.dao().feature("feature")!!.title)
            assertEquals("snapshot", db.syncDao().tombstone("category", "deleted")!!.payloadJson)
            assertEquals(7, db.openHelper.readableDatabase.version)
            db.syncEventDao().insertEvent(SyncEventRow("legacy", 10, 42, "category", "cat", "checkpoint", "snapshot", "digest", "device", 1, true, true))
            db.close()
            db = open()
            assertTrue(db.syncEventDao().event("legacy")!!.ancestryUnknown)
        } finally { db.close(); context.deleteDatabase(name) }
    }
    @Test fun androidRoomPreservesVersionSixReceiptsAcrossAccountScopedMigration() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = "instrumented-sync-v6.db"
        context.deleteDatabase(name)
        fun open() = Room.databaseBuilder(context, TrackerDatabase::class.java, name)
            .addMigrations(MIGRATION_6_7).build()
        var db = open()
        try {
            db.dao().saveUser(User(10, "account", null, 1))
            val sql = db.openHelper.writableDatabase
            sql.beginTransaction()
            try {
                sql.execSQL("DROP TABLE sync_import_receipts")
                sql.execSQL("CREATE TABLE sync_import_receipts (packageId TEXT NOT NULL, userId INTEGER NOT NULL, packageDigest TEXT, status TEXT NOT NULL, details TEXT NOT NULL, updatedAt INTEGER NOT NULL, PRIMARY KEY(packageId))")
                sql.execSQL("CREATE INDEX index_sync_import_receipts_userId_status ON sync_import_receipts (userId, status)")
                sql.execSQL("INSERT INTO sync_import_receipts VALUES ('shared',10,'old-digest','applied','preserved',4)")
                sql.execSQL("UPDATE room_master_table SET identity_hash='7375284d441c32e60f1a864733a3d9ac' WHERE id=42")
                sql.version = 6
                sql.setTransactionSuccessful()
            } finally { sql.endTransaction() }
            db.close(); db = open()
            val dao = db.syncEventDao()
            assertEquals("old-digest", dao.receipt(10, "shared")!!.packageDigest)
            assertEquals(ReceiptRecordResult.INSERTED, dao.recordReceipt(SyncImportReceiptRow("shared", 20, "other-digest", "applied", "", 5)))
            assertEquals(ReceiptRecordResult.DIGEST_MISMATCH, dao.recordReceipt(SyncImportReceiptRow("shared", 10, "other-digest", "applied", "", 5)))
            db.close(); db = open()
            assertEquals("preserved", db.syncEventDao().receipt(10, "shared")!!.details)
            assertEquals("other-digest", db.syncEventDao().receipt(20, "shared")!!.packageDigest)
        } finally { db.close(); context.deleteDatabase(name) }
    }

}

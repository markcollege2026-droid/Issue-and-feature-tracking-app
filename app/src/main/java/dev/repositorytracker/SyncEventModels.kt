package dev.repositorytracker

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

// Append-only service semantics and cross-row scope/graph validation are future work.
// Parent and head references intentionally have no FK: history may be incomplete.
@Entity(tableName = "sync_events", primaryKeys = ["eventId"], indices = [Index(value = ["userId", "repoId", "recordType", "sourceRecordId"])])
data class SyncEventRow(
    val eventId: String,
    val userId: Long,
    val repoId: Long,
    val recordType: String,
    val sourceRecordId: String,
    val operation: String,
    val payloadJson: String,
    val payloadDigest: String,
    val originDeviceId: String,
    val createdAt: Long,
    val ancestryUnknown: Boolean,
    val legacyOrigin: Boolean
)
@Entity(tableName = "sync_event_parents", primaryKeys = ["eventId", "parentEventId"], indices = [Index(value = ["parentEventId"]), Index(value = ["userId", "repoId", "recordType", "eventId"])])
data class SyncEventParentRow(
    val eventId: String,
    val parentEventId: String,
    val userId: Long,
    val repoId: Long,
    val recordType: String
)
@Entity(tableName = "sync_logical_identities", primaryKeys = ["userId", "repoId", "recordType", "logicalId"])
data class SyncLogicalIdentityRow(
    val userId: Long,
    val repoId: Long,
    val recordType: String,
    val logicalId: String,
    val createdAt: Long
)
@Entity(tableName = "sync_source_identities", primaryKeys = ["userId", "repoId", "recordType", "sourceRecordId", "logicalId"], indices = [Index(value = ["userId", "repoId", "recordType", "logicalId"])])
data class SyncSourceIdentityRow(
    val userId: Long,
    val repoId: Long,
    val recordType: String,
    val sourceRecordId: String,
    val logicalId: String
)
@Entity(tableName = "sync_event_heads", primaryKeys = ["userId", "repoId", "recordType", "logicalId", "eventId"], indices = [Index(value = ["eventId"])])
data class SyncEventHeadRow(
    val userId: Long,
    val repoId: Long,
    val recordType: String,
    val logicalId: String,
    val eventId: String
)
@Entity(tableName = "sync_identity_decisions", primaryKeys = ["decisionId"], indices = [Index(value = ["userId", "repoId", "recordType", "logicalId"]), Index(value = ["decisionEventId"])])
data class SyncIdentityDecisionRow(
    val decisionId: String,
    val userId: Long,
    val repoId: Long,
    val recordType: String,
    val logicalId: String,
    val originDeviceId: String,
    val createdAt: Long,
    val decisionEventId: String
)
@Entity(tableName = "sync_identity_members", primaryKeys = ["decisionId", "sourceRecordId", "reviewedHeadId"], indices = [Index(value = ["userId", "repoId", "recordType", "sourceRecordId"]), Index(value = ["userId", "repoId", "recordType", "logicalId"])])
data class SyncIdentityMemberRow(
    val decisionId: String,
    val userId: Long,
    val repoId: Long,
    val recordType: String,
    val sourceRecordId: String,
    val logicalId: String,
    val reviewedHeadId: String,
    val reviewedPayloadJson: String
)
@Entity(tableName = "sync_projections", primaryKeys = ["userId", "repoId", "recordType", "logicalId"], indices = [Index(value = ["userId", "repoId", "recordType", "localRecordId"], unique = true)])
data class SyncProjectionRow(
    val userId: Long,
    val repoId: Long,
    val recordType: String,
    val logicalId: String,
    val localRecordId: String
)
@Entity(tableName = "sync_identity_proposals", primaryKeys = ["proposalId"], indices = [Index(value = ["userId", "repoId", "recordType", "status"]), Index(value = ["firstHeadId"]), Index(value = ["secondHeadId"])])
data class SyncIdentityProposalRow(
    val proposalId: String,
    val userId: Long,
    val repoId: Long,
    val recordType: String,
    val firstSourceId: String,
    val secondSourceId: String,
    val firstHeadId: String,
    val secondHeadId: String,
    val firstPayloadJson: String,
    val secondPayloadJson: String,
    val details: String,
    val status: String,
    val createdAt: Long,
    val updatedAt: Long
)
@Entity(tableName = "sync_legacy_checkpoints", primaryKeys = ["userId", "repoId", "recordType", "sourceRecordId", "checkpointKind", "installationId"], indices = [Index(value = ["eventId"], unique = true)])
data class SyncLegacyCheckpointRow(
    val userId: Long,
    val repoId: Long,
    val recordType: String,
    val sourceRecordId: String,
    val checkpointKind: String,
    val installationId: String,
    val eventId: String
)
@Entity(tableName = "sync_import_receipts", primaryKeys = ["userId", "packageId"], indices = [Index(value = ["userId", "status"])])
data class SyncImportReceiptRow(
    val packageId: String,
    val userId: Long,
    val packageDigest: String?,
    val status: String,
    val details: String,
    val updatedAt: Long
)
// Storage only: population and reconciliation are intentionally deferred to the coordinator.
@Entity(tableName = "sync_write_journal", primaryKeys = ["userId", "repoId", "recordType", "recordId"])
data class SyncWriteJournalRow(val userId: Long, val repoId: Long, val recordType: String, val recordId: String)

@Entity(tableName = "sync_record_alignment", primaryKeys = ["userId", "repoId", "recordType", "recordId"])
data class SyncRecordAlignmentRow(
    val userId: Long, val repoId: Long, val recordType: String, val recordId: String,
    val logicalId: String?, val eventId: String?,
    // JSON array of event IDs, in sorted order; not a claim of ancestry.
    val expectedHeads: String, val reason: String?
)

/** Encode the complete head set deterministically without inferring relationships. */
fun encodeExpectedHeads(eventIds: Collection<String>): String = Json.encodeToString(eventIds.sorted())

/** A receipt is not by itself a successful import; callers must inspect its stored status. */
enum class ReceiptRecordResult { INSERTED, ALREADY_RECORDED, DIGEST_MISMATCH, UNVERIFIABLE }

/** Scoped index-only lookup, deliberately excluding event payloads. */
data class SyncEventSourceScope(val repoId: Long, val recordType: String, val sourceRecordId: String)

@Dao
interface SyncEventDao {
    @Insert suspend fun insertJournalEntry(value: SyncWriteJournalRow)
    @Insert suspend fun insertAlignment(value: SyncRecordAlignmentRow)
    @Query("SELECT * FROM sync_write_journal WHERE userId = :user AND repoId = :repo AND recordType = :type AND recordId = :record")
    suspend fun journalEntry(user: Long, repo: Long, type: String, record: String): SyncWriteJournalRow?
    @Query("SELECT * FROM sync_record_alignment WHERE userId = :user AND repoId = :repo AND recordType = :type AND recordId = :record")
    suspend fun alignment(user: Long, repo: Long, type: String, record: String): SyncRecordAlignmentRow?

    // Coordinator storage: journal draining, seal updates and unsealed-record baselines.
    @Query("SELECT * FROM sync_write_journal WHERE userId = :user ORDER BY repoId, recordType, recordId")
    suspend fun journalEntries(user: Long): List<SyncWriteJournalRow>
    @Query("SELECT * FROM sync_write_journal ORDER BY userId, repoId, recordType, recordId")
    suspend fun allJournalEntries(): List<SyncWriteJournalRow>
    @Query("DELETE FROM sync_write_journal WHERE userId = :user AND repoId = :repo AND recordType = :type AND recordId = :record")
    suspend fun clearJournalEntry(user: Long, repo: Long, type: String, record: String)
    @Query("SELECT * FROM sync_record_alignment WHERE userId = :user ORDER BY repoId, recordType, recordId")
    suspend fun alignmentsForUser(user: Long): List<SyncRecordAlignmentRow>
    /** Seals are mutable pointers maintained only by the coordinator; updates replace in place. */
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertAlignment(value: SyncRecordAlignmentRow)
    @Query("""SELECT c.* FROM categories c WHERE c.userId = :user AND c.repoId > 0 AND NOT EXISTS (
        SELECT 1 FROM sync_record_alignment a WHERE a.userId = c.userId AND a.repoId = c.repoId
        AND a.recordType = 'category' AND a.recordId = c.id)""")
    suspend fun unsealedCategories(user: Long): List<Category>
    @Query("""SELECT f.* FROM features f WHERE f.userId = :user AND f.repoId > 0 AND NOT EXISTS (
        SELECT 1 FROM sync_record_alignment a WHERE a.userId = f.userId AND a.repoId = f.repoId
        AND a.recordType = 'feature' AND a.recordId = f.id)""")
    suspend fun unsealedFeatures(user: Long): List<Feature>
    @Query("""SELECT b.* FROM heavy_bugs b WHERE b.userId = :user AND b.repoId > 0 AND NOT EXISTS (
        SELECT 1 FROM sync_record_alignment a WHERE a.userId = b.userId AND a.repoId = b.repoId
        AND a.recordType = 'bug' AND a.recordId = b.id)""")
    suspend fun unsealedBugs(user: Long): List<Bug>
    @Query("""SELECT t.* FROM sync_tombstones t WHERE t.userId = :user AND t.repoId > 0 AND NOT EXISTS (
        SELECT 1 FROM sync_record_alignment a WHERE a.userId = t.userId AND a.repoId = t.repoId
        AND a.recordType = t.recordType AND a.recordId = t.recordId)""")
    suspend fun unsealedTombstones(user: Long): List<SyncTombstone>

    @Insert suspend fun insertEvent(value: SyncEventRow)
    @Insert suspend fun insertEventParent(value: SyncEventParentRow)
    @Insert suspend fun insertLogicalIdentity(value: SyncLogicalIdentityRow)
    @Insert suspend fun insertSourceIdentity(value: SyncSourceIdentityRow)
    @Insert suspend fun insertEventHead(value: SyncEventHeadRow)
    @Insert suspend fun insertIdentityDecision(value: SyncIdentityDecisionRow)
    @Insert suspend fun insertIdentityMember(value: SyncIdentityMemberRow)
    @Insert suspend fun insertProjection(value: SyncProjectionRow)
    @Insert suspend fun insertIdentityProposal(value: SyncIdentityProposalRow)
    @Insert suspend fun insertLegacyCheckpoint(value: SyncLegacyCheckpointRow)
    @Insert suspend fun insertImportReceipt(value: SyncImportReceiptRow)

    @Query("SELECT * FROM sync_projections WHERE userId = :user")
    suspend fun projectionsForUser(user: Long): List<SyncProjectionRow>
    @Query("SELECT * FROM sync_source_identities WHERE userId = :user")
    suspend fun sourcesForUser(user: Long): List<SyncSourceIdentityRow>
    @Query("SELECT DISTINCT repoId, recordType, sourceRecordId FROM sync_events WHERE userId = :user")
    suspend fun eventSourcesForUser(user: Long): List<SyncEventSourceScope>
    @Query("SELECT EXISTS(SELECT 1 FROM sync_events WHERE userId = :user AND repoId = :repo AND recordType = :type AND sourceRecordId = :source)")
    suspend fun hasEventsForSource(user: Long, repo: Long, type: String, source: String): Boolean
    @Query("SELECT * FROM sync_events WHERE eventId = :id")
    suspend fun event(id: String): SyncEventRow?
    @Query("SELECT * FROM sync_event_parents WHERE eventId = :id ORDER BY parentEventId")
    suspend fun parents(id: String): List<SyncEventParentRow>
    @Query("DELETE FROM sync_event_heads WHERE userId = :user AND repoId = :repo AND recordType = :type AND logicalId = :logical AND eventId = :event")
    suspend fun deleteHead(user: Long, repo: Long, type: String, logical: String, event: String): Int
    @Query("SELECT * FROM sync_projections WHERE userId = :user AND repoId = :repo AND recordType = :type AND localRecordId = :local")
    suspend fun projectionForLocal(user: Long, repo: Long, type: String, local: String): SyncProjectionRow?
    @Query("SELECT * FROM sync_logical_identities WHERE userId = :user AND repoId = :repo AND recordType = :type AND logicalId = :logical")
    suspend fun logicalIdentity(user: Long, repo: Long, type: String, logical: String): SyncLogicalIdentityRow?
    @Query("UPDATE sync_projections SET logicalId = :logical " +
        "WHERE userId = :user AND repoId = :repo AND recordType = :type AND localRecordId = :local")
    suspend fun repointProjection(user: Long, repo: Long, type: String, local: String, logical: String)
    @Query("SELECT * FROM sync_source_identities WHERE userId = :user AND repoId = :repo AND recordType = :type AND logicalId = :logical")
    suspend fun sourcesForLogical(user: Long, repo: Long, type: String, logical: String): List<SyncSourceIdentityRow>
    @Query("SELECT * FROM sync_event_heads WHERE userId = :user AND repoId = :repo AND recordType = :type AND logicalId = :logical")
    suspend fun heads(user: Long, repo: Long, type: String, logical: String): List<SyncEventHeadRow>

    /** Baseline-kind checkpoint for an event ID, or null for gap/import/conflict boundaries. */
    @Query("SELECT * FROM sync_legacy_checkpoints WHERE eventId = :eventId AND checkpointKind IN ('live', 'deleted')")
    suspend fun baselineCheckpoint(eventId: String): SyncLegacyCheckpointRow?
    @Query("SELECT * FROM sync_source_identities WHERE userId = :user AND repoId = :repo AND recordType = :type AND sourceRecordId = :source")
    suspend fun sources(user: Long, repo: Long, type: String, source: String): List<SyncSourceIdentityRow>
    @Query("SELECT * FROM sync_legacy_checkpoints WHERE userId = :user AND repoId = :repo AND recordType = :type AND sourceRecordId = :source AND checkpointKind = :kind AND installationId = :installation")
    suspend fun checkpoint(user: Long, repo: Long, type: String, source: String, kind: String, installation: String): SyncLegacyCheckpointRow?
    @Query("SELECT * FROM sync_identity_members WHERE userId = :user AND repoId = :repo AND recordType = :type AND sourceRecordId = :source")
    suspend fun membersForSource(user: Long, repo: Long, type: String, source: String): List<SyncIdentityMemberRow>
    @Query("SELECT * FROM sync_projections WHERE userId = :user AND repoId = :repo AND recordType = :type AND logicalId = :logical")
    suspend fun projection(user: Long, repo: Long, type: String, logical: String): SyncProjectionRow?
    @Query("SELECT * FROM sync_identity_proposals WHERE proposalId = :id")
    suspend fun proposal(id: String): SyncIdentityProposalRow?
    @Query("SELECT * FROM sync_import_receipts WHERE userId = :user AND packageId = :id")
    suspend fun receipt(user: Long, id: String): SyncImportReceiptRow?

    /** Atomic identity/digest check; never replace or change an existing outcome. */
    @Transaction
    suspend fun recordReceipt(value: SyncImportReceiptRow): ReceiptRecordResult {
        require(value.userId > 0 && !value.packageDigest.isNullOrBlank()) { "A verified account and digest are required." }
        val previous = receipt(value.userId, value.packageId)
        if (previous == null) {
            insertImportReceipt(value)
            return ReceiptRecordResult.INSERTED
        }
        if (previous.packageDigest.isNullOrBlank()) return ReceiptRecordResult.UNVERIFIABLE
        return if (previous.packageDigest == value.packageDigest) ReceiptRecordResult.ALREADY_RECORDED
            else ReceiptRecordResult.DIGEST_MISMATCH
    }
}

/** Additive only; Room executes the upgrade in its migration transaction. */
val MIGRATION_5_6 = object : Migration(5, 6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS `sync_events` (`eventId` TEXT NOT NULL, `userId` INTEGER NOT NULL, `repoId` INTEGER NOT NULL, `recordType` TEXT NOT NULL, `sourceRecordId` TEXT NOT NULL, `operation` TEXT NOT NULL, `payloadJson` TEXT NOT NULL, `payloadDigest` TEXT NOT NULL, `originDeviceId` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `ancestryUnknown` INTEGER NOT NULL, `legacyOrigin` INTEGER NOT NULL, PRIMARY KEY(`eventId`))""")
        db.execSQL("""CREATE INDEX IF NOT EXISTS `index_sync_events_userId_repoId_recordType_sourceRecordId` ON `sync_events` (`userId`, `repoId`, `recordType`, `sourceRecordId`)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `sync_event_parents` (`eventId` TEXT NOT NULL, `parentEventId` TEXT NOT NULL, `userId` INTEGER NOT NULL, `repoId` INTEGER NOT NULL, `recordType` TEXT NOT NULL, PRIMARY KEY(`eventId`, `parentEventId`))""")
        db.execSQL("""CREATE INDEX IF NOT EXISTS `index_sync_event_parents_parentEventId` ON `sync_event_parents` (`parentEventId`)""")
        db.execSQL("""CREATE INDEX IF NOT EXISTS `index_sync_event_parents_userId_repoId_recordType_eventId` ON `sync_event_parents` (`userId`, `repoId`, `recordType`, `eventId`)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `sync_logical_identities` (`userId` INTEGER NOT NULL, `repoId` INTEGER NOT NULL, `recordType` TEXT NOT NULL, `logicalId` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`userId`, `repoId`, `recordType`, `logicalId`))""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `sync_source_identities` (`userId` INTEGER NOT NULL, `repoId` INTEGER NOT NULL, `recordType` TEXT NOT NULL, `sourceRecordId` TEXT NOT NULL, `logicalId` TEXT NOT NULL, PRIMARY KEY(`userId`, `repoId`, `recordType`, `sourceRecordId`, `logicalId`))""")
        db.execSQL("""CREATE INDEX IF NOT EXISTS `index_sync_source_identities_userId_repoId_recordType_logicalId` ON `sync_source_identities` (`userId`, `repoId`, `recordType`, `logicalId`)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `sync_event_heads` (`userId` INTEGER NOT NULL, `repoId` INTEGER NOT NULL, `recordType` TEXT NOT NULL, `logicalId` TEXT NOT NULL, `eventId` TEXT NOT NULL, PRIMARY KEY(`userId`, `repoId`, `recordType`, `logicalId`, `eventId`))""")
        db.execSQL("""CREATE INDEX IF NOT EXISTS `index_sync_event_heads_eventId` ON `sync_event_heads` (`eventId`)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `sync_identity_decisions` (`decisionId` TEXT NOT NULL, `userId` INTEGER NOT NULL, `repoId` INTEGER NOT NULL, `recordType` TEXT NOT NULL, `logicalId` TEXT NOT NULL, `originDeviceId` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `decisionEventId` TEXT NOT NULL, PRIMARY KEY(`decisionId`))""")
        db.execSQL("""CREATE INDEX IF NOT EXISTS `index_sync_identity_decisions_userId_repoId_recordType_logicalId` ON `sync_identity_decisions` (`userId`, `repoId`, `recordType`, `logicalId`)""")
        db.execSQL("""CREATE INDEX IF NOT EXISTS `index_sync_identity_decisions_decisionEventId` ON `sync_identity_decisions` (`decisionEventId`)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `sync_identity_members` (`decisionId` TEXT NOT NULL, `userId` INTEGER NOT NULL, `repoId` INTEGER NOT NULL, `recordType` TEXT NOT NULL, `sourceRecordId` TEXT NOT NULL, `logicalId` TEXT NOT NULL, `reviewedHeadId` TEXT NOT NULL, `reviewedPayloadJson` TEXT NOT NULL, PRIMARY KEY(`decisionId`, `sourceRecordId`, `reviewedHeadId`))""")
        db.execSQL("""CREATE INDEX IF NOT EXISTS `index_sync_identity_members_userId_repoId_recordType_sourceRecordId` ON `sync_identity_members` (`userId`, `repoId`, `recordType`, `sourceRecordId`)""")
        db.execSQL("""CREATE INDEX IF NOT EXISTS `index_sync_identity_members_userId_repoId_recordType_logicalId` ON `sync_identity_members` (`userId`, `repoId`, `recordType`, `logicalId`)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `sync_projections` (`userId` INTEGER NOT NULL, `repoId` INTEGER NOT NULL, `recordType` TEXT NOT NULL, `logicalId` TEXT NOT NULL, `localRecordId` TEXT NOT NULL, PRIMARY KEY(`userId`, `repoId`, `recordType`, `logicalId`))""")
        db.execSQL("""CREATE UNIQUE INDEX IF NOT EXISTS `index_sync_projections_userId_repoId_recordType_localRecordId` ON `sync_projections` (`userId`, `repoId`, `recordType`, `localRecordId`)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `sync_identity_proposals` (`proposalId` TEXT NOT NULL, `userId` INTEGER NOT NULL, `repoId` INTEGER NOT NULL, `recordType` TEXT NOT NULL, `firstSourceId` TEXT NOT NULL, `secondSourceId` TEXT NOT NULL, `firstHeadId` TEXT NOT NULL, `secondHeadId` TEXT NOT NULL, `firstPayloadJson` TEXT NOT NULL, `secondPayloadJson` TEXT NOT NULL, `details` TEXT NOT NULL, `status` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`proposalId`))""")
        db.execSQL("""CREATE INDEX IF NOT EXISTS `index_sync_identity_proposals_userId_repoId_recordType_status` ON `sync_identity_proposals` (`userId`, `repoId`, `recordType`, `status`)""")
        db.execSQL("""CREATE INDEX IF NOT EXISTS `index_sync_identity_proposals_firstHeadId` ON `sync_identity_proposals` (`firstHeadId`)""")
        db.execSQL("""CREATE INDEX IF NOT EXISTS `index_sync_identity_proposals_secondHeadId` ON `sync_identity_proposals` (`secondHeadId`)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `sync_legacy_checkpoints` (`userId` INTEGER NOT NULL, `repoId` INTEGER NOT NULL, `recordType` TEXT NOT NULL, `sourceRecordId` TEXT NOT NULL, `checkpointKind` TEXT NOT NULL, `installationId` TEXT NOT NULL, `eventId` TEXT NOT NULL, PRIMARY KEY(`userId`, `repoId`, `recordType`, `sourceRecordId`, `checkpointKind`, `installationId`))""")
        db.execSQL("""CREATE UNIQUE INDEX IF NOT EXISTS `index_sync_legacy_checkpoints_eventId` ON `sync_legacy_checkpoints` (`eventId`)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `sync_import_receipts` (`packageId` TEXT NOT NULL, `userId` INTEGER NOT NULL, `packageDigest` TEXT, `status` TEXT NOT NULL, `details` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`packageId`))""")
        db.execSQL("""CREATE INDEX IF NOT EXISTS `index_sync_import_receipts_userId_status` ON `sync_import_receipts` (`userId`, `status`)""")
    }
}

/** Preserve all v6 receipt rows, including historic null digests, while isolating accounts. */
val MIGRATION_6_7 = object : Migration(6, 7) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""CREATE TABLE `sync_import_receipts_new` (`packageId` TEXT NOT NULL, `userId` INTEGER NOT NULL, `packageDigest` TEXT, `status` TEXT NOT NULL, `details` TEXT NOT NULL, `updatedAt` INTEGER NOT NULL, PRIMARY KEY(`userId`, `packageId`))""")
        db.execSQL("""INSERT INTO `sync_import_receipts_new` (`packageId`, `userId`, `packageDigest`, `status`, `details`, `updatedAt`) SELECT `packageId`, `userId`, `packageDigest`, `status`, `details`, `updatedAt` FROM `sync_import_receipts`""")
        db.execSQL("DROP TABLE `sync_import_receipts`")
        db.execSQL("ALTER TABLE `sync_import_receipts_new` RENAME TO `sync_import_receipts`")
        db.execSQL("CREATE INDEX `index_sync_import_receipts_userId_status` ON `sync_import_receipts` (`userId`, `status`)")
    }
}

/** Add only the two v8 storage tables; existing rows and history are untouched. */
val MIGRATION_7_8 = object : Migration(7, 8) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS `sync_write_journal` (`userId` INTEGER NOT NULL, `repoId` INTEGER NOT NULL, `recordType` TEXT NOT NULL, `recordId` TEXT NOT NULL, PRIMARY KEY(`userId`, `repoId`, `recordType`, `recordId`))""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `sync_record_alignment` (`userId` INTEGER NOT NULL, `repoId` INTEGER NOT NULL, `recordType` TEXT NOT NULL, `recordId` TEXT NOT NULL, `logicalId` TEXT, `eventId` TEXT, `expectedHeads` TEXT NOT NULL, `reason` TEXT, PRIMARY KEY(`userId`, `repoId`, `recordType`, `recordId`))""")
    }
}

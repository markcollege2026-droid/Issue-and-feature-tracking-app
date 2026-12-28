package dev.repositorytracker

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow

/** Record type identifiers used in sync envelopes, metadata and tombstones. */
const val SYNC_CATEGORY = "category"
const val SYNC_FEATURE = "feature"
const val SYNC_BUG = "bug"
val syncRecordTypes = listOf(SYNC_CATEGORY, SYNC_FEATURE, SYNC_BUG)

/**
 * Per-record synchronization metadata. [revision] increases on every local change and is carried in
 * the sync envelope. [baseRevision]/[baseHash] describe the last version genuinely common with
 * another device; they advance only when a version is successfully imported or a conflict is
 * resolved, never merely because a package was exported. [previousHash]/[previousRevision]
 * identify the immediate predecessor of the current version, which lets the planner recognize
 * descendants and stale ancestors. Together they let the merge planner tell a one-sided update
 * from two concurrent edits without relying on timestamps.
 */
@Entity(tableName = "sync_meta", primaryKeys = ["recordType", "recordId"],
    indices = [Index(value = ["userId", "repoId"])])
data class SyncRecordMeta(
    val recordType: String, val recordId: String, val userId: Long, val repoId: Long,
    val revision: Long, val baseRevision: Long, val baseHash: String?,
    val contentHash: String, val modifiedAt: Long, val originDeviceId: String,
    val previousHash: String? = null, @ColumnInfo(defaultValue = "0") val previousRevision: Long = 0,
    @ColumnInfo(defaultValue = "[]") val ancestorHashesJson: String = "[]"
)

/**
 * A deleted record. Tombstones are retained until a future cleanup can prove every device has
 * acknowledged them; this version never discards them automatically.
 * [baseRevision]/[baseHash] are the last genuinely common version at deletion time (not the
 * deleter's latest local edit), [previousHash] is the predecessor of [payloadJson], and
 * [ancestorHashesJson] retains bounded history for delayed deletion/live packages. [payloadJson]
 * is the canonical payload as deleted, kept so a delete-versus-edit conflict preserves both sides.
 */
@Entity(tableName = "sync_tombstones", primaryKeys = ["recordType", "recordId"],
    indices = [Index(value = ["userId", "repoId"])])
data class SyncTombstone(
    val recordType: String, val recordId: String, val userId: Long, val repoId: Long,
    val revision: Long, val baseRevision: Long, val baseHash: String?,
    val modifiedAt: Long, val originDeviceId: String, val payloadJson: String,
    val previousHash: String? = null,
    @ColumnInfo(defaultValue = "0") val previousRevision: Long = 0,
    @ColumnInfo(defaultValue = "[]") val ancestorHashesJson: String = "[]"
)

/**
 * A merge conflict. Both competing versions are stored as canonical payload JSON (null on the side
 * that deleted the record) and remain stored after resolution so the losing version stays
 * recoverable in conflict history.
 */
@Entity(tableName = "sync_conflicts",
    indices = [Index(value = ["conflictKey"], unique = true), Index(value = ["status", "userId"])])
data class SyncConflict(
    @PrimaryKey val id: String = uuid(), val conflictKey: String,
    val recordType: String, val recordId: String, val userId: Long, val repoId: Long,
    val localPayloadJson: String?, val localRevision: Long, val localModifiedAt: Long,
    val localOriginDeviceId: String, val localDeleted: Boolean,
    val remotePayloadJson: String?, val remoteRevision: Long, val remoteModifiedAt: Long,
    val remoteOriginDeviceId: String, val remoteDeleted: Boolean,
    val status: String, val resolution: String?, val createdAt: Long, val resolvedAt: Long?,
    @ColumnInfo(defaultValue = "0") val remoteBaseRevision: Long = 0, val remoteBaseHash: String? = null,
    val remotePreviousHash: String? = null,
    @ColumnInfo(defaultValue = "0") val remotePreviousRevision: Long = 0,
    @ColumnInfo(defaultValue = "[]") val remoteAncestorHashesJson: String = "[]"
) {
    companion object {
        const val OPEN = "open"
        const val RESOLVED = "resolved"
        const val KEPT_LOCAL = "kept_local"
        const val ACCEPTED_REMOTE = "accepted_remote"
    }
}

/**
 * A same-name category created independently on another device, reconciled into the local
 * category [canonicalId]. Persisted so later renames and deletions arriving under [remoteId]
 * still land on the same local record instead of creating a duplicate.
 */
@Entity(tableName = "sync_category_aliases", indices = [Index(value = ["userId", "repoId"])])
data class SyncCategoryAlias(
    @PrimaryKey val remoteId: String, val canonicalId: String, val userId: Long, val repoId: Long
)

/** A successfully applied import. Failed or rejected imports are never recorded here. */
@Entity(tableName = "sync_imports")
data class SyncImport(
    @PrimaryKey val packageId: String, val sourceDeviceId: String, val gitHubUserId: Long,
    val schemaVersion: Int, val importedAt: Long, val summary: String
)

/** The stable, randomly generated identity of this installation. Created once and never rotated. */
@Entity(tableName = "sync_device")
data class SyncDeviceRow(@PrimaryKey val id: Int = 1, val deviceId: String, val createdAt: Long)

/** Singleton exchange bookkeeping shown in the Device sync section. */
@Entity(tableName = "sync_state")
data class SyncStateRow(
    @PrimaryKey val id: Int = 1, val lastExportAt: Long = 0, val lastExportPackageId: String? = null,
    val lastImportAt: Long = 0, val lastImportPackageId: String? = null,
    val lastRejectedAt: Long = 0, val lastRejection: String? = null
)

@Dao
interface SyncDao {
    @Query("SELECT * FROM sync_device WHERE id = 1") suspend fun device(): SyncDeviceRow?
    @Upsert suspend fun saveDevice(value: SyncDeviceRow)

    @Query("SELECT * FROM sync_meta WHERE recordType = :type AND recordId = :id")
    suspend fun meta(type: String, id: String): SyncRecordMeta?
    @Query("SELECT * FROM sync_meta WHERE userId = :user") suspend fun metas(user: Long): List<SyncRecordMeta>
    @Upsert suspend fun saveMeta(value: SyncRecordMeta)
    @Upsert suspend fun saveMetas(values: List<SyncRecordMeta>)
    @Query("DELETE FROM sync_meta WHERE recordType = :type AND recordId = :id")
    suspend fun deleteMeta(type: String, id: String)

    @Query("SELECT * FROM sync_tombstones WHERE recordType = :type AND recordId = :id")
    suspend fun tombstone(type: String, id: String): SyncTombstone?
    @Query("SELECT * FROM sync_tombstones WHERE userId = :user ORDER BY recordType, recordId")
    suspend fun tombstones(user: Long): List<SyncTombstone>
    @Upsert suspend fun saveTombstone(value: SyncTombstone)
    @Query("DELETE FROM sync_tombstones WHERE recordType = :type AND recordId = :id")
    suspend fun deleteTombstone(type: String, id: String)

    @Query("SELECT * FROM sync_conflicts WHERE userId = :user ORDER BY createdAt, id")
    fun conflicts(user: Long): Flow<List<SyncConflict>>
    @Query("SELECT * FROM sync_conflicts WHERE userId = :user ORDER BY createdAt, id")
    suspend fun conflictList(user: Long): List<SyncConflict>
    @Query("SELECT * FROM sync_conflicts WHERE id = :id") suspend fun conflict(id: String): SyncConflict?
    @Query("SELECT * FROM sync_conflicts WHERE conflictKey = :key LIMIT 1")
    suspend fun conflictByKey(key: String): SyncConflict?
    @Insert(onConflict = OnConflictStrategy.IGNORE) suspend fun saveConflict(value: SyncConflict): Long
    @Upsert suspend fun saveConflictResolved(value: SyncConflict)

    @Query("SELECT * FROM sync_imports WHERE packageId = :id") suspend fun importById(id: String): SyncImport?
    @Query("SELECT * FROM sync_imports WHERE gitHubUserId = :user ORDER BY importedAt DESC")
    suspend fun imports(user: Long): List<SyncImport>
    @Query("SELECT * FROM sync_imports WHERE gitHubUserId = :user ORDER BY importedAt DESC")
    fun importsFlow(user: Long): Flow<List<SyncImport>>
    @Upsert suspend fun saveImport(value: SyncImport)

    @Query("SELECT * FROM sync_category_aliases WHERE userId = :user")
    suspend fun categoryAliases(user: Long): List<SyncCategoryAlias>
    @Upsert suspend fun saveCategoryAliases(values: List<SyncCategoryAlias>)

    @Query("SELECT * FROM sync_state WHERE id = 1") suspend fun state(): SyncStateRow?
    @Query("SELECT * FROM sync_state WHERE id = 1") fun stateFlow(): Flow<SyncStateRow?>
    @Upsert suspend fun saveState(value: SyncStateRow)

    @Query("SELECT * FROM categories WHERE id = :id") suspend fun categoryById(id: String): Category?
    @Query("SELECT * FROM features WHERE categoryId = :category") suspend fun featuresInCategory(category: String): List<Feature>
    @Query("SELECT * FROM features WHERE linkedSimpleId = :target") suspend fun featuresLinkingTo(target: String): List<Feature>
    @Query("SELECT * FROM heavy_bugs WHERE linkedItemId = :target") suspend fun bugsLinkingTo(target: String): List<Bug>
    @Query("DELETE FROM heavy_bugs WHERE id = :id") suspend fun deleteBugById(id: String)
    @Query("DELETE FROM categories WHERE id = :id") suspend fun deleteCategoryById(id: String)
    @Query("SELECT * FROM links WHERE userId = :user ORDER BY sourceId, target, relationship")
    suspend fun links(user: Long): List<Link>
}

/**
 * Version 2 to 3 only adds device-sync tables. Existing workspace data, MIGRATION_1_2 behavior and
 * every existing table are untouched; synchronization metadata for pre-existing records is created
 * lazily on first export or edit.
 */
val MIGRATION_2_3 = object : Migration(2, 3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""CREATE TABLE IF NOT EXISTS `sync_meta` (`recordType` TEXT NOT NULL, `recordId` TEXT NOT NULL, `userId` INTEGER NOT NULL, `repoId` INTEGER NOT NULL, `revision` INTEGER NOT NULL, `baseRevision` INTEGER NOT NULL, `baseHash` TEXT, `contentHash` TEXT NOT NULL, `modifiedAt` INTEGER NOT NULL, `originDeviceId` TEXT NOT NULL, PRIMARY KEY(`recordType`, `recordId`))""")
        db.execSQL("""CREATE INDEX IF NOT EXISTS `index_sync_meta_userId_repoId` ON `sync_meta` (`userId`, `repoId`)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `sync_tombstones` (`recordType` TEXT NOT NULL, `recordId` TEXT NOT NULL, `userId` INTEGER NOT NULL, `repoId` INTEGER NOT NULL, `revision` INTEGER NOT NULL, `baseRevision` INTEGER NOT NULL, `baseHash` TEXT, `modifiedAt` INTEGER NOT NULL, `originDeviceId` TEXT NOT NULL, `payloadJson` TEXT NOT NULL, PRIMARY KEY(`recordType`, `recordId`))""")
        db.execSQL("""CREATE INDEX IF NOT EXISTS `index_sync_tombstones_userId_repoId` ON `sync_tombstones` (`userId`, `repoId`)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `sync_conflicts` (`id` TEXT NOT NULL, `conflictKey` TEXT NOT NULL, `recordType` TEXT NOT NULL, `recordId` TEXT NOT NULL, `userId` INTEGER NOT NULL, `repoId` INTEGER NOT NULL, `localPayloadJson` TEXT, `localRevision` INTEGER NOT NULL, `localModifiedAt` INTEGER NOT NULL, `localOriginDeviceId` TEXT NOT NULL, `localDeleted` INTEGER NOT NULL, `remotePayloadJson` TEXT, `remoteRevision` INTEGER NOT NULL, `remoteModifiedAt` INTEGER NOT NULL, `remoteOriginDeviceId` TEXT NOT NULL, `remoteDeleted` INTEGER NOT NULL, `status` TEXT NOT NULL, `resolution` TEXT, `createdAt` INTEGER NOT NULL, `resolvedAt` INTEGER, PRIMARY KEY(`id`))""")
        db.execSQL("""CREATE UNIQUE INDEX IF NOT EXISTS `index_sync_conflicts_conflictKey` ON `sync_conflicts` (`conflictKey`)""")
        db.execSQL("""CREATE INDEX IF NOT EXISTS `index_sync_conflicts_status_userId` ON `sync_conflicts` (`status`, `userId`)""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `sync_imports` (`packageId` TEXT NOT NULL, `sourceDeviceId` TEXT NOT NULL, `gitHubUserId` INTEGER NOT NULL, `schemaVersion` INTEGER NOT NULL, `importedAt` INTEGER NOT NULL, `summary` TEXT NOT NULL, PRIMARY KEY(`packageId`))""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `sync_device` (`id` INTEGER NOT NULL, `deviceId` TEXT NOT NULL, `createdAt` INTEGER NOT NULL, PRIMARY KEY(`id`))""")
        db.execSQL("""CREATE TABLE IF NOT EXISTS `sync_state` (`id` INTEGER NOT NULL, `lastExportAt` INTEGER NOT NULL, `lastExportPackageId` TEXT, `lastImportAt` INTEGER NOT NULL, `lastImportPackageId` TEXT, `lastRejectedAt` INTEGER NOT NULL, `lastRejection` TEXT, PRIMARY KEY(`id`))""")
    }
}

/**
 * Version 3 to 4 adds ancestry columns: immediate-predecessor hash/revision on records and
 * tombstones, and the remote tombstone's genuine base on conflicts (so accepting a deletion
 * preserves the correct common ancestor). Column additions are guarded by a table-info check so
 * the migration is safe on databases that already carry the new columns.
 */
val MIGRATION_3_4 = object : Migration(3, 4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        fun columns(table: String): Set<String> {
            val names = mutableSetOf<String>()
            db.query("PRAGMA table_info(`$table`)").use { cursor ->
                while (cursor.moveToNext()) cursor.getString(1)?.let { names += it }
            }
            return names
        }
        if ("previousHash" !in columns("sync_meta")) {
            db.execSQL("ALTER TABLE `sync_meta` ADD COLUMN `previousHash` TEXT")
        }
        if ("previousRevision" !in columns("sync_meta")) {
            db.execSQL("ALTER TABLE `sync_meta` ADD COLUMN `previousRevision` INTEGER NOT NULL DEFAULT 0")
        }
        if ("previousHash" !in columns("sync_tombstones")) {
            db.execSQL("ALTER TABLE `sync_tombstones` ADD COLUMN `previousHash` TEXT")
        }
        if ("previousRevision" !in columns("sync_tombstones")) {
            db.execSQL("ALTER TABLE `sync_tombstones` ADD COLUMN `previousRevision` INTEGER NOT NULL DEFAULT 0")
        }
        if ("remoteBaseRevision" !in columns("sync_conflicts")) {
            db.execSQL("ALTER TABLE `sync_conflicts` ADD COLUMN `remoteBaseRevision` INTEGER NOT NULL DEFAULT 0")
        }
        if ("remoteBaseHash" !in columns("sync_conflicts")) {
            db.execSQL("ALTER TABLE `sync_conflicts` ADD COLUMN `remoteBaseHash` TEXT")
        }
        if ("remotePreviousHash" !in columns("sync_conflicts")) {
            db.execSQL("ALTER TABLE `sync_conflicts` ADD COLUMN `remotePreviousHash` TEXT")
        }
        if ("remotePreviousRevision" !in columns("sync_conflicts")) {
            db.execSQL("ALTER TABLE `sync_conflicts` ADD COLUMN `remotePreviousRevision` INTEGER NOT NULL DEFAULT 0")
        }
    }
}


/** Version 4 to 5 retains bounded known content ancestry for records, deletions and conflicts. */
val MIGRATION_4_5 = object : Migration(4, 5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        fun addIfMissing(table: String, column: String, definition: String) {
            val exists = db.query("PRAGMA table_info(`$table`)").use { cursor ->
                var found = false
                while (cursor.moveToNext()) if (cursor.getString(1) == column) found = true
                found
            }
            if (!exists) db.execSQL("ALTER TABLE `$table` ADD COLUMN `$column` $definition")
        }
        addIfMissing("sync_meta", "ancestorHashesJson", "TEXT NOT NULL DEFAULT '[]'")
        addIfMissing("sync_tombstones", "ancestorHashesJson", "TEXT NOT NULL DEFAULT '[]'")
        addIfMissing("sync_conflicts", "remoteAncestorHashesJson", "TEXT NOT NULL DEFAULT '[]'")
    }
}

/**
 * Simplification migration (Cosmo branch): versions 6-8 added an event-graph sync history
 * (event, identity, projection, checkpoint, journal and alignment tables) on top of the
 * schema-2 package sync that this branch keeps. Version 9 drops only those event tables and
 * their journal triggers. Workspace records and the schema-2 sync state (sync_meta,
 * sync_tombstones, sync_conflicts, sync_imports, sync_device, sync_state) are preserved, so an
 * installation that ran a v6-v8 build keeps its data and can keep exchanging schema-2 packages;
 * only the unused event history is discarded. Direct paths from 5, 6, 7 and 8 all land here.
 */
private fun dropEventSyncTables(db: SupportSQLiteDatabase) {
    val triggers = mutableListOf<String>()
    db.query("SELECT name FROM sqlite_master WHERE type = 'trigger' AND name LIKE 'sync_journal_%'").use { cursor ->
        while (cursor.moveToNext()) cursor.getString(0)?.let { triggers += it }
    }
    triggers.forEach { db.execSQL("DROP TRIGGER IF EXISTS `$it`") }
    listOf(
        "sync_event_parents", "sync_event_heads", "sync_identity_members",
        "sync_identity_decisions", "sync_identity_proposals", "sync_source_identities",
        "sync_logical_identities", "sync_projections", "sync_legacy_checkpoints",
        "sync_import_receipts", "sync_write_journal", "sync_record_alignment", "sync_events"
    ).forEach { db.execSQL("DROP TABLE IF EXISTS `$it`") }
}

val MIGRATION_5_9 = object : Migration(5, 9) {
    override fun migrate(db: SupportSQLiteDatabase) = dropEventSyncTables(db)
}

val MIGRATION_6_9 = object : Migration(6, 9) {
    override fun migrate(db: SupportSQLiteDatabase) = dropEventSyncTables(db)
}

val MIGRATION_7_9 = object : Migration(7, 9) {
    override fun migrate(db: SupportSQLiteDatabase) = dropEventSyncTables(db)
}

val MIGRATION_8_9 = object : Migration(8, 9) {
    override fun migrate(db: SupportSQLiteDatabase) = dropEventSyncTables(db)
}

/** Version 9 to 10 adds the category alias table for same-name category reconciliation. */
val MIGRATION_9_10 = object : Migration(9, 10) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `sync_category_aliases` (" +
                "`remoteId` TEXT NOT NULL, `canonicalId` TEXT NOT NULL, " +
                "`userId` INTEGER NOT NULL, `repoId` INTEGER NOT NULL, PRIMARY KEY(`remoteId`))"
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_sync_category_aliases_userId_repoId` " +
                "ON `sync_category_aliases` (`userId`, `repoId`)"
        )
    }
}

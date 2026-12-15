package dev.repositorytracker

import androidx.room.*
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.flow.Flow
import java.time.Instant
import java.util.UUID

const val ADD = "Add"
const val REMOVE = "Remove"
val difficulties = listOf("Simple", "Hard")
val priorities = listOf("Low", "Medium", "High", "Critical")
val featureStatuses = listOf("Idea", "Planned", "In Progress", "Blocked", "Done", "Removed")
val removalStatuses = listOf("Proposed", "Approved", "In Progress", "Removed", "Cancelled")
val risks = listOf("Low", "Medium", "High")
enum class BugSeverity(val label: String, val definition: String) {
    CRITICAL("Critical", "Blocks essential functionality, risks major data loss, or makes the app unusable."),
    HIGH("High", "Seriously disrupts normal use, but the app remains usable."),
    MEDIUM("Medium", "Affects functionality or usability, with a reasonable workaround."),
    LOW("Low", "A minor visual, cosmetic, or convenience issue.");

    companion object {
        val default = MEDIUM
        fun from(value: String) = entries.firstOrNull { it.label.equals(value.trim(), ignoreCase = true) } ?: default
    }
}
const val PUBLISH_UNCONFIRMED = "Publish unconfirmed"

const val SAMPLE = -1L
fun uuid() = UUID.randomUUID().toString()
fun now() = System.currentTimeMillis()
fun githubTime(value: String?) = runCatching { Instant.parse(value).toEpochMilli() }.getOrDefault(0L)

data class RepoKey(val userId: Long, val repoId: Long)

@Entity(tableName = "users")
data class User(@PrimaryKey val id: Long, val username: String, val avatarUrl: String?, val createdAt: Long = now())

@Entity(tableName = "repos", primaryKeys = ["userId", "id"])
data class Repo(val userId: Long, val id: Long, val owner: String, val name: String,
                val description: String?, val visibility: String, val language: String?, val url: String,
                val openIssueCount: Int, val updatedAt: Long, val lastSyncedAt: Long = 0, val available: Boolean = true, val watchIssues: Boolean = false) {
    val key get() = RepoKey(userId, id)
}

@Entity(tableName = "categories", indices = [Index(value = ["userId", "repoId", "nameKey"], unique = true)])
data class Category(@PrimaryKey val id: String = uuid(), val userId: Long, val repoId: Long, val name: String,
                    val nameKey: String, val type: String = ADD, val sortOrder: Long = now(), val createdAt: Long = now())

@Entity(tableName = "features", foreignKeys = [ForeignKey(entity = Category::class, parentColumns = ["id"], childColumns = ["categoryId"])],
    indices = [Index("categoryId"), Index("userId", "repoId")])
data class Feature(@PrimaryKey val id: String = uuid(), val userId: Long, val repoId: Long, val title: String = "",
                   val type: String = ADD, val categoryId: String, val description: String = "",
                   val difficulty: String = "Simple", val status: String = "Idea", val priority: String = "Medium",
                   val effort: String = "", val target: String = "", val githubUrl: String = "", val notes: String = "",
                   val criteria: String = "", val goal: String = "", val approach: String = "", val area: String = "",
                   val blockers: String = "", val linkedSimpleId: String? = null, val risk: String = "Medium", val reason: String = "",
                   val replacement: String = "", val archived: Boolean = false, val sortOrder: Long = now(),
                   val createdAt: Long = now(), val updatedAt: Long = now(), val syncStatus: String = "Local only") : java.io.Serializable

@Entity(tableName = "remote_issues", primaryKeys = ["userId", "repoId", "id"])
data class RemoteIssue(val userId: Long, val repoId: Long, val id: Long, val number: Int, val title: String,
                       val description: String, val url: String, val status: String, val labels: String,
                       val assignees: String, val milestone: String?, val createdAt: Long, val updatedAt: Long, val pull: Boolean)

@Entity(tableName = "heavy_bugs", indices = [Index(value = ["userId", "repoId", "issueId"], unique = true)])
// Keep the original table and index names so upgrades preserve existing bugs.
data class Bug(@PrimaryKey val id: String = uuid(), val userId: Long, val repoId: Long,
                    val issueId: Long? = null, val issueNumber: Int? = null, val issueUrl: String? = null,
                    val title: String = "", val description: String = "", val severity: String = BugSeverity.default.label,
                    val status: String = "Open", val steps: String = "", val notes: String = "",
                    val linkedItemId: String? = null, val archived: Boolean = false, val createdAt: Long = now(),
                    val updatedAt: Long = now(), val syncStatus: String = "Local only") : java.io.Serializable

@Entity(tableName = "links", indices = [Index("userId", "repoId", "sourceId")])
data class Link(@PrimaryKey val id: String = uuid(), val userId: Long, val repoId: Long,
                val sourceId: String, val target: String, val relationship: String)

@Dao
interface TrackerDao {
    @Upsert suspend fun saveUser(value: User)
    @Query("SELECT * FROM users WHERE id = :user") fun user(user: Long): Flow<User?>
    @Upsert suspend fun saveRepos(value: List<Repo>)
    @Query("UPDATE repos SET available = 0 WHERE userId = :user") suspend fun hideRepos(user: Long)
    @Query("SELECT * FROM repos WHERE userId = :user ORDER BY name COLLATE NOCASE") fun repos(user: Long): Flow<List<Repo>>
    // Retained data keeps a repository browsable even when it disappears from GitHub's list.
    @Query("""
        SELECT r.* FROM repos AS r
        WHERE r.userId = :user AND (
            r.available = 1
            OR EXISTS (SELECT 1 FROM remote_issues i WHERE i.userId = r.userId AND i.repoId = r.id)
            OR EXISTS (SELECT 1 FROM heavy_bugs b WHERE b.userId = r.userId AND b.repoId = r.id)
            OR EXISTS (SELECT 1 FROM features f WHERE f.userId = r.userId AND f.repoId = r.id)
            OR EXISTS (SELECT 1 FROM categories c WHERE c.userId = r.userId AND c.repoId = r.id)
        ) ORDER BY r.name COLLATE NOCASE
    """)
    fun browsableRepos(user: Long): Flow<List<Repo>>
    @Query("SELECT * FROM repos WHERE userId = :user AND available = 1 AND watchIssues = 1") suspend fun watchedRepos(user: Long): List<Repo>
    @Query("SELECT * FROM repos WHERE userId = :user AND id = :repo") suspend fun repo(user: Long, repo: Long): Repo?
    @Query("UPDATE repos SET watchIssues = 1 WHERE userId = :user AND id = :repo") suspend fun watchIssues(user: Long, repo: Long)
    @Query("UPDATE repos SET lastSyncedAt = :at WHERE userId = :user AND id = :repo") suspend fun markSynced(user: Long, repo: Long, at: Long)
    @Query("SELECT * FROM categories WHERE userId = :user ORDER BY sortOrder, nameKey") fun categories(user: Long): Flow<List<Category>>
    @Query("SELECT * FROM categories WHERE userId = :user AND repoId = :repo AND nameKey = :name LIMIT 1") suspend fun category(user: Long, repo: Long, name: String): Category?
    @Upsert suspend fun saveCategory(value: Category)
    @Query("SELECT * FROM categories WHERE id = :id AND userId = :user AND repoId = :repo")
    suspend fun ownedCategory(id: String, user: Long, repo: Long): Category?
    @Query("UPDATE categories SET sortOrder = :position WHERE id = :id AND userId = :user AND repoId = :repo") suspend fun orderCategory(id: String, user: Long, repo: Long, position: Long)
    @Query("UPDATE features SET sortOrder = :position WHERE id = :id AND userId = :user AND repoId = :repo") suspend fun orderFeature(id: String, user: Long, repo: Long, position: Long)
    @Query("SELECT * FROM features WHERE id = :id") suspend fun feature(id: String): Feature?
    @Delete suspend fun deleteCategory(value: Category)
    @Query("UPDATE features SET categoryId = :target, updatedAt = :at WHERE userId = :user AND repoId = :repo AND categoryId = :source")
    suspend fun moveCategory(user: Long, repo: Long, source: String, target: String, at: Long)
    @Query("SELECT * FROM features WHERE userId = :user ORDER BY sortOrder, createdAt, id") fun features(user: Long): Flow<List<Feature>>
    @Upsert suspend fun saveFeatures(value: List<Feature>)
    @Delete suspend fun deleteFeatures(value: List<Feature>)
    @Query("UPDATE features SET linkedSimpleId = NULL WHERE userId = :user AND repoId = :repo AND linkedSimpleId = :target")
    suspend fun unlinkFeature(user: Long, repo: Long, target: String)
    @Query("UPDATE heavy_bugs SET linkedItemId = NULL WHERE userId = :user AND repoId = :repo AND linkedItemId = :target")
    suspend fun unlinkBug(user: Long, repo: Long, target: String)
    @Query("SELECT * FROM remote_issues WHERE userId = :user AND repoId = :repo ORDER BY updatedAt DESC") fun issues(user: Long, repo: Long): Flow<List<RemoteIssue>>
    @Query("DELETE FROM remote_issues WHERE userId = :user AND repoId = :repo") suspend fun clearIssues(user: Long, repo: Long)
    @Upsert suspend fun saveIssues(value: List<RemoteIssue>)
    @Query("SELECT * FROM heavy_bugs WHERE userId = :user ORDER BY updatedAt DESC") fun bugs(user: Long): Flow<List<Bug>>
    @Query("SELECT * FROM heavy_bugs WHERE id = :id") suspend fun bug(id: String): Bug?
    @Query("SELECT * FROM heavy_bugs WHERE userId = :user AND repoId = :repo AND issueId IS NULL AND syncStatus = 'Publish unconfirmed'")
    suspend fun unconfirmedBugs(user: Long, repo: Long): List<Bug>
    @Query("UPDATE heavy_bugs SET syncStatus = :next WHERE id = :id AND issueId IS NULL")
    suspend fun setPublishState(id: String, next: String)
    @Query("UPDATE heavy_bugs SET archived = :archived, updatedAt = :at WHERE id = :id AND userId = :user AND repoId = :repo")
    suspend fun archiveBug(id: String, user: Long, repo: Long, archived: Boolean, at: Long)
    @Query("SELECT * FROM heavy_bugs WHERE userId = :user AND repoId = :repo AND issueId = :issue LIMIT 1")
    suspend fun findBug(user: Long, repo: Long, issue: Long): Bug?
    @Upsert suspend fun saveBug(value: Bug)
    @Query("UPDATE heavy_bugs SET issueId = :issueId, issueNumber = :number, issueUrl = :url, syncStatus = 'Synced' WHERE id = :id AND issueId IS NULL")
    suspend fun attachIssue(id: String, issueId: Long, number: Int, url: String)
    @Query("DELETE FROM links WHERE sourceId = :id") suspend fun clearLinks(id: String)
    @Query("DELETE FROM links WHERE userId = :user AND repoId = :repo AND target = :id") suspend fun clearTargetLinks(user: Long, repo: Long, id: String)
    @Insert suspend fun saveLinks(value: List<Link>)
}

@Database(entities = [User::class, Repo::class, Category::class, Feature::class, RemoteIssue::class, Bug::class, Link::class,
    SyncRecordMeta::class, SyncTombstone::class, SyncConflict::class, SyncImport::class, SyncDeviceRow::class, SyncStateRow::class,
    SyncEventRow::class, SyncEventParentRow::class, SyncLogicalIdentityRow::class, SyncSourceIdentityRow::class, SyncEventHeadRow::class,
    SyncIdentityDecisionRow::class, SyncIdentityMemberRow::class, SyncProjectionRow::class,
    SyncIdentityProposalRow::class, SyncLegacyCheckpointRow::class, SyncImportReceiptRow::class,
    SyncWriteJournalRow::class, SyncRecordAlignmentRow::class], version = 8)
abstract class TrackerDatabase : RoomDatabase() {
    abstract fun dao(): TrackerDao
    abstract fun syncDao(): SyncDao
    abstract fun syncEventDao(): SyncEventDao
}

/** Version 1 already stores severity. Keep recognized values and repair only invalid labels. */
val MIGRATION_1_2 = object : Migration(1, 2) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("""UPDATE heavy_bugs SET severity = CASE lower(trim(severity))
            WHEN 'critical' THEN 'Critical' WHEN 'high' THEN 'High'
            WHEN 'medium' THEN 'Medium' WHEN 'low' THEN 'Low' ELSE 'Medium' END
            WHERE severity NOT IN ('Critical', 'High', 'Medium', 'Low')""")
    }
}

fun categoryKey(value: String) = value.trim().lowercase(java.util.Locale.ROOT)
fun validGithubItem(url: String): Boolean = url.isBlank() || Regex("https://github\\.com/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+/(issues|pull)/[1-9][0-9]*/?").matches(url.trim())

fun featureErrors(item: Feature, category: String): Set<String> = buildSet {
    if (item.title.isBlank()) add("Title")
    if (category.isBlank()) add("Category")
    if (!validGithubItem(item.githubUrl)) add("GitHub URL")
    if (item.type == ADD && item.difficulty == "Hard") {
        if (item.goal.isBlank()) add("Problem or goal")
        if (item.approach.isBlank()) add("Proposed approach")
        if (item.area.isBlank()) add("Affected areas")
        if (item.criteria.isBlank()) add("Acceptance criteria")
        if (item.effort.isBlank()) add("Estimated effort")
    }
}

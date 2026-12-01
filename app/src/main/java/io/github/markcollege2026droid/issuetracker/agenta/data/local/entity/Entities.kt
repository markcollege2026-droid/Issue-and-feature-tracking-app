package io.github.markcollege2026droid.issuetracker.agenta.data.local.entity

import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import java.util.UUID

@Entity(tableName = "users")
data class UserEntity(
    @PrimaryKey val githubId: Long,
    val username: String,
    val avatarUrl: String?,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "repositories",
    primaryKeys = ["githubRepoId", "accountGithubId"],
    indices = [Index("accountGithubId")]
)
data class RepositoryEntity(
    val githubRepoId: Long,
    val accountGithubId: Long,
    val owner: String,
    val name: String,
    val fullName: String,
    val description: String?,
    val isPrivate: Boolean,
    val primaryLanguage: String?,
    val htmlUrl: String,
    val openIssuesCount: Int,
    val updatedAt: Long,
    val lastSyncedAt: Long = 0L,
    val syncStatus: RepoSyncStatus = RepoSyncStatus.IDLE,
    val lastSyncError: String? = null
)

data class RepositoryWithCounts(
    @Embedded val repository: RepositoryEntity,
    val featureCount: Int,
    val removalCount: Int,
    val heavyBugCount: Int
) {
    val totalTrackedCount: Int get() = featureCount + removalCount + heavyBugCount
}

@Entity(
    tableName = "categories",
    indices = [Index("repositoryId"), Index("accountGithubId")]
)
data class CategoryEntity(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val repositoryId: Long,
    val accountGithubId: Long,
    val name: String,
    val featureType: FeatureDifficulty = FeatureDifficulty.SIMPLE,
    val sortOrder: Int = 0,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "features",
    indices = [Index("repositoryId"), Index("categoryId"), Index("accountGithubId")]
)
data class FeatureEntity(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val repositoryId: Long,
    val accountGithubId: Long,
    val title: String,
    val description: String = "",
    val difficulty: FeatureDifficulty = FeatureDifficulty.SIMPLE,
    val categoryId: String,
    val status: FeatureStatus = FeatureStatus.IDEA,
    val priority: Priority = Priority.MEDIUM,
    val estimatedEffort: String = "",
    val targetVersion: String = "",
    val linkedIssueOrPr: String = "",
    val notes: String = "",
    val acceptanceCriteria: String = "",
    val problemOrGoal: String = "",
    val proposedApproach: String = "",
    val affectedAreas: String = "",
    val dependencies: String = "",
    val isArchived: Boolean = false,
    val sortOrder: Int = 0,
    val syncState: SyncState = SyncState.LOCAL_ONLY,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "removal_items",
    indices = [Index("repositoryId"), Index("accountGithubId")]
)
data class RemovalItemEntity(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val repositoryId: Long,
    val accountGithubId: Long,
    val title: String,
    val description: String = "",
    val reason: String = "",
    val risk: RemovalRisk = RemovalRisk.MEDIUM,
    val status: RemovalStatus = RemovalStatus.PROPOSED,
    val affectedComponent: String = "",
    val replacementBehavior: String = "",
    val linkedIssueOrPr: String = "",
    val notes: String = "",
    val isArchived: Boolean = false,
    val syncState: SyncState = SyncState.LOCAL_ONLY,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "heavy_bugs",
    indices = [
        Index("repositoryId"),
        Index("accountGithubId"),
        Index(value = ["repositoryId", "accountGithubId", "githubIssueId"], unique = true)
    ]
)
data class HeavyBugEntity(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val repositoryId: Long,
    val accountGithubId: Long,
    val githubIssueId: Long? = null,
    val githubIssueNumber: Int? = null,
    val githubHtmlUrl: String? = null,
    val title: String,
    val description: String = "",
    val githubState: String = "open",
    val labelsCsv: String = "",
    val assignee: String? = null,
    val milestone: String? = null,
    val severity: BugSeverity = BugSeverity.HIGH,
    val status: BugStatus = BugStatus.OPEN,
    val isHeavyBug: Boolean = true,
    val reproductionSteps: String = "",
    val impactNotes: String = "",
    val notes: String = "",
    val syncState: SyncState = SyncState.LOCAL_ONLY,
    val pendingGithubCreate: Boolean = false,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
) {
    val labels: List<String>
        get() = labelsCsv.split(",").map { it.trim() }.filter { it.isNotEmpty() }
}

@Entity(
    tableName = "item_links",
    indices = [Index("repositoryId"), Index("sourceItemId")]
)
data class ItemLinkEntity(
    @PrimaryKey val id: String = UUID.randomUUID().toString(),
    val repositoryId: Long,
    val sourceItemId: String,
    val sourceType: LinkItemType,
    val targetRef: String,
    val targetType: LinkItemType,
    val relationshipType: RelationshipType = RelationshipType.RELATES_TO,
    val createdAt: Long = System.currentTimeMillis()
)

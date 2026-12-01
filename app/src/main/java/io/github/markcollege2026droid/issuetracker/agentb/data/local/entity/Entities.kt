package io.github.markcollege2026droid.issuetracker.agentb.data.local.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.BugSeverity
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.CategoryFeatureType
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.FeatureDifficulty
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.FeatureStatus
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.IssueState
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.Priority
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.RemovalRisk
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.RemovalStatus
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.RepoSyncStatus
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.SyncState
import java.util.UUID

@Entity(tableName = "users")
data class UserEntity(
    @PrimaryKey
    val githubId: Long,
    val username: String,
    val displayName: String? = null,
    val avatarUrl: String? = null,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "repositories",
    indices = [
        Index(value = ["accountGithubId"]),
        Index(value = ["owner", "name"])
    ]
)
data class RepositoryEntity(
    @PrimaryKey
    val githubRepoId: Long,
    val accountGithubId: Long,
    val owner: String,
    val name: String,
    val description: String? = null,
    val isPrivate: Boolean = false,
    val language: String? = null,
    val htmlUrl: String,
    val openIssuesCount: Int = 0,
    val remoteUpdatedAt: Long = 0L,
    val lastSyncedAt: Long? = null,
    val syncStatus: RepoSyncStatus = RepoSyncStatus.IDLE,
    val lastSyncError: String? = null
)

@Entity(
    tableName = "categories",
    indices = [Index(value = ["repositoryId"])]
)
data class CategoryEntity(
    @PrimaryKey
    val id: String = UUID.randomUUID().toString(),
    val repositoryId: Long,
    val name: String,
    val featureType: CategoryFeatureType = CategoryFeatureType.BOTH,
    val sortOrder: Int = 0,
    val createdAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "features",
    foreignKeys = [
        ForeignKey(
            entity = CategoryEntity::class,
            parentColumns = ["id"],
            childColumns = ["categoryId"],
            onDelete = ForeignKey.RESTRICT
        )
    ],
    indices = [
        Index(value = ["repositoryId"]),
        Index(value = ["categoryId"])
    ]
)
data class FeatureEntity(
    @PrimaryKey
    val id: String = UUID.randomUUID().toString(),
    val repositoryId: Long,
    val categoryId: String,
    val title: String,
    val description: String = "",
    val difficulty: FeatureDifficulty = FeatureDifficulty.SIMPLE,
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
    val sortOrder: Int = 0,
    val isArchived: Boolean = false,
    val syncState: SyncState = SyncState.LOCAL_ONLY,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "removal_items",
    indices = [Index(value = ["repositoryId"])]
)
data class RemovalItemEntity(
    @PrimaryKey
    val id: String = UUID.randomUUID().toString(),
    val repositoryId: Long,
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
        Index(value = ["repositoryId"]),
        Index(value = ["repositoryId", "githubIssueId"], unique = true)
    ]
)
data class HeavyBugEntity(
    @PrimaryKey
    val id: String = UUID.randomUUID().toString(),
    val repositoryId: Long,
    val githubIssueId: Long? = null,
    val issueNumber: Int? = null,
    val title: String,
    val description: String = "",
    val githubUrl: String? = null,
    val status: IssueState = IssueState.OPEN,
    val labelsCsv: String = "",
    val assignee: String? = null,
    val milestone: String? = null,
    val isHeavyBug: Boolean = true,
    val severity: BugSeverity = BugSeverity.HIGH,
    val reproductionSteps: String = "",
    val impactNotes: String = "",
    val notes: String = "",
    val syncState: SyncState = SyncState.LOCAL_ONLY,
    val remoteUpdatedAt: Long? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

@Entity(
    tableName = "item_links",
    indices = [
        Index(value = ["repositoryId"]),
        Index(value = ["sourceItemId"])
    ]
)
data class ItemLinkEntity(
    @PrimaryKey
    val id: String = UUID.randomUUID().toString(),
    val repositoryId: Long,
    val sourceItemId: String,
    val sourceItemType: String,
    val targetIdentifier: String,
    val relationshipType: String,
    val createdAt: Long = System.currentTimeMillis()
)

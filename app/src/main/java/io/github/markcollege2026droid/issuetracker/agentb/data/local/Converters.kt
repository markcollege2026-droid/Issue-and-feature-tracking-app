package io.github.markcollege2026droid.issuetracker.agentb.data.local

import androidx.room.TypeConverter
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

class Converters {
    @TypeConverter fun fromFeatureDifficulty(v: FeatureDifficulty): String = v.name
    @TypeConverter fun toFeatureDifficulty(v: String): FeatureDifficulty = FeatureDifficulty.valueOf(v)

    @TypeConverter fun fromFeatureStatus(v: FeatureStatus): String = v.name
    @TypeConverter fun toFeatureStatus(v: String): FeatureStatus = FeatureStatus.valueOf(v)

    @TypeConverter fun fromPriority(v: Priority): String = v.name
    @TypeConverter fun toPriority(v: String): Priority = Priority.valueOf(v)

    @TypeConverter fun fromRemovalRisk(v: RemovalRisk): String = v.name
    @TypeConverter fun toRemovalRisk(v: String): RemovalRisk = RemovalRisk.valueOf(v)

    @TypeConverter fun fromRemovalStatus(v: RemovalStatus): String = v.name
    @TypeConverter fun toRemovalStatus(v: String): RemovalStatus = RemovalStatus.valueOf(v)

    @TypeConverter fun fromBugSeverity(v: BugSeverity): String = v.name
    @TypeConverter fun toBugSeverity(v: String): BugSeverity = BugSeverity.valueOf(v)

    @TypeConverter fun fromIssueState(v: IssueState): String = v.name
    @TypeConverter fun toIssueState(v: String): IssueState = IssueState.valueOf(v)

    @TypeConverter fun fromSyncState(v: SyncState): String = v.name
    @TypeConverter fun toSyncState(v: String): SyncState = SyncState.valueOf(v)

    @TypeConverter fun fromRepoSyncStatus(v: RepoSyncStatus): String = v.name
    @TypeConverter fun toRepoSyncStatus(v: String): RepoSyncStatus = RepoSyncStatus.valueOf(v)

    @TypeConverter fun fromCategoryFeatureType(v: CategoryFeatureType): String = v.name
    @TypeConverter fun toCategoryFeatureType(v: String): CategoryFeatureType = CategoryFeatureType.valueOf(v)
}

package io.github.markcollege2026droid.issuetracker.agenta.data.local

import androidx.room.TypeConverter
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.BugSeverity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.BugStatus
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.FeatureDifficulty
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.FeatureStatus
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.LinkItemType
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.Priority
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RelationshipType
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RemovalRisk
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RemovalStatus
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RepoSyncStatus
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.SyncState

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

    @TypeConverter fun fromBugStatus(v: BugStatus): String = v.name
    @TypeConverter fun toBugStatus(v: String): BugStatus = BugStatus.valueOf(v)

    @TypeConverter fun fromSyncState(v: SyncState): String = v.name
    @TypeConverter fun toSyncState(v: String): SyncState = SyncState.valueOf(v)

    @TypeConverter fun fromRepoSyncStatus(v: RepoSyncStatus): String = v.name
    @TypeConverter fun toRepoSyncStatus(v: String): RepoSyncStatus = RepoSyncStatus.valueOf(v)

    @TypeConverter fun fromLinkItemType(v: LinkItemType): String = v.name
    @TypeConverter fun toLinkItemType(v: String): LinkItemType = LinkItemType.valueOf(v)

    @TypeConverter fun fromRelationshipType(v: RelationshipType): String = v.name
    @TypeConverter fun toRelationshipType(v: String): RelationshipType = RelationshipType.valueOf(v)
}

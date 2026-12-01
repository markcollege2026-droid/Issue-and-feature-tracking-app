package io.github.markcollege2026droid.issuetracker.agenta.data.local.entity

enum class FeatureDifficulty(val label: String) {
    SIMPLE("Simple"),
    HARD("Hard")
}

enum class FeatureStatus(val label: String) {
    IDEA("Idea"),
    PLANNED("Planned"),
    IN_PROGRESS("In Progress"),
    BLOCKED("Blocked"),
    DONE("Done"),
    REMOVED("Removed")
}

enum class Priority(val label: String) {
    LOW("Low"),
    MEDIUM("Medium"),
    HIGH("High"),
    CRITICAL("Critical")
}

enum class RemovalRisk(val label: String) {
    LOW("Low"),
    MEDIUM("Medium"),
    HIGH("High")
}

enum class RemovalStatus(val label: String) {
    PROPOSED("Proposed"),
    APPROVED("Approved"),
    IN_PROGRESS("In Progress"),
    REMOVED("Removed"),
    CANCELLED("Cancelled")
}

enum class BugSeverity(val label: String) {
    CRITICAL("Critical"),
    HIGH("High"),
    MEDIUM("Medium"),
    LOW("Low")
}

enum class BugStatus(val label: String) {
    OPEN("Open"),
    INVESTIGATING("Investigating"),
    IN_PROGRESS("In Progress"),
    RESOLVED("Resolved"),
    CLOSED("Closed")
}

enum class SyncState(val label: String) {
    IMPORTED("Imported from GitHub"),
    LOCAL_ONLY("Local Only"),
    LOCALLY_MODIFIED("Locally Modified"),
    PENDING_UPLOAD("Pending Upload"),
    SYNCED("Synced")
}

enum class RepoSyncStatus(val label: String) {
    IDLE("Idle"),
    SYNCING("Syncing"),
    SYNCED("Synced"),
    OFFLINE("Offline"),
    ERROR("Sync Error")
}

enum class LinkItemType {
    FEATURE,
    REMOVAL,
    HEAVY_BUG,
    GITHUB_URL
}

enum class RelationshipType(val label: String) {
    BLOCKS("Blocks"),
    DEPENDS_ON("Depends On"),
    RELATES_TO("Relates To"),
    REPLACES("Replaces"),
    FIXED_BY("Fixed By")
}

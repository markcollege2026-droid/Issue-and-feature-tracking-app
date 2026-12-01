package io.github.markcollege2026droid.issuetracker.agentb.domain.model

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

enum class IssueState(val label: String) {
    OPEN("Open"),
    CLOSED("Closed")
}

enum class SyncState(val label: String) {
    IMPORTED("Imported"),
    LOCAL_ONLY("Local Only"),
    LOCALLY_MODIFIED("Locally Modified"),
    PENDING_UPLOAD("Pending Upload"),
    SYNCED("Synced")
}

enum class RepoSyncStatus(val label: String) {
    IDLE("Not Synced"),
    SYNCING("Syncing"),
    SYNCED("Synced"),
    OFFLINE("Offline"),
    ERROR("Sync Error")
}

enum class CategoryFeatureType(val label: String) {
    SIMPLE("Simple"),
    HARD("Hard"),
    BOTH("All")
}

enum class ThemeMode(val label: String) {
    SYSTEM("System"),
    LIGHT("Light"),
    DARK("Dark")
}

package io.github.markcollege2026droid.issuetracker.agentb.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Architecture
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.BugSeverity
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.FeatureDifficulty
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.Priority
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.RemovalRisk
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.RepoSyncStatus
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.SyncState
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
    .withZone(ZoneId.systemDefault())

fun formatTimestamp(epochMillis: Long?): String {
    if (epochMillis == null || epochMillis <= 0L) return "Never"
    return DATE_FORMATTER.format(Instant.ofEpochMilli(epochMillis))
}

@Composable
fun DifficultyBadge(difficulty: FeatureDifficulty, modifier: Modifier = Modifier) {
    val (icon, container, content) = when (difficulty) {
        FeatureDifficulty.SIMPLE -> Triple(
            Icons.Default.Bolt,
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer
        )
        FeatureDifficulty.HARD -> Triple(
            Icons.Default.Architecture,
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer
        )
    }
    BadgePill(text = difficulty.label, icon = icon, containerColor = container, contentColor = content, modifier = modifier)
}

@Composable
fun SeverityBadge(severity: BugSeverity, modifier: Modifier = Modifier) {
    val (container, content) = when (severity) {
        BugSeverity.CRITICAL -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        BugSeverity.HIGH -> Color(0xFFFFE0B2) to Color(0xFF4E2600)
        BugSeverity.MEDIUM -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
        BugSeverity.LOW -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }
    BadgePill(text = severity.label, icon = null, containerColor = container, contentColor = content, modifier = modifier)
}

@Composable
fun PriorityBadge(priority: Priority, modifier: Modifier = Modifier) {
    val (container, content) = when (priority) {
        Priority.CRITICAL -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        Priority.HIGH -> Color(0xFFFFE0B2) to Color(0xFF4E2600)
        Priority.MEDIUM -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
        Priority.LOW -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }
    BadgePill(text = priority.label, icon = null, containerColor = container, contentColor = content, modifier = modifier)
}

@Composable
fun RiskBadge(risk: RemovalRisk, modifier: Modifier = Modifier) {
    val (container, content) = when (risk) {
        RemovalRisk.HIGH -> MaterialTheme.colorScheme.errorContainer to MaterialTheme.colorScheme.onErrorContainer
        RemovalRisk.MEDIUM -> Color(0xFFFFE0B2) to Color(0xFF4E2600)
        RemovalRisk.LOW -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
    }
    BadgePill(text = "Risk: ${risk.label}", icon = null, containerColor = container, contentColor = content, modifier = modifier)
}

@Composable
fun SyncStateBadge(syncState: SyncState, modifier: Modifier = Modifier) {
    val icon = when (syncState) {
        SyncState.IMPORTED, SyncState.SYNCED -> Icons.Default.CloudDone
        SyncState.LOCAL_ONLY -> Icons.Default.CloudOff
        SyncState.LOCALLY_MODIFIED -> Icons.Default.EditNote
        SyncState.PENDING_UPLOAD -> Icons.Default.CloudUpload
    }
    BadgePill(
        text = syncState.label,
        icon = icon,
        containerColor = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier
    )
}

@Composable
fun RepoSyncBadge(status: RepoSyncStatus, modifier: Modifier = Modifier) {
    val (icon, container, content) = when (status) {
        RepoSyncStatus.SYNCED -> Triple(Icons.Default.CloudDone, MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.onSecondaryContainer)
        RepoSyncStatus.SYNCING -> Triple(Icons.Default.Sync, MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.onPrimaryContainer)
        RepoSyncStatus.OFFLINE -> Triple(Icons.Default.CloudOff, MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant)
        RepoSyncStatus.ERROR -> Triple(Icons.Default.ErrorOutline, MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.onErrorContainer)
        RepoSyncStatus.IDLE -> Triple(Icons.Default.Sync, MaterialTheme.colorScheme.surfaceVariant, MaterialTheme.colorScheme.onSurfaceVariant)
    }
    BadgePill(text = status.label, icon = icon, containerColor = container, contentColor = content, modifier = modifier)
}

@Composable
fun BadgePill(
    text: String,
    icon: ImageVector?,
    containerColor: Color,
    contentColor: Color,
    modifier: Modifier = Modifier
) {
    Surface(
        color = containerColor,
        contentColor = contentColor,
        shape = RoundedCornerShape(8.dp),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center
        ) {
            if (icon != null) {
                Icon(imageVector = icon, contentDescription = null, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
            }
            Text(text = text, style = MaterialTheme.typography.labelSmall)
        }
    }
}

package dev.repositorytracker

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream

/**
 * Compact device-sync section for Workspace settings. File selection and sharing live here; the
 * merge engine only ever sees validated package data through [LedgerViewModel].
 */
@Composable
fun DeviceSyncSection(vm: LedgerViewModel, user: User) {
    val status by vm.deviceStatus.collectAsStateWithLifecycle()
    val conflicts by vm.deviceConflicts.collectAsStateWithLifecycle()
    val preview by vm.deviceSyncPreview.collectAsStateWithLifecycle()
    val busy by vm.deviceSyncBusy.collectAsStateWithLifecycle()
    val error by vm.deviceSyncError.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pendingExport by remember { mutableStateOf<ExportedSyncPackage?>(null) }

    val createDocument = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val exported = pendingExport
        pendingExport = null
        if (uri != null && exported != null) {
            scope.launch(Dispatchers.IO) {
                try {
                    context.contentResolver.openOutputStream(uri)?.use { it.write(exported.json.toByteArray(Charsets.UTF_8)) }
                        ?: throw IllegalStateException("The selected location could not be written.")
                    vm.recordDeviceExport(exported.pkg.packageId)
                    vm.messages.tryEmit("Sync package saved. Transfer it to your other device, then import it there.")
                } catch (e: Exception) {
                    vm.messages.tryEmit("The sync package could not be saved. Try another location.")
                }
            }
        }
    }
    val openDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            scope.launch(Dispatchers.IO) {
                try {
                    val bytes = context.contentResolver.openInputStream(uri)?.use { readLimited(it, SYNC_MAX_PACKAGE_BYTES) }
                        ?: throw IllegalStateException("The selected package could not be opened.")
                    vm.prepareDeviceImport(bytes)
                } catch (e: Exception) {
                    vm.messages.tryEmit((e as? SyncRejectException)?.message ?: "The selected package could not be opened.")
                }
            }
        }
    }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        HorizontalDivider()
        Text("Device sync", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        if (user.id == SAMPLE) {
            Text("Connect a GitHub account to transfer this workspace between devices. Sample data stays on this device.",
                style = MaterialTheme.typography.bodySmall)
        } else {
            Text("Exchange this workspace with another device by exporting a sync package and importing it there. " +
                "Sign-in method does not affect sync; your GitHub account and repositories are matched by their immutable IDs.",
                style = MaterialTheme.typography.bodySmall)
            if (status.deviceId.isNotBlank()) Text("This device: ${status.deviceId.take(8)}…", style = MaterialTheme.typography.bodySmall)
            Text("Last saved or shared: ${if (status.lastExportAt > 0) date(status.lastExportAt) else "not yet"}", style = MaterialTheme.typography.bodySmall)
            Text("Last import: ${if (status.lastImportAt > 0) date(status.lastImportAt) else "not yet"}", style = MaterialTheme.typography.bodySmall)
            Text(if (status.knownDeviceIds.isEmpty()) "No other devices have sent packages yet."
                else "Known devices: ${status.knownDeviceIds.joinToString { it.take(8) }}", style = MaterialTheme.typography.bodySmall)
            Text("Unresolved conflicts: ${status.openConflictCount}", style = MaterialTheme.typography.bodySmall)
            status.lastRejection?.let { rejection ->
                Text("Last rejected package (${date(status.lastRejectedAt)}): $rejection",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            error?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    scope.launch {
                        pendingExport = vm.createDeviceExport()
                        pendingExport?.let { createDocument.launch(it.fileName) }
                    }
                }, enabled = !busy) { Text("Export package") }
                OutlinedButton(onClick = {
                    scope.launch {
                        val exported = vm.createDeviceExport() ?: return@launch
                        withContext(Dispatchers.IO) {
                            try {
                                val directory = File(context.cacheDir, "exports").apply { mkdirs() }
                                val file = File(directory, exported.fileName)
                                file.writeText(exported.json, Charsets.UTF_8)
                                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                                val send = Intent(Intent.ACTION_SEND).apply {
                                    type = "application/json"
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    putExtra(Intent.EXTRA_SUBJECT, exported.fileName)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(Intent.createChooser(send, "Share sync package"))
                                vm.recordDeviceExport(exported.pkg.packageId)
                            } catch (e: Exception) {
                                vm.messages.tryEmit("The sync package could not be shared. Try Export package instead.")
                            }
                        }
                    }
                }, enabled = !busy) { Text("Share package") }
            }
            OutlinedButton(onClick = {
                openDocument.launch(arrayOf("application/json", "text/plain", "*/*"))
            }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Import sync package") }

            if (conflicts.isNotEmpty()) {
                Text("Conflicts to review", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text("Both versions are preserved. Choose one; the other stays in conflict history.",
                    style = MaterialTheme.typography.bodySmall)
                conflicts.forEach { conflict ->
                    OutlinedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(conflictTitle(conflict), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                            Text("This device: ${conflictSummary(conflict.recordType, conflict.localPayloadJson, conflict.localDeleted)}",
                                style = MaterialTheme.typography.bodySmall)
                            Text("Imported: ${conflictSummary(conflict.recordType, conflict.remotePayloadJson, conflict.remoteDeleted)}",
                                style = MaterialTheme.typography.bodySmall)
                            Text("This device: ${conflictTime(conflict.localModifiedAt)} · Imported: ${conflictTime(conflict.remoteModifiedAt)}",
                                style = MaterialTheme.typography.bodySmall)
                            conflictDifferences(conflict.localPayloadJson, conflict.remotePayloadJson).forEach { difference ->
                                Text(difference, style = MaterialTheme.typography.bodySmall)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { vm.resolveDeviceConflict(conflict.id, true) }, enabled = !busy) {
                                    Text("Keep this device's")
                                }
                                Button(onClick = { vm.resolveDeviceConflict(conflict.id, false) }, enabled = !busy) {
                                    Text("Use imported")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    preview?.let { (pkg, plan) ->
        AlertDialog(
            onDismissRequest = vm::dismissDeviceImport,
            title = { Text("Import sync package?") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("From device ${pkg.sourceDeviceId.take(8)} · created ${date(pkg.createdAt)}")
                    Text("GitHub user ID ${pkg.gitHubUserId}")
                    val repoText = pkg.repositories.joinToString { ref ->
                        listOf(ref.owner, ref.name).filter { it.isNotBlank() }.joinToString("/")
                            .ifBlank { "Repository ${ref.repoId}" }
                    }
                    if (repoText.isNotBlank()) Text("Repositories: $repoText")
                    if (plan.duplicatePackage) {
                        Text("This package was already imported. Importing it again will not change anything.",
                            fontWeight = FontWeight.SemiBold)
                    } else {
                        Text("New records: ${plan.additions.size}")
                        Text("Updated records: ${plan.updates.size}")
                        Text("Deletions: ${plan.deletionCount}")
                        Text("Conflicts: ${plan.conflicts.size}")
                        Text("Skipped or duplicate records: ${plan.skipped.size}")
                        Text("Dependency problems: ${plan.problems.size}")
                        plan.problems.take(10).forEach { problem -> Text("• ${problem.message}", style = MaterialTheme.typography.bodySmall) }
                        plan.warnings.forEach { warning ->
                            Text(warning, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                        Text("Nothing changes until you confirm. Records are merged; this workspace is never replaced wholesale.",
                            style = MaterialTheme.typography.bodySmall)
                        Text("Integrity hashes detect accidental corruption only. They do not prove who created this package, so only import packages from your own devices.",
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                if (plan.duplicatePackage) {
                    Button(onClick = vm::dismissDeviceImport) { Text("Close") }
                } else {
                    Button(onClick = vm::confirmDeviceImport, enabled = !busy) { Text(if (busy) "Importing…" else "Import and merge") }
                }
            },
            dismissButton = {
                if (!plan.duplicatePackage) TextButton(onClick = vm::dismissDeviceImport, enabled = !busy) { Text("Cancel") }
            }
        )
    }
}

internal fun readLimited(input: InputStream, limit: Int): ByteArray {
    require(limit >= 0)
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (output.size() < limit) {
        val read = input.read(buffer, 0, minOf(buffer.size, limit - output.size()))
        if (read < 0) return output.toByteArray()
        if (read == 0) {
            val byte = input.read()
            if (byte < 0) return output.toByteArray()
            output.write(byte)
        } else output.write(buffer, 0, read)
    }
    if (input.read() != -1) throw SyncRejectException("This sync package is too large to import safely.")
    return output.toByteArray()
}

private fun conflictTitle(conflict: SyncConflict): String {
    val title = conflictSummary(conflict.recordType, conflict.localPayloadJson, false)
        .ifBlank { conflictSummary(conflict.recordType, conflict.remotePayloadJson, false) }
    val label = when (conflict.recordType) {
        SYNC_CATEGORY -> "Category"
        SYNC_BUG -> "Bug"
        else -> "Feature"
    }
    return if (title.isBlank() || title == "Deleted") "$label conflict" else "$label: $title"
}

private fun conflictSummary(recordType: String, payloadJson: String?, deleted: Boolean): String {
    if (deleted) return "Deleted"
    if (payloadJson.isNullOrBlank()) return "—"
    return runCatching {
        when (recordType) {
            SYNC_CATEGORY -> decodeCategoryPayloadJson(payloadJson).name
            SYNC_BUG -> decodeBugPayloadJson(payloadJson).let { "${it.title} · ${it.severity} · ${it.status}" }
            else -> decodeFeaturePayloadJson(payloadJson).let { "${it.title} · ${it.status}" }
        }
    }.getOrDefault("Record contents unavailable")
}

private fun conflictTime(value: Long): String = if (value > 0) date(value) else "time unknown"

/** Present changed fields from the immutable conflict snapshots, never log private notes. */
internal fun conflictDifferences(localJson: String?, remoteJson: String?): List<String> {
    if (localJson == null || remoteJson == null) return emptyList()
    val local = runCatching { syncJson.parseToJsonElement(localJson).jsonObject }.getOrNull() ?: return emptyList()
    val remote = runCatching { syncJson.parseToJsonElement(remoteJson).jsonObject }.getOrNull() ?: return emptyList()
    fun display(value: kotlinx.serialization.json.JsonElement?): String {
        val text = (value as? JsonPrimitive)?.content ?: value?.toString() ?: "—"
        return if (text.length <= 10000) text else text.take(10000) + "… (truncated)"
    }
    return (local.keys + remote.keys).sorted().filter { local[it] != remote[it] }
        .map { key -> "$key\nThis device: ${display(local[key])}\nImported: ${display(remote[key])}" }
}

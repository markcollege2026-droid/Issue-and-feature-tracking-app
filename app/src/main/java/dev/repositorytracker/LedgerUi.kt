@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.repositorytracker

import android.content.ActivityNotFoundException
import android.app.Activity
import android.net.Uri
import android.content.ClipData
import android.content.ClipboardManager
import android.os.PersistableBundle
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.text.DateFormat
import java.util.Date

@Composable
fun LedgerApp(vm: LedgerViewModel) {
    val data by vm.workspace.collectAsStateWithLifecycle()
    val prefs by vm.preferences.collectAsStateWithLifecycle()
    val ready by vm.ready.collectAsStateWithLifecycle()
    val online by vm.online.collectAsStateWithLifecycle()
    val selection by vm.repoId.collectAsStateWithLifecycle()
    val selectionOwner by vm.repoOwner.collectAsStateWithLifecycle()
    val sync by vm.sync.collectAsStateWithLifecycle()
    val readAuth by vm.readAuth.collectAsStateWithLifecycle()
    val writeAuth by vm.writeAuth.collectAsStateWithLifecycle()
    val authMethod by vm.authMethod.collectAsStateWithLifecycle()
    val patAccount by vm.patAccount.collectAsStateWithLifecycle()
    var patSetup by rememberSaveable { mutableStateOf(false) }
    var patWrite by rememberSaveable { mutableStateOf(false) }
    val device by vm.code.collectAsStateWithLifecycle()
    val busy by vm.authBusy.collectAsStateWithLifecycle()
    val browserWaiting by vm.browserWaiting.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val syncUi by vm.deviceSync.collectAsStateWithLifecycle()
    val conflicts by vm.syncConflicts.collectAsStateWithLifecycle()
    var exportRaw by remember { mutableStateOf<String?>(null) }
    var handledLaunch by rememberSaveable { mutableStateOf(false) }
    val createSyncDocument = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        val raw = exportRaw
        exportRaw = null
        if (uri != null && raw != null) scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri, "wt")?.bufferedWriter(Charsets.UTF_8)?.use { it.write(raw) }
                        ?: throw UserError("Could not open the selected location for writing.")
                }
                vm.completeSyncExport()
                val share = Intent(Intent.ACTION_SEND).apply {
                    type = "application/json"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newUri(context.contentResolver, "Repo Ledger sync package", uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                context.startActivity(Intent.createChooser(share, "Share sync package"))
            } catch (e: Exception) { vm.setDeviceSyncError(userMessage(e)) }
        }
    }
    val openSyncDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            try {
                val raw = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        val output = ByteArrayOutputStream()
                        val buffer = ByteArray(16 * 1024)
                        var total = 0
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            total += count
                            if (total > SyncPackageCodec.MAX_PACKAGE_BYTES) throw UserError("This sync package is larger than the 8 MB safety limit.")
                            output.write(buffer, 0, count)
                        }
                        output.toString(Charsets.UTF_8.name())
                    } ?: throw UserError("Could not read the selected sync package.")
                }
                vm.previewSyncPackage(raw)
            } catch (e: Exception) { vm.setDeviceSyncError(userMessage(e)) }
        }
    }
    val error by vm.authError.collectAsStateWithLifecycle()
    val matching = data.user?.id == prefs.active && data.user != null
    val repo = data.repos.firstOrNull { it.id == selection }.takeIf { matching && selectionOwner == prefs.active }
    var settingsOpen by rememberSaveable { mutableStateOf(false) }
    var connectionSetup by rememberSaveable { mutableStateOf<Boolean?>(null) }
    fun beginConnection(write: Boolean = false) {
        settingsOpen = false
        if (vm.browserReady) vm.authenticateInBrowser(write) { url ->
            try { CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(context, url.toUri()) }
            catch (_: ActivityNotFoundException) { throw UserError("No browser is available. Install a browser and try again.") }
        } else if (prefs.githubClient(write).isBlank()) connectionSetup = write
        else vm.authenticate(write)
    }
    val externalSyncUri = remember(context) {
        val activityIntent = (context as? Activity)?.intent
        activityIntent?.data ?: activityIntent?.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            ?: activityIntent?.clipData?.getItemAt(0)?.uri
    }
    LaunchedEffect(externalSyncUri) {
        if (!handledLaunch) {
            handledLaunch = true
            if (externalSyncUri != null) {
                try {
                    val raw = withContext(Dispatchers.IO) {
                        context.contentResolver.openInputStream(externalSyncUri)?.use { input ->
                            val output = ByteArrayOutputStream(); val buffer = ByteArray(16 * 1024); var total = 0
                            while (true) { val count = input.read(buffer); if (count < 0) break; total += count
                                if (total > SyncPackageCodec.MAX_PACKAGE_BYTES) throw UserError("This sync package is larger than the 8 MB safety limit.")
                                output.write(buffer, 0, count) }
                            output.toString(Charsets.UTF_8.name())
                        } ?: throw UserError("Could not read the shared sync package.")
                    }
                    vm.previewSyncPackage(raw)
                } catch (e: Exception) { vm.setDeviceSyncError(userMessage(e)) }
            }
        }
    }
    LaunchedEffect(settingsOpen, prefs.active) { if (settingsOpen && prefs.active != null && prefs.active != SAMPLE) vm.loadDeviceSyncStatus() }
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(vm) { vm.messages.collect { snack.showSnackbar(it) } }
    BackHandler(repo != null && !settingsOpen) { vm.back() }
    Scaffold(containerColor = MaterialTheme.colorScheme.background, snackbarHost = { SnackbarHost(snack) }) { outer ->
        Box(Modifier.fillMaxSize().padding(outer), contentAlignment = Alignment.TopCenter) {
            when {
                !ready || prefs.active != null && !matching -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
                !matching -> Welcome(online, busy, { beginConnection() }, { patSetup = true }, vm::sample)
                repo == null -> key(prefs.active) {
                    Home(data, sync, online, readAuth, { settingsOpen = true }, { vm.refresh() }, vm::open) { beginConnection() }
                }
                else -> key(repo.key) { RepositoryScreen(vm, repo, data, prefs, online, readAuth, writeAuth, sync) { beginConnection() } }
            }
        }
    }
    if (settingsOpen && matching) ModalBottomSheet(onDismissRequest = { settingsOpen = false }) {
        val user = data.user ?: return@ModalBottomSheet
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Heading("Workspace settings")
            Text(if (user.id == SAMPLE) "Sample workspace · local only" else "Signed in as @${user.username}")
            if (user.id != SAMPLE) {
                HorizontalDivider()
                Text("Device Sync", style = MaterialTheme.typography.titleMedium)
                Text("Transfer this account’s local workspace between devices. GitHub authentication stays on this device and is never included.", style = MaterialTheme.typography.bodySmall)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        scope.launch {
                            try {
                                val raw = vm.exportSyncPackage()
                                exportRaw = raw
                                val packageId = SyncPackageCodec.decode(raw).packageId.take(8)
                                val stamp = DateFormat.getDateInstance(DateFormat.SHORT).format(Date()).replace('/', '-')
                                createSyncDocument.launch("Repo-Ledger-sync-$stamp-$packageId.json")
                            } catch (e: Exception) { vm.setDeviceSyncError(userMessage(e)) }
                        }
                    }, enabled = !syncUi.busy) { Text("Export package") }
                    OutlinedButton(onClick = { openSyncDocument.launch(arrayOf("application/json", "application/octet-stream", "text/plain")) }, enabled = !syncUi.busy) {
                        Text("Import package")
                    }
                }
                syncUi.status?.let { status ->
                    Text("Last export: ${date(status.lastExportAt)} · last import: ${date(status.lastImportAt)}", style = MaterialTheme.typography.bodySmall)
                    Text("Known source devices: ${status.knownDevices.size} · unresolved conflicts: ${status.unresolvedConflicts}", style = MaterialTheme.typography.bodySmall)
                }
                if (syncUi.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                syncUi.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                syncUi.result?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                conflicts.forEach { conflict ->
                    OutlinedCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("Conflict · ${conflict.recordType} ${conflict.recordId}", style = MaterialTheme.typography.titleSmall)
                            Text("Local version · revision ${conflict.localRevision} · ${date(conflict.localModifiedAt)} · ${conflict.localDeviceId.take(8)}", fontWeight = FontWeight.SemiBold)
                            Text(conflict.localPayload?.take(1200) ?: "[Deleted]", style = MaterialTheme.typography.bodySmall, maxLines = 6, overflow = TextOverflow.Ellipsis)
                            Text("Imported version · revision ${conflict.incomingRevision} · ${date(conflict.incomingModifiedAt)} · ${conflict.incomingDeviceId.take(8)}", fontWeight = FontWeight.SemiBold)
                            Text(conflict.incomingPayload?.take(1200) ?: "[Deleted]", style = MaterialTheme.typography.bodySmall, maxLines = 6, overflow = TextOverflow.Ellipsis)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(onClick = { vm.resolveSyncConflict(conflict.id, false) }) { Text("Keep local") }
                                TextButton(onClick = { vm.resolveSyncConflict(conflict.id, true) }) { Text("Use imported") }
                            }
                            Text("The losing version is retained in conflict history.", style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                Text(authMethod?.label ?: "Not connected · local data available")
                SwitchRow("Automatic GitHub refresh", "Refresh repositories and opened issue lists in the background.", prefs.auto, vm::toggleAuto)
                SwitchRow("Include pull requests", "Show pull requests in the imported issue list.", prefs.pulls, vm::togglePulls)
                HorizontalDivider()
                Text("GitHub issue creation", style = MaterialTheme.typography.titleMedium)
                if (authMethod == AuthMethod.PAT) {
                    Text(if (writeAuth) "Issue creation enabled locally. GitHub checks Issues write access for each repository." else "Read connection · issue creation disabled locally.")
                    if (writeAuth) OutlinedButton(onClick = { vm.signOut(true) }) { Text("Disable issue creation") }
                    else OutlinedButton(onClick = { patWrite = true }, enabled = readAuth) { Text("Enable issue creation") }
                } else {
                    Text(if (writeAuth) "On. Publishing always requires confirmation." else "Off. Requires a separate GitHub App with issue-write access.")
                    if (writeAuth) OutlinedButton(onClick = { vm.signOut(true) }) { Text("Disable issue creation") }
                    else OutlinedButton(onClick = { beginConnection(true) }, enabled = online && readAuth) { Text("Authorize issue creation") }
                }
                TextButton(onClick = { beginConnection() }, enabled = online) { Text("Connect using GitHub App") }
                TextButton(onClick = { settingsOpen = false; patSetup = true }, enabled = online) {
                    Text(if (authMethod == AuthMethod.PAT) "Replace personal access token" else "Connect using personal access token")
                }
                TextButton(onClick = { settingsOpen = false; connectionSetup = false }) { Text("Change GitHub App setup") }
            } else {
                Button(onClick = { beginConnection() }, enabled = online) { Text("Connect GitHub App") }
                TextButton(onClick = { settingsOpen = false; patSetup = true }, enabled = online) { Text("Connect using personal access token") }
            }
            TextButton(onClick = { settingsOpen = false; vm.signOut() }) { Text(if (user.id == SAMPLE) "Leave sample workspace" else if (authMethod == AuthMethod.PAT) "Remove token from this device" else "Sign out") }
            if (authMethod == AuthMethod.PAT) Text("Removing the token here does not revoke it on GitHub. To revoke it, visit GitHub token settings.", style = MaterialTheme.typography.bodySmall)
        }
    }
    syncUi.preview?.let { preview ->
        AlertDialog(
            onDismissRequest = vm::dismissSyncPreview,
            title = { Text("Review workspace import") },
            text = {
                Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("GitHub account ID: ${preview.accountId}")
                    Text("Repositories (${preview.repositories.size}): ${preview.repositories.joinToString { "${it.owner}/${it.name} · ${it.repositoryId}" }.ifBlank { "None" }}")
                    Text("New records: ${preview.additions}")
                    Text("Updates: ${preview.updates}")
                    Text("Deletions: ${preview.deletions}")
                    Text("Conflicts to preserve and review: ${preview.conflicts}")
                    Text("Skipped / already known: ${preview.skipped}")
                    Text("Dependency problems: ${preview.dependencies.size}")
                    preview.dependencies.forEach { Text("• $it", color = MaterialTheme.colorScheme.error) }
                    syncUi.error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (preview.hasWarnings) Text("Review deletions and conflicts carefully. No records change until you confirm.", color = MaterialTheme.colorScheme.error)
                    Text("Package ${preview.packageId.take(12)}")
                }
            },
            confirmButton = { Button(onClick = vm::confirmSyncImport, enabled = !syncUi.busy) { Text(if (syncUi.busy) "Importing…" else "Confirm and merge") } },
            dismissButton = { TextButton(onClick = vm::dismissSyncPreview, enabled = !syncUi.busy) { Text("Cancel") } }
        )
    }
    if (patSetup) PatSetup({ patSetup = false }) { token, write -> patSetup = false; vm.validatePat(token, write) }
    patAccount?.let { login -> Confirm("Connect as @$login?", "This token was verified by GitHub. Connecting a different account opens that account's workspace without moving or deleting your local data.",
        "Use this account", vm::discardPat, vm::confirmPat) }
    if (patWrite) Confirm("Enable issue creation?", "Only enable this if the token has Issues: Read and write. GitHub checks the permission for the selected repository. Nothing is posted automatically.",
        "Enable", { patWrite = false }) { patWrite = false; vm.enablePatPublishing() }
    connectionSetup?.let { write ->
        GithubSetup(write, prefs.githubClient(write), prefs.githubClient(!write), online, { connectionSetup = null }) { id ->
            connectionSetup = null
            vm.authenticate(write, id)
        }
    }
    device?.let { ticket ->
        AlertDialog(onDismissRequest = vm::cancelAuth, title = { Text("Authorize on GitHub") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Enter this code in your external browser. Return to Repo Ledger using Recent apps; authorization continues while the browser is open.")
                Text(ticket.code, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Text("Waiting for GitHub authorization…", style = MaterialTheme.typography.bodySmall)
            } }, confirmButton = { Button(onClick = {
                val clip = ClipData.newPlainText("GitHub device code", ticket.code)
                clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
                context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
                try { context.startActivity(Intent(Intent.ACTION_VIEW, ticket.verificationUrl.toUri()).addCategory(Intent.CATEGORY_BROWSABLE).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                catch (_: ActivityNotFoundException) { Toast.makeText(context, "No browser is installed.", Toast.LENGTH_SHORT).show() }
            }) { Text("Copy code and open GitHub") } },
            dismissButton = { TextButton(onClick = vm::cancelAuth) { Text("Cancel") } })
    }
    if (busy && device == null) AlertDialog(onDismissRequest = vm::cancelAuth,
        title = { Text(if (browserWaiting) "Waiting for browser authorization" else "Connecting to GitHub") },
        text = { LinearProgressIndicator(Modifier.fillMaxWidth()) }, confirmButton = { TextButton(onClick = vm::cancelAuth) { Text("Cancel") } })
    error?.let { AlertDialog(onDismissRequest = vm::cancelAuth, title = { Text("GitHub connection") }, text = { Text(it) },
        confirmButton = { TextButton(onClick = vm::cancelAuth) { Text("OK") } }, dismissButton = {
            Row {
                if (vm.browserReady) TextButton(onClick = vm::resumeBrowser) { Text("Resume browser sign-in") }
                TextButton(onClick = { vm.cancelAuth(); connectionSetup = vm.lastAuthorizationWasForWriting }) { Text(if (vm.browserReady) "Use Device Flow" else "Edit app setup") }
            }
        }) }
}

@Composable
private fun PatSetup(close: () -> Unit, validate: (String, Boolean) -> Unit) {
    // Never put a token in the saved Activity state. The text field supports standard Android paste.
    var token by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    var publish by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = close, title = { Text("Personal access token") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Create a fine-grained token for selected repositories. Grant Metadata: Read-only and Issues: Read-only. Issue creation requires Issues: Read and write.")
            OutlinedTextField(token, { if (it.length <= 512) token = it }, label = { Text("Fine-grained token") }, singleLine = true,
                modifier = Modifier.testTag("pat-input"), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                trailingIcon = { TextButton(onClick = { visible = !visible }) { Text(if (visible) "Hide" else "Show") } })
            SwitchRow("Enable issue creation", "GitHub will enforce this token's permissions on each repository.", publish) { publish = it }
        }
    }, confirmButton = { Button(onClick = { validate(token, publish); token = "" }, enabled = token.isNotBlank()) { Text("Verify token") } },
        dismissButton = { TextButton(onClick = close, modifier = Modifier.testTag("pat-cancel")) { Text("Cancel") } })
}

@Composable
private fun GithubSetup(write: Boolean, initial: String, otherClient: String, online: Boolean,
    dismiss: () -> Unit, connect: (String) -> Unit) {
    var entered by remember(initial, write) { mutableStateOf(initial) }
    var attempted by rememberSaveable(write) { mutableStateOf(false) }
    val context = LocalContext.current
    val client = entered.trim()
    val validation = when {
        client.isEmpty() -> "Enter the GitHub App’s public Client ID."
        !isGithubAppClientId(client) -> "Use a GitHub App Client ID, not a numeric App ID, token, or secret."
        client == otherClient -> "Use a separate GitHub App for issue creation."
        else -> null
    }
    val register = remember(write) {
        "https://github.com/settings/apps/new".toUri().buildUpon()
            .appendQueryParameter("url", "https://github.com/markcollege2026-droid/Issue-and-feature-tracking-app")
            .appendQueryParameter("description", "Repo Ledger for Android")
            .appendQueryParameter("webhook_active", "false")
            .appendQueryParameter("request_oauth_on_install", "false")
            .appendQueryParameter("public", "false")
            .appendQueryParameter("issues", if (write) "write" else "read")
            .build().toString()
    }
    ModalBottomSheet(onDismissRequest = dismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState())
            .padding(start = 24.dp, end = 24.dp, bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Heading(if (write) "Set up issue creation" else "Connect to GitHub")
            Text(if (write) "Use a second GitHub App with Issues: Read and write. This does not change your read connection."
                else "Use a GitHub App with read-only access to the repositories and issues you choose.")
            Text("1. On GitHub, create an App with a unique name. Enable Device Flow and leave webhooks off.")
            OutlinedButton(onClick = { openLink(context, register) }, enabled = online, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Outlined.OpenInNew, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Open GitHub App registration")
            }
            Text("2. On the app’s settings page, select Install App and choose your repositories.")
            Text("3. Under General, copy the public Client ID. You don’t need a client secret or private key.")
            OutlinedTextField(value = entered, onValueChange = { if (it.length <= 160) entered = it }, modifier = Modifier.fillMaxWidth(),
                label = { Text("GitHub App Client ID") }, singleLine = true, isError = attempted && validation != null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
                supportingText = if (attempted && validation != null) ({ Text(validation) }) else null)
            if (!online) Text("Connect to the internet to authorize GitHub.", style = MaterialTheme.typography.bodySmall)
            Button(onClick = { attempted = true; if (validation == null) connect(client) }, enabled = online, modifier = Modifier.fillMaxWidth()) {
                Text("Continue to GitHub authorization")
            }
        }
    }
}

@Composable
private fun Welcome(online: Boolean, busy: Boolean, connect: () -> Unit, pat: () -> Unit, sample: () -> Unit) {
    Column(Modifier.widthIn(max = 580.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)) {
        Brand()
        Text("Connect GitHub to import repositories and issues. Planning data stays on this device.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Button(onClick = connect, enabled = online && !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp)) {
            Icon(Icons.Outlined.Link, null); Spacer(Modifier.width(8.dp)); Text("Connect GitHub")
        }
        OutlinedButton(onClick = pat, enabled = online && !busy, modifier = Modifier.fillMaxWidth().testTag("connect-pat")) { Text("Connect using personal access token") }
        OutlinedButton(onClick = sample, modifier = Modifier.fillMaxWidth().heightIn(min = 50.dp).testTag("open-sample-workspace")) { Text("Open sample workspace") }
        if (!online) Text("GitHub sign-in requires an internet connection.", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
fun Brand() {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.size(36.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
            Icon(Icons.Outlined.FactCheck, null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(21.dp))
        }
        Text("Repo Ledger", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, letterSpacing = (-0.7).sp)
    }
}

@Composable
fun Hero(label: String, title: String, subtitle: String, icon: ImageVector, metrics: List<Pair<String, String>> = emptyList()) {
    Surface(color = Color(0xFF292341), contentColor = Color(0xFFF8F4FF), shape = RoundedCornerShape(26.dp)) {
        Box(Modifier.fillMaxWidth()) {
            Canvas(Modifier.matchParentSize()) {
                val center = Offset(size.width * .92f, size.height * .23f)
                for (factor in listOf(.26f, .43f, .61f, .8f, .98f)) {
                    drawCircle(Color(0xFFBCA6FF).copy(alpha = .15f), radius = size.height * factor, center = center, style = androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx()))
                }
            }
            Column(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 20.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(icon, null, Modifier.size(17.dp), tint = Color(0xFFD7C8FF))
                    Text(label, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp, color = Color(0xFFD7C8FF))
                }
                Text(title, style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold, letterSpacing = (-1).sp,
                    modifier = Modifier.semantics { heading() })
                if (subtitle.isNotBlank()) Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = Color(0xFFE5DCF3))
                if (metrics.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        metrics.forEach { (number, name) ->
                            Surface(color = Color(0xFF3E335B), contentColor = Color(0xFFF7F0FF), shape = RoundedCornerShape(13.dp)) {
                                Column(Modifier.padding(horizontal = 13.dp, vertical = 8.dp)) {
                                    Text(number, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                                    Text(name, style = MaterialTheme.typography.labelMedium, color = Color(0xFFE2D5F7))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

data class Counts(val issues: Int = 0, val features: Int = 0, val removals: Int = 0, val bugs: Int = 0) {
    val tracked get() = features + removals + bugs
}

@Composable
private fun Home(data: Workspace, sync: SyncState, online: Boolean, authorized: Boolean, settings: () -> Unit,
    refresh: () -> Unit, open: (Repo) -> Unit, reconnect: () -> Unit) {
    val context = LocalContext.current
    var search by rememberSaveable { mutableStateOf("") }
    var owner by rememberSaveable { mutableStateOf("All owners") }
    var language by rememberSaveable { mutableStateOf("All languages") }
    var visibility by rememberSaveable { mutableStateOf("Any visibility") }
    var tracked by rememberSaveable { mutableStateOf(false) }
    var sorting by rememberSaveable { mutableStateOf("Last updated") }
    var filters by rememberSaveable { mutableStateOf(false) }
    val sample = data.user?.id == SAMPLE
    val counts = remember(data) {
        val plans = data.features.filterNot { it.archived }.groupBy { it.repoId }
        val bugs = data.bugs.filterNot { it.archived }.groupingBy { it.repoId }.eachCount()
        data.repos.associate { repo ->
            val items = plans[repo.id].orEmpty()
            repo.id to Counts(repo.openIssueCount, items.count { it.type == ADD }, items.count { it.type == REMOVE }, bugs[repo.id] ?: 0)
        }
    }
    val repos = data.repos
    val selected = repos.filter { (search.isBlank() || "${it.owner}/${it.name}".contains(search.trim(), true)) &&
        (owner == "All owners" || owner == it.owner) && (language == "All languages" || language == (it.language ?: "Unspecified")) &&
        (visibility == "Any visibility" || visibility.equals(it.visibility, true)) && (!tracked || counts.getValue(it.id).tracked > 0) }
        .let { list -> when (sorting) { "Name" -> list.sortedBy { it.name.lowercase() }; "Open issues" -> list.sortedByDescending { it.openIssueCount }
            "Tracked items" -> list.sortedByDescending { counts.getValue(it.id).tracked }; else -> list.sortedByDescending { it.updatedAt } } }
    Column(Modifier.widthIn(max = 1260.dp).fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Brand(); Spacer(Modifier.weight(1f))
            IconButton(onClick = refresh, enabled = !sync.running && online) { Icon(Icons.Outlined.Sync, "Refresh repositories") }
            IconButton(onClick = settings) {
                val picture = data.user?.avatarUrl
                if (!picture.isNullOrBlank()) AsyncImage(picture, "Workspace settings", Modifier.size(32.dp).clip(CircleShape))
                else Icon(Icons.Outlined.AccountCircle, "Workspace settings")
            }
        }
        PullToRefreshBox(isRefreshing = sync.running, onRefresh = refresh, modifier = Modifier.fillMaxSize()) {
            LazyVerticalGrid(columns = GridCells.Adaptive(315.dp), modifier = Modifier.fillMaxSize().testTag("repository-grid"),
                contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 28.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Hero(if (sample) "Sample workspace" else "GitHub", "Repositories", "",
                        Icons.Outlined.FolderOpen, listOf(repos.size.toString() to "Repositories", counts.values.sumOf { it.tracked }.toString() to "Tracked items",
                            counts.values.sumOf { it.bugs }.toString() to "Bugs"))
                }
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        SyncNotice(sync, online, sample, authorized, reconnect)
                        if (!sample && authorized && sync.last > 0 && sync.message == null && online) {
                            Text("Last refreshed ${date(sync.last)}", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Search(search, { search = it }, "Search repositories")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilterChip(filters || owner != "All owners" || language != "All languages" || visibility != "Any visibility" || tracked,
                                { filters = true }, { Text("Filters") }, leadingIcon = { Icon(Icons.Outlined.FilterList, null, Modifier.size(17.dp)) })
                            Choice(sorting, listOf("Last updated", "Name", "Open issues", "Tracked items"), { sorting = it }, Icons.Outlined.Sort)
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Heading("All repositories"); Spacer(Modifier.weight(1f)); Badge("${selected.size} shown")
                        }
                    }
                }
                if (selected.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                    when {
                        sync.running && repos.isEmpty() -> Empty(Icons.Outlined.Sync, "Loading repositories", "Connecting to GitHub…")
                        repos.isEmpty() && authorized && online && sync.last > 0 && sync.message == null -> Empty(
                            Icons.Outlined.FolderOpen, "No repositories available",
                            "Check that the GitHub App is installed on the right account or organization and has access to the repositories you want. Then refresh.",
                            "Manage GitHub installations") { openLink(context, "https://github.com/settings/installations") }
                        repos.isEmpty() -> Empty(Icons.Outlined.FolderOpen, "No repositories loaded", "Repositories available to your GitHub App will appear after a successful refresh.")
                        else -> Empty(Icons.Outlined.SearchOff, "No matching repositories", "Try a different search or clear the filters.", "Clear filters") {
                            search = ""; owner = "All owners"; language = "All languages"; visibility = "Any visibility"; tracked = false
                        }
                    }
                }
                items(selected, key = { it.id }) { repo -> RepoCard(repo, counts.getValue(repo.id)) { open(repo) } }
            }
        }
    }
    if (filters) ModalBottomSheet(onDismissRequest = { filters = false }) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Heading("Repository filters")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Choice(owner, listOf("All owners") + repos.map { it.owner }.distinct().sorted(), { owner = it })
                Choice(language, listOf("All languages") + repos.map { it.language ?: "Unspecified" }.distinct().sorted(), { language = it })
                Choice(visibility, listOf("Any visibility", "Public", "Private", "Internal"), { visibility = it })
            }
            SwitchRow("Tracked repositories only", "Repositories with active bugs, features, or removals", tracked) { tracked = it }
            Button(onClick = { filters = false }) { Text("Done") }
        }
    }
}

@Composable
private fun RepoCard(repo: Repo, count: Counts, open: () -> Unit) {
    OutlinedCard(onClick = open, modifier = Modifier.testTag("repository-${repo.id}"), colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface), shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(42.dp).clip(RoundedCornerShape(14.dp)).background(MaterialTheme.colorScheme.primaryContainer), contentAlignment = Alignment.Center) {
                    Icon(Icons.Outlined.Inventory2, null, tint = MaterialTheme.colorScheme.onPrimaryContainer, modifier = Modifier.size(21.dp))
                }
                Column(Modifier.weight(1f)) {
                    Text(repo.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text(repo.owner, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Icon(Icons.Outlined.ChevronRight, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            repo.description?.takeIf(String::isNotBlank)?.let { Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Badge(repo.language ?: "No language", true)
                Badge(repo.visibility.replaceFirstChar { it.uppercase() })
                if (!repo.available) Badge("GitHub access unavailable")
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("${count.issues} GitHub open", style = MaterialTheme.typography.labelMedium)
                Text("${count.bugs} bugs", style = MaterialTheme.typography.labelMedium)
                Text("${count.features} features", style = MaterialTheme.typography.labelMedium)
                Text("${count.removals} removals", style = MaterialTheme.typography.labelMedium)
            }
            Text("Updated ${date(repo.updatedAt)}", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun SyncNotice(sync: SyncState, online: Boolean, sample: Boolean, authorized: Boolean, reconnect: () -> Unit) {
    val text = when { sample -> null; !online -> "Offline · showing saved data"; !authorized -> "Connect to GitHub again to refresh your data."
        sync.retryAt != null -> "Rate limit reached · retry after ${DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(sync.retryAt))}"
        else -> sync.message }
    text?.let {
        Surface(color = MaterialTheme.colorScheme.secondaryContainer, contentColor = MaterialTheme.colorScheme.onSecondaryContainer, shape = RoundedCornerShape(14.dp)) {
            Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 8.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(if (!online) Icons.Outlined.CloudOff else Icons.Outlined.Info, null, Modifier.size(19.dp))
                Text(it, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                if (!authorized && online) TextButton(onClick = reconnect) { Text("Connect") }
            }
        }
    }
}

@Composable
fun Heading(text: String) = Text(text, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold,
    modifier = Modifier.semantics { heading() })

@Composable
fun Badge(text: String, accent: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(8.dp), color = if (accent) colors.tertiaryContainer else colors.surfaceVariant,
        contentColor = if (accent) colors.onTertiaryContainer else colors.onSurfaceVariant) {
        Text(text, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium)
    }
}

@Composable
fun Choice(label: String, options: List<String>, select: (String) -> Unit, icon: ImageVector? = null, enabled: Boolean = true) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        AssistChip(onClick = { expanded = true }, label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            leadingIcon = icon?.let { vector -> { Icon(vector, null, Modifier.size(17.dp)) } },
            trailingIcon = { Icon(Icons.Outlined.ExpandMore, null, Modifier.size(16.dp)) }, enabled = enabled && options.isNotEmpty())
        DropdownMenu(expanded, { expanded = false }) {
            options.forEach { option -> DropdownMenuItem(text = { Text(option) }, onClick = { expanded = false; select(option) }) }
        }
    }
}

@Composable
fun Search(value: String, change: (String) -> Unit, label: String) {
    val focus = LocalFocusManager.current
    OutlinedTextField(value, change, modifier = Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true,
        shape = RoundedCornerShape(18.dp), leadingIcon = { Icon(Icons.Outlined.Search, null) },
        trailingIcon = if (value.isNotEmpty()) ({ IconButton(onClick = { change("") }) { Icon(Icons.Outlined.Close, "Clear search") } }) else null,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search), keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }))
}

@Composable
fun SwitchRow(title: String, detail: String, value: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) { Text(title); Text(detail, style = MaterialTheme.typography.bodySmall) }
        Switch(checked = value, onCheckedChange = change, modifier = Modifier.semantics { contentDescription = title })
    }
}

@Composable
fun Empty(icon: ImageVector, title: String, text: String, action: String? = null, onAction: () -> Unit = {}) {
    OutlinedCard(shape = RoundedCornerShape(20.dp), colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.fillMaxWidth().padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            if (text.isNotBlank()) Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (action != null) TextButton(onClick = onAction) { Text(action) }
        }
    }
}

fun openLink(context: Context, url: String) {
    val parsed = url.toUri()
    if (parsed.scheme != "https" || parsed.host != "github.com" || parsed.userInfo != null || parsed.port != -1) return
    try { CustomTabsIntent.Builder().build().launchUrl(context, parsed) }
    catch (_: ActivityNotFoundException) { Toast.makeText(context, "No browser is installed.", Toast.LENGTH_SHORT).show() }
}
fun date(value: Long) = if (value <= 0) "—" else DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(value))

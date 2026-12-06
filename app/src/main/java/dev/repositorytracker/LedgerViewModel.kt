package dev.repositorytracker

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import javax.inject.Inject

data class Workspace(val user: User? = null, val repos: List<Repo> = emptyList(), val categories: List<Category> = emptyList(),
    val features: List<Feature> = emptyList(), val bugs: List<Bug> = emptyList())

data class SyncState(val running: Boolean = false, val message: String? = null, val last: Long = 0, val retryAt: Long? = null)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class LedgerViewModel @Inject constructor(val store: TrackerStore, private val settings: Settings,
    private val login: DeviceLogin, private val browser: BrowserLogin, private val authorization: GithubAuthorization, private val saved: SavedStateHandle) : ViewModel() {
    private val dao = store.dao
    private val deviceSyncService = DeviceSyncService(store.database)
    val deviceSync = MutableStateFlow(DeviceSyncUiState())
    val preferences = settings.data.stateIn(viewModelScope, SharingStarted.Eagerly, Preferences())
    val syncConflicts = preferences.map { it.active }.distinctUntilChanged().flatMapLatest { account ->
        if (account == null || account == SAMPLE) flowOf(emptyList()) else dao.unresolvedConflicts(account)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val ready = MutableStateFlow(false)
    val online = settings.online.stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val repoId = saved.getStateFlow<Long?>("repo", null)
    val repoOwner = saved.getStateFlow<Long?>("repo_owner", null)
    val workspace = preferences.map { it.active }.distinctUntilChanged().flatMapLatest { id ->
        if (id == null) flowOf(Workspace()) else combine(dao.user(id), dao.browsableRepos(id), dao.categories(id), dao.features(id), dao.bugs(id), ::Workspace)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, Workspace())
    val issues = combine(preferences.map { it.active }.distinctUntilChanged(), repoId) { user, repo ->
        if (user == null || repo == null) null else RepoKey(user, repo)
    }.flatMapLatest { key -> if (key == null) flowOf(emptyList()) else dao.issues(key.userId, key.repoId) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())
    val sync = MutableStateFlow(SyncState())
    val readAuth = MutableStateFlow(false)
    val writeAuth = MutableStateFlow(false)
    internal val authMethod = MutableStateFlow<AuthMethod?>(null)
    val patAccount = MutableStateFlow<String?>(null)
    private var patApproval: PatApproval? = null
    val code = MutableStateFlow<DeviceCode?>(null)
    val authBusy = MutableStateFlow(false)
    val browserReady get() = browser.configured
    val browserWaiting = MutableStateFlow(false)
    val authError = MutableStateFlow<String?>(null)
    var lastAuthorizationWasForWriting: Boolean = false
        private set
    val messages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    private var authJob: Job? = null
    private var syncJob: Job? = null
    private var queuedIssue: Repo? = null
    init {
        viewModelScope.launch {
            settings.data.first()
            val deviceAttempt = login.restored()
            if (deviceAttempt != null) authorize(deviceAttempt.write) { login.finish(deviceAttempt) { code.value = it } }
            else resumeBrowser()
            ready.value = true
        }
        viewModelScope.launch {
            var previousAccount: Long? = null
            combine(preferences.map { it.active }.distinctUntilChanged(), online) { id, connected -> id to connected }.collect { (id, connected) ->
                if (previousAccount != id) {
                    syncJob?.cancelAndJoin()
                    queuedIssue = null
                    sync.value = SyncState()
                    previousAccount = id
                }
                updateAuthorization(id)
                if (id != null && id != SAMPLE && connected && readAuth.value) refresh(all = true)
            }
        }
    }
    private suspend fun updateAuthorization(id: Long? = preferences.value.active) {
        authMethod.value = id?.let { store.method(it) }
        readAuth.value = id != null && id != SAMPLE && store.authorized(id)
        writeAuth.value = id != null && readAuth.value && store.authorized(id, true)
    }
    fun open(repo: Repo) {
        saved["repo_owner"] = repo.userId
        saved["repo"] = repo.id
        if (repo.userId != SAMPLE && repo.available) action {
            watchIssues(repo)
            if (repo.lastSyncedAt == 0L && online.value && readAuth.value) refresh(repo)
        }
    }
    fun back() { saved["repo"] = null; saved["repo_owner"] = null }
    fun refresh(repo: Repo? = null, all: Boolean = false) {
        val user = preferences.value.active ?: return
        if (repo != null && repo.userId != user) return
        if (user == SAMPLE) { messages.tryEmit("Sample workspace is stored on this device."); return }
        if (!online.value) { sync.value = sync.value.copy(message = "Offline · showing saved data"); return }
        if (syncJob?.isActive == true) { if (repo != null) queuedIssue = repo; return }
        syncJob = viewModelScope.launch {
            sync.value = sync.value.copy(running = true, message = null, retryAt = null)
            try {
                when {
                    repo != null -> store.syncIssues(repo)
                    all -> store.refreshWorkspace(user)
                    else -> store.syncRepos(user)
                }
                sync.value = SyncState(last = now())
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                sync.value = sync.value.copy(running = false, message = userMessage(e), retryAt = (e as? GitFailure)?.retryAt)
                updateAuthorization(user)
            } finally {
                sync.value = sync.value.copy(running = false)
            }
            val queued = queuedIssue
            queuedIssue = null
            if (queued != null && queued != repo && queued.userId == preferences.value.active && readAuth.value) {
                syncJob = null
                refresh(queued)
            }
        }
    }
    fun authenticate(write: Boolean, client: String? = null) = authorize(write) {
        if (browser.configured) browser.cancel()
        login.start(write, client) { code.value = it }
    }

    fun authenticateInBrowser(write: Boolean, launch: (String) -> Unit) = authorize(write) {
        login.cancel()
        browser.start(write) { url -> browserWaiting.value = true; launch(url) }
    }

    fun resumeBrowser() {
        viewModelScope.launch {
            val pending = browser.restored() ?: return@launch
            authorize(pending.write) { browserWaiting.value = true; browser.finish(pending) }
        }
    }
    fun validatePat(token: String, publish: Boolean) {
        if (authJob?.isActive == true) return
        authJob = viewModelScope.launch {
            authBusy.value = true
            authError.value = null
            try {
                val candidate = authorization.verifyPat(token, publish)
                patApproval = candidate
                patAccount.value = candidate.user.login
            } catch (e: CancellationException) { throw e }
            catch (e: GitFailure) {
                authError.value = if (e.status == 401) "GitHub did not accept this token. It may be invalid, revoked, or expired." else userMessage(e)
            } catch (e: Exception) { authError.value = userMessage(e) }
            finally { authBusy.value = false }
        }
    }
    fun confirmPat() {
        val candidate = patApproval ?: return
        discardPat()
        authorize(false) { login.cancel(); if (browser.configured) browser.cancel(); authorization.acceptPat(candidate) }
    }
    fun discardPat() { patApproval = null; patAccount.value = null }
    fun enablePatPublishing() = action(after = { viewModelScope.launch { updateAuthorization() } }) {
        val user = preferences.value.active ?: return@action
        setPatPublish(user, true)
    }

    private fun authorize(write: Boolean, connect: suspend () -> Unit) {
        val previousJob = authJob
        if (previousJob?.isActive == true && authBusy.value) return
        lastAuthorizationWasForWriting = write
        authJob = viewModelScope.launch {
            previousJob?.join()
            authError.value = null
            authBusy.value = true
            try {
                val before = settings.data.first().active
                connect()
                val active = settings.data.first().active
                if (!write && before != active) back()
                updateAuthorization(active)
                if (!write && active != null && active == preferences.value.active && syncJob?.isActive != true) refresh()
                if (write) messages.tryEmit("Issue creation enabled. Nothing will be posted automatically.")
                else messages.tryEmit("GitHub connected. Local work is unchanged.")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { authError.value = userMessage(e) }
            finally { code.value = null; browserWaiting.value = false; authBusy.value = false }
        }
    }
    fun cancelAuth() {
        val previous = authJob
        previous?.cancel()
        discardPat()
        authError.value = null
        // This cleanup is part of the authorization job, so starting again cannot race with it.
        authJob = viewModelScope.launch { previous?.join(); login.cancel(); if (browser.configured) browser.cancel() }
    }
    fun signOut(writeOnly: Boolean = false) = action {
        val id = preferences.value.active ?: return@action
        cancelAuth()
        authJob?.join()
        if (!writeOnly) { syncJob?.cancel(); queuedIssue = null; back(); sync.value = SyncState() }
        store.disconnect(id, writeOnly)
        updateAuthorization(if (writeOnly) id else null)
    }
    fun sample() = action { back(); store.sample() }
    fun togglePulls(value: Boolean) = action { settings.includePulls(value) }
    fun toggleAuto(value: Boolean) = action { settings.automatic(value) }
    suspend fun exportSyncPackage(): String {
        val account = preferences.value.active ?: throw UserError("Connect a GitHub account before exporting.")
        return withContext(Dispatchers.IO) { deviceSyncService.export(account) }
    }

    fun completeSyncExport() {
        val account = preferences.value.active?.takeIf { it != SAMPLE } ?: return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                deviceSyncService.markExported(account)
                deviceSync.value = deviceSync.value.copy(result = "Sync package saved and ready to transfer.", error = null,
                    status = deviceSyncService.status(account))
            } catch (e: Exception) { deviceSync.value = deviceSync.value.copy(error = userMessage(e)) }
        }
    }

    fun loadDeviceSyncStatus() {
        val account = preferences.value.active?.takeIf { it != SAMPLE } ?: return
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { deviceSyncService.status(account) }.onSuccess { deviceSync.value = deviceSync.value.copy(status = it) }
        }
    }

    fun previewSyncPackage(raw: String) {
        val account = preferences.value.active?.takeIf { it != SAMPLE }
        if (account == null) { deviceSync.value = deviceSync.value.copy(error = "Connect the package's GitHub account before importing."); return }
        deviceSync.value = deviceSync.value.copy(busy = true, error = null, result = null, preview = null, packageText = raw)
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val (_, preview) = deviceSyncService.preview(raw, account)
                deviceSync.value = deviceSync.value.copy(busy = false, preview = preview, error = null)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { deviceSync.value = deviceSync.value.copy(busy = false, error = userMessage(e), preview = null, packageText = null) }
        }
    }

    fun confirmSyncImport() {
        val account = preferences.value.active?.takeIf { it != SAMPLE } ?: return
        val current = deviceSync.value
        val raw = current.packageText ?: return
        val preview = current.preview ?: return
        deviceSync.value = current.copy(busy = true, error = null)
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val result = deviceSyncService.import(raw, account, preview.packageId)
                val status = deviceSyncService.status(account)
                deviceSync.value = deviceSync.value.copy(busy = false, preview = null, packageText = null, error = null,
                    result = "Import complete · ${result.added} added, ${result.updated} updated, ${result.deleted} deleted, ${result.conflicts} conflicts, ${result.skipped} skipped, ${result.dependencies} dependency issues.", status = status)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { deviceSync.value = deviceSync.value.copy(busy = false, error = userMessage(e)) }
        }
    }

    fun dismissSyncPreview() { deviceSync.value = deviceSync.value.copy(preview = null, packageText = null, error = null) }
    fun dismissSyncMessage() { deviceSync.value = deviceSync.value.copy(result = null, error = null) }
    fun setDeviceSyncError(message: String) { deviceSync.value = deviceSync.value.copy(busy = false, error = message) }

    fun resolveSyncConflict(conflictId: String, keepImported: Boolean) {
        val account = preferences.value.active?.takeIf { it != SAMPLE } ?: return
        viewModelScope.launch(Dispatchers.IO) {
            try {
                deviceSyncService.resolveConflict(conflictId, keepImported)
                deviceSync.value = deviceSync.value.copy(result = "Conflict resolved. The other version remains in conflict history.",
                    status = deviceSyncService.status(account), error = null)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { deviceSync.value = deviceSync.value.copy(error = userMessage(e)) }
        }
    }

    fun action(after: () -> Unit = {}, onError: ((String) -> Unit)? = null, block: suspend TrackerStore.() -> Unit): Job = viewModelScope.launch {
        try { store.block(); after() }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            val message = userMessage(e)
            if (onError != null) onError(message) else messages.emit(message)
            if (e is GitFailure && e.status == 401) updateAuthorization()
        }
    }
}

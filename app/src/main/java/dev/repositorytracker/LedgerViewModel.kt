package dev.repositorytracker

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import javax.inject.Inject

data class Workspace(val user: User? = null, val repos: List<Repo> = emptyList(), val categories: List<Category> = emptyList(),
    val features: List<Feature> = emptyList(), val bugs: List<Bug> = emptyList())

data class SyncState(val running: Boolean = false, val message: String? = null, val last: Long = 0, val retryAt: Long? = null)

@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class LedgerViewModel @Inject constructor(val store: TrackerStore, private val settings: Settings,
    private val login: DeviceLogin, private val browser: BrowserLogin, private val authorization: GithubAuthorization,
    private val deviceSync: DeviceSyncService, private val saved: SavedStateHandle) : ViewModel() {
    private val dao = store.dao
    val preferences = settings.data.stateIn(viewModelScope, SharingStarted.Eagerly, Preferences())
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
    // Device-to-device sync state. Packages are decoded and planned here; file IO stays in the UI.
    val deviceStatus = MutableStateFlow(ExchangeStatus())
    val deviceConflicts = MutableStateFlow<List<SyncConflict>>(emptyList())
    val deviceSyncPreview = MutableStateFlow<Pair<SyncPackage, MergePlan>?>(null)
    val deviceSyncBusy = MutableStateFlow(false)
    val deviceSyncError = MutableStateFlow<String?>(null)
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
                refreshDeviceSync(id)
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
    suspend fun refreshDeviceSync(userId: Long? = preferences.value.active) {
        if (userId == null || userId == SAMPLE) {
            deviceStatus.value = ExchangeStatus()
            deviceConflicts.value = emptyList()
            return
        }
        try {
            deviceStatus.value = deviceSync.exchangeStatus(userId)
            deviceConflicts.value = deviceSync.openConflicts(userId)
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { /* Device sync status is supplementary; local work stays available. */ }
    }
    suspend fun createDeviceExport(): ExportedSyncPackage? {
        val user = preferences.value.active
        if (user == null || user == SAMPLE) {
            messages.emit("Connect a GitHub account before exporting a sync package.")
            return null
        }
        deviceSyncBusy.value = true
        return try {
            deviceSync.createExport(user).also { refreshDeviceSync(user) }
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            messages.emit(userMessage(e))
            null
        } finally { deviceSyncBusy.value = false }
    }
    suspend fun recordDeviceExport(packageId: String) {
        deviceSync.recordExport(packageId)
        refreshDeviceSync()
    }

    fun prepareDeviceImport(bytes: ByteArray) {
        if (deviceSyncBusy.value) return
        deviceSyncBusy.value = true
        deviceSyncError.value = null
        viewModelScope.launch {
            val user = preferences.value.active
            try {
                if (user == null || user == SAMPLE) throw SyncRejectException("Connect a GitHub account before importing a sync package.")
                val pkg = SyncPackageCodec.decodeBytes(bytes)
                val plan = deviceSync.preview(pkg, user)
                deviceSyncPreview.value = pkg to plan
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val message = (e as? SyncRejectException)?.message ?: userMessage(e)
                deviceSyncError.value = message
                deviceSync.recordRejection(message)
                messages.emit(message)
            } finally { deviceSyncBusy.value = false }
        }
    }
    fun confirmDeviceImport() {
        val prepared = deviceSyncPreview.value ?: return
        if (deviceSyncBusy.value) return
        deviceSyncBusy.value = true
        viewModelScope.launch {
            val user = preferences.value.active
            try {
                if (user == null || user == SAMPLE) throw SyncRejectException("Connect a GitHub account before importing a sync package.")
                val summary = deviceSync.importPackage(prepared.first, user, expectedPlan = prepared.second)
                deviceSyncPreview.value = null
                messages.emit(deviceImportSummary(summary))
                refreshDeviceSync(user)
            } catch (e: CancellationException) { throw e }
            catch (e: SyncPreviewChangedException) {
                deviceSyncPreview.value = prepared.first to e.updatedPlan
                deviceSyncError.value = e.message
                messages.emit(e.message ?: "Review the updated import before confirming.")
            } catch (e: Exception) {
                val message = (e as? SyncRejectException)?.message ?: userMessage(e)
                deviceSyncError.value = message
                deviceSync.recordRejection(message)
                messages.emit(message)
            } finally { deviceSyncBusy.value = false }
        }
    }
    fun dismissDeviceImport() {
        deviceSyncPreview.value = null
        deviceSyncError.value = null
    }
    fun resolveDeviceConflict(conflictId: String, keepLocal: Boolean) {
        if (deviceSyncBusy.value) return
        deviceSyncBusy.value = true
        viewModelScope.launch {
            try {
                deviceSync.resolveConflict(conflictId, keepLocal)
                messages.emit(if (keepLocal) "Kept this device's version. The other version is preserved in conflict history." else "Accepted the imported version. The other version is preserved in conflict history.")
                refreshDeviceSync()
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { messages.emit(userMessage(e)) }
            finally { deviceSyncBusy.value = false }
        }
    }
    fun sample() = action { back(); store.sample() }
    fun togglePulls(value: Boolean) = action { settings.includePulls(value) }
    fun toggleAuto(value: Boolean) = action { settings.automatic(value) }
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

internal fun deviceImportSummary(summary: ImportSummary): String = when {
    summary.duplicatePackage -> "This package was already imported. Nothing was changed."
    summary.blocked -> "Import blocked: ${summary.problems} dependency problems. Nothing was changed; resolve them and retry this file."
    else -> "Import complete: ${summary.additions} new, ${summary.updates} updated, " +
        "${summary.deletions} deletions, ${summary.conflictsCreated} conflicts, " +
        "${summary.skipped} skipped, ${summary.problems} problems."
}

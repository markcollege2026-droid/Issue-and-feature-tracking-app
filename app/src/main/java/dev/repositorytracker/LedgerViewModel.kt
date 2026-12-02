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
    private val login: DeviceLogin, private val browser: BrowserLogin, private val saved: SavedStateHandle) : ViewModel() {
    private val dao = store.dao
    val preferences = settings.data.stateIn(viewModelScope, SharingStarted.Eagerly, Preferences())
    val ready = MutableStateFlow(false)
    val online = settings.online.stateIn(viewModelScope, SharingStarted.Eagerly, true)
    val repoId = saved.getStateFlow<Long?>("repo", null)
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
        viewModelScope.launch { settings.data.first(); ready.value = true }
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
        readAuth.value = id != null && id != SAMPLE && store.authorized(id)
        writeAuth.value = id != null && readAuth.value && store.authorized(id, true)
    }
    fun open(repo: Repo) {
        saved["repo"] = repo.id
        if (repo.userId != SAMPLE && repo.available) action {
            watchIssues(repo)
            if (repo.lastSyncedAt == 0L && online.value && readAuth.value) refresh(repo)
        }
    }
    fun back() { saved["repo"] = null }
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
    fun authenticate(write: Boolean, client: String? = null) = authorize(write) { login.start(write, client) { code.value = it } }

    fun authenticateInBrowser(write: Boolean, launch: (String) -> Unit) = authorize(write) {
        browser.start(write) { url -> browserWaiting.value = true; launch(url) }
    }

    private fun authorize(write: Boolean, connect: suspend () -> Unit) {
        if (authJob?.isActive == true) return
        lastAuthorizationWasForWriting = write
        authJob = viewModelScope.launch {
            authError.value = null
            authBusy.value = true
            try {
                connect()
                if (!write) back()
                val active = settings.data.first().active
                updateAuthorization(active)
                if (!write && active != null && active == preferences.value.active && syncJob?.isActive != true) refresh()
                if (write) messages.tryEmit("Issue creation enabled. Nothing will be posted automatically.")
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { authError.value = userMessage(e) }
            finally { code.value = null; browserWaiting.value = false; authBusy.value = false }
        }
    }
    fun cancelAuth() { authJob?.cancel(); authError.value = null }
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

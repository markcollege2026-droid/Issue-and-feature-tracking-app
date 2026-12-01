package io.github.markcollege2026droid.issuetracker.agentb.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.RepositoryDao
import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.RepositoryWithCounts
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.UserEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.preferences.AppPreferences
import io.github.markcollege2026droid.issuetracker.agentb.data.remote.SyncResult
import io.github.markcollege2026droid.issuetracker.agentb.data.repository.AuthRepository
import io.github.markcollege2026droid.issuetracker.agentb.data.repository.GitHubSyncRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class VisibilityFilter(val label: String) {
    ALL("All"),
    PUBLIC("Public"),
    PRIVATE("Private")
}

enum class TrackedFilter(val label: String) {
    ALL("All"),
    HAS_TRACKED("Tracked"),
    HAS_HEAVY_BUGS("Heavy Bugs"),
    HAS_FEATURES("Features"),
    HAS_REMOVALS("Removals")
}

enum class RepoSortOption(val label: String) {
    UPDATED_DESC("Recently Updated"),
    NAME_ASC("Name (A-Z)"),
    ISSUES_DESC("Open Issues"),
    TRACKED_DESC("Tracked Items")
}

data class HomeFilterState(
    val query: String = "",
    val ownerFilter: String? = null,
    val languageFilter: String? = null,
    val visibilityFilter: VisibilityFilter = VisibilityFilter.ALL,
    val trackedFilter: TrackedFilter = TrackedFilter.ALL,
    val sortOption: RepoSortOption = RepoSortOption.UPDATED_DESC
)

data class HomeUiState(
    val activeUser: UserEntity? = null,
    val repositories: List<RepositoryWithCounts> = emptyList(),
    val availableOwners: List<String> = emptyList(),
    val availableLanguages: List<String> = emptyList(),
    val filter: HomeFilterState = HomeFilterState(),
    val isRefreshing: Boolean = false,
    val isOffline: Boolean = false,
    val errorMessage: String? = null,
    val requiresReauth: Boolean = false
)

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val repositoryDao: RepositoryDao,
    private val authRepository: AuthRepository,
    private val syncRepository: GitHubSyncRepository,
    appPreferences: AppPreferences
) : ViewModel() {

    private val filterState = MutableStateFlow(HomeFilterState())
    private val syncMetaState = MutableStateFlow(SyncMeta())

    private data class SyncMeta(
        val isRefreshing: Boolean = false,
        val isOffline: Boolean = false,
        val errorMessage: String? = null,
        val requiresReauth: Boolean = false
    )

    @OptIn(ExperimentalCoroutinesApi::class)
    private val rawRepos = appPreferences.activeAccountGithubId.flatMapLatest { accountId ->
        if (accountId == null) flowOf(emptyList()) else repositoryDao.observeRepositoriesWithCounts(accountId)
    }

    val uiState: StateFlow<HomeUiState> = combine(
        authRepository.activeUser,
        rawRepos,
        filterState,
        syncMetaState
    ) { user, repos, filter, meta ->
        val owners = repos.map { it.repository.owner }.distinct().sorted()
        val languages = repos.mapNotNull { it.repository.language }.distinct().sorted()
        val filtered = applyFiltersAndSort(repos, filter)
        HomeUiState(
            activeUser = user,
            repositories = filtered,
            availableOwners = owners,
            availableLanguages = languages,
            filter = filter,
            isRefreshing = meta.isRefreshing,
            isOffline = meta.isOffline,
            errorMessage = meta.errorMessage,
            requiresReauth = meta.requiresReauth
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), HomeUiState())

    init {
        refreshRepositories()
    }

    fun refreshRepositories() {
        viewModelScope.launch {
            syncMetaState.update { it.copy(isRefreshing = true, errorMessage = null, requiresReauth = false) }
            when (val result = syncRepository.syncRepositories()) {
                is SyncResult.Success -> syncMetaState.update {
                    it.copy(isRefreshing = false, isOffline = false, errorMessage = null)
                }
                is SyncResult.NetworkError -> syncMetaState.update {
                    it.copy(isRefreshing = false, isOffline = true, errorMessage = result.message)
                }
                is SyncResult.Unauthorized -> syncMetaState.update {
                    it.copy(isRefreshing = false, requiresReauth = true, errorMessage = result.message)
                }
                is SyncResult.RateLimited -> syncMetaState.update {
                    it.copy(isRefreshing = false, errorMessage = result.message)
                }
                is SyncResult.Error -> syncMetaState.update {
                    it.copy(isRefreshing = false, errorMessage = result.message)
                }
            }
        }
    }

    fun onQueryChanged(query: String) = filterState.update { it.copy(query = query) }
    fun onOwnerFilterChanged(owner: String?) = filterState.update { it.copy(ownerFilter = owner) }
    fun onLanguageFilterChanged(language: String?) = filterState.update { it.copy(languageFilter = language) }
    fun onVisibilityFilterChanged(filter: VisibilityFilter) = filterState.update { it.copy(visibilityFilter = filter) }
    fun onTrackedFilterChanged(filter: TrackedFilter) = filterState.update { it.copy(trackedFilter = filter) }
    fun onSortOptionChanged(sort: RepoSortOption) = filterState.update { it.copy(sortOption = sort) }

    fun clearFilters() = filterState.update { HomeFilterState() }

    companion object {
        fun applyFiltersAndSort(
            repos: List<RepositoryWithCounts>,
            filter: HomeFilterState
        ): List<RepositoryWithCounts> {
            val q = filter.query.trim().lowercase()
            return repos.asSequence()
                .filter { item ->
                    if (q.isEmpty()) true else {
                        item.repository.name.lowercase().contains(q) ||
                            item.repository.owner.lowercase().contains(q) ||
                            (item.repository.description?.lowercase()?.contains(q) == true) ||
                            (item.repository.language?.lowercase()?.contains(q) == true)
                    }
                }
                .filter { filter.ownerFilter == null || it.repository.owner == filter.ownerFilter }
                .filter { filter.languageFilter == null || it.repository.language == filter.languageFilter }
                .filter {
                    when (filter.visibilityFilter) {
                        VisibilityFilter.ALL -> true
                        VisibilityFilter.PUBLIC -> !it.repository.isPrivate
                        VisibilityFilter.PRIVATE -> it.repository.isPrivate
                    }
                }
                .filter {
                    when (filter.trackedFilter) {
                        TrackedFilter.ALL -> true
                        TrackedFilter.HAS_TRACKED -> it.totalTrackedCount > 0
                        TrackedFilter.HAS_HEAVY_BUGS -> it.heavyBugCount > 0
                        TrackedFilter.HAS_FEATURES -> it.localFeatureCount > 0
                        TrackedFilter.HAS_REMOVALS -> it.localRemovalCount > 0
                    }
                }
                .let { seq ->
                    when (filter.sortOption) {
                        RepoSortOption.UPDATED_DESC -> seq.sortedByDescending { it.repository.remoteUpdatedAt }
                        RepoSortOption.NAME_ASC -> seq.sortedBy { it.repository.name.lowercase() }
                        RepoSortOption.ISSUES_DESC -> seq.sortedByDescending { it.repository.openIssuesCount }
                        RepoSortOption.TRACKED_DESC -> seq.sortedByDescending { it.totalTrackedCount }
                    }
                }
                .toList()
        }
    }
}

package io.github.markcollege2026droid.issuetracker.agenta.ui.home

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RepositoryWithCounts
import io.github.markcollege2026droid.issuetracker.agenta.data.remote.GitHubApiException
import io.github.markcollege2026droid.issuetracker.agenta.data.repository.AuthRepository
import io.github.markcollege2026droid.issuetracker.agenta.data.repository.GitHubSyncRepository
import io.github.markcollege2026droid.issuetracker.agenta.data.repository.PlanningRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class RepoSortOption(val label: String) {
    UPDATED("Last Updated"),
    NAME("Name (A-Z)"),
    ISSUES("Open Issues"),
    TRACKED("Tracked Items")
}

enum class VisibilityFilter(val label: String) {
    ALL("All"),
    PUBLIC("Public"),
    PRIVATE("Private")
}

data class HomeFilterState(
    val query: String = "",
    val ownerFilter: String? = null,
    val languageFilter: String? = null,
    val visibilityFilter: VisibilityFilter = VisibilityFilter.ALL,
    val onlyWithTrackedItems: Boolean = false,
    val sortOption: RepoSortOption = RepoSortOption.UPDATED
)

data class HomeUiState(
    val allRepositories: List<RepositoryWithCounts> = emptyList(),
    val filteredRepositories: List<RepositoryWithCounts> = emptyList(),
    val availableOwners: List<String> = emptyList(),
    val availableLanguages: List<String> = emptyList(),
    val filter: HomeFilterState = HomeFilterState(),
    val isSyncing: Boolean = false,
    val isOffline: Boolean = false,
    val errorMessage: String? = null,
    val authExpired: Boolean = false
)

@HiltViewModel
class HomeViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    private val planningRepository: PlanningRepository,
    private val syncRepository: GitHubSyncRepository
) : ViewModel() {

    private val filterFlow = MutableStateFlow(HomeFilterState())
    private val syncingFlow = MutableStateFlow(false)
    private val offlineFlow = MutableStateFlow(false)
    private val errorFlow = MutableStateFlow<String?>(null)
    private val authExpiredFlow = MutableStateFlow(false)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val reposFlow = authRepository.activeUserFlow.flatMapLatest { user ->
        if (user == null) flowOf(emptyList())
        else planningRepository.observeRepositories(user.githubId)
    }

    val uiState: StateFlow<HomeUiState> = combine(
        reposFlow,
        filterFlow,
        syncingFlow,
        offlineFlow,
        combine(errorFlow, authExpiredFlow) { e, a -> e to a }
    ) { repos, filter, isSyncing, isOffline, (error, authExpired) ->
        val filtered = applyFiltersAndSort(repos, filter)
        HomeUiState(
            allRepositories = repos,
            filteredRepositories = filtered,
            availableOwners = repos.map { it.repository.owner }.distinct().sorted(),
            availableLanguages = repos.mapNotNull { it.repository.primaryLanguage }.distinct().sorted(),
            filter = filter,
            isSyncing = isSyncing,
            isOffline = isOffline,
            errorMessage = error,
            authExpired = authExpired
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), HomeUiState())

    fun refreshRepositories() {
        viewModelScope.launch {
            val activeUser = authRepository.activeUserFlow.first() ?: return@launch
            syncingFlow.value = true
            errorFlow.value = null
            authExpiredFlow.value = false
            val result = syncRepository.syncRepositories(activeUser.githubId)
            syncingFlow.value = false
            result.onSuccess {
                offlineFlow.value = false
            }.onFailure { err ->
                when (err) {
                    is GitHubApiException.NetworkUnavailableException -> {
                        offlineFlow.value = true
                        errorFlow.value = err.message
                    }
                    is GitHubApiException.AuthExpiredException -> {
                        authExpiredFlow.value = true
                        errorFlow.value = err.message
                    }
                    else -> {
                        errorFlow.value = err.message ?: "Failed to refresh repositories."
                    }
                }
            }
        }
    }

    fun updateQuery(query: String) {
        filterFlow.value = filterFlow.value.copy(query = query)
    }

    fun updateOwnerFilter(owner: String?) {
        filterFlow.value = filterFlow.value.copy(ownerFilter = owner)
    }

    fun updateLanguageFilter(language: String?) {
        filterFlow.value = filterFlow.value.copy(languageFilter = language)
    }

    fun updateVisibilityFilter(visibility: VisibilityFilter) {
        filterFlow.value = filterFlow.value.copy(visibilityFilter = visibility)
    }

    fun toggleTrackedOnly() {
        filterFlow.value = filterFlow.value.copy(onlyWithTrackedItems = !filterFlow.value.onlyWithTrackedItems)
    }

    fun updateSort(sort: RepoSortOption) {
        filterFlow.value = filterFlow.value.copy(sortOption = sort)
    }

    fun clearFilters() {
        filterFlow.value = HomeFilterState()
    }

    fun dismissError() {
        errorFlow.value = null
    }

    companion object {
        fun applyFiltersAndSort(
            repos: List<RepositoryWithCounts>,
            filter: HomeFilterState
        ): List<RepositoryWithCounts> {
            val q = filter.query.trim().lowercase()
            val filtered = repos.filter { item ->
                val repo = item.repository
                val matchesQuery = q.isEmpty() ||
                    repo.name.lowercase().contains(q) ||
                    repo.owner.lowercase().contains(q) ||
                    (repo.description?.lowercase()?.contains(q) == true)
                val matchesOwner = filter.ownerFilter == null || repo.owner == filter.ownerFilter
                val matchesLang = filter.languageFilter == null || repo.primaryLanguage == filter.languageFilter
                val matchesVisibility = when (filter.visibilityFilter) {
                    VisibilityFilter.ALL -> true
                    VisibilityFilter.PUBLIC -> !repo.isPrivate
                    VisibilityFilter.PRIVATE -> repo.isPrivate
                }
                val matchesTracked = !filter.onlyWithTrackedItems || item.totalTrackedCount > 0
                matchesQuery && matchesOwner && matchesLang && matchesVisibility && matchesTracked
            }
            return when (filter.sortOption) {
                RepoSortOption.UPDATED -> filtered.sortedByDescending { it.repository.updatedAt }
                RepoSortOption.NAME -> filtered.sortedBy { it.repository.name.lowercase() }
                RepoSortOption.ISSUES -> filtered.sortedByDescending { it.repository.openIssuesCount }
                RepoSortOption.TRACKED -> filtered.sortedByDescending { it.totalTrackedCount }
            }
        }
    }
}

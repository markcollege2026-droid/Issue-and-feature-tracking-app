package io.github.markcollege2026droid.issuetracker.agentb.ui.repo

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.RepositoryDao
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.CategoryEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.FeatureEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.HeavyBugEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.RemovalItemEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.RepositoryEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.preferences.AppPreferences
import io.github.markcollege2026droid.issuetracker.agentb.data.remote.SyncResult
import io.github.markcollege2026droid.issuetracker.agentb.data.repository.GitHubSyncRepository
import io.github.markcollege2026droid.issuetracker.agentb.data.repository.PlanningRepository
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.BugSeverity
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.CategoryFeatureType
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.FeatureDifficulty
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.FeatureStatus
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.IssueState
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.Priority
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.RemovalRisk
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.RemovalStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

enum class RepoSection(val label: String) {
    HEAVY_BUGS("Heavy Bugs"),
    FEATURES("Features to Add"),
    REMOVALS("Things to Remove")
}

data class HeavyBugMetrics(
    val total: Int = 0,
    val critical: Int = 0,
    val open: Int = 0,
    val recentlyUpdated: Int = 0
)

data class RepositoryDetailUiState(
    val repository: RepositoryEntity? = null,
    val categories: List<CategoryEntity> = emptyList(),
    val features: List<FeatureEntity> = emptyList(),
    val removalItems: List<RemovalItemEntity> = emptyList(),
    val heavyBugs: List<HeavyBugEntity> = emptyList(),
    val heavyBugMetrics: HeavyBugMetrics = HeavyBugMetrics(),
    val issueCreationEnabled: Boolean = false,
    val isSyncing: Boolean = false,
    val snackbarMessage: String? = null
)

@HiltViewModel
class RepositoryViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    repositoryDao: RepositoryDao,
    private val syncRepository: GitHubSyncRepository,
    private val planningRepository: PlanningRepository,
    appPreferences: AppPreferences
) : ViewModel() {

    val repoId: Long = checkNotNull(savedStateHandle["repoId"])

    private val _selectedSection = MutableStateFlow(RepoSection.HEAVY_BUGS)
    val selectedSection: StateFlow<RepoSection> = _selectedSection.asStateFlow()

    // Preserved unsaved drafts across section switches
    private val _featureDraft = MutableStateFlow<FeatureEntity?>(null)
    val featureDraft: StateFlow<FeatureEntity?> = _featureDraft.asStateFlow()

    private val _removalDraft = MutableStateFlow<RemovalItemEntity?>(null)
    val removalDraft: StateFlow<RemovalItemEntity?> = _removalDraft.asStateFlow()

    private val _bugDraft = MutableStateFlow<HeavyBugEntity?>(null)
    val bugDraft: StateFlow<HeavyBugEntity?> = _bugDraft.asStateFlow()

    private val _syncUi = MutableStateFlow(SyncUi())
    private data class SyncUi(val isSyncing: Boolean = false, val snackbarMessage: String? = null)

    val uiState: StateFlow<RepositoryDetailUiState> = combine(
        repositoryDao.observeRepository(repoId),
        planningRepository.observeCategories(repoId),
        planningRepository.observeFeatures(repoId),
        planningRepository.observeRemovalItems(repoId),
        combine(
            planningRepository.observeHeavyBugs(repoId),
            appPreferences.issueCreationEnabled,
            _syncUi
        ) { bugs, issueCreation, syncUi -> Triple(bugs, issueCreation, syncUi) }
    ) { repo, categories, features, removals, (bugs, issueCreation, syncUi) ->
        val sevenDaysAgo = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
        val markedBugs = bugs.filter { it.isHeavyBug }
        val metrics = HeavyBugMetrics(
            total = markedBugs.size,
            critical = markedBugs.count { it.severity == BugSeverity.CRITICAL },
            open = markedBugs.count { it.status == IssueState.OPEN },
            recentlyUpdated = markedBugs.count { it.updatedAt >= sevenDaysAgo }
        )
        RepositoryDetailUiState(
            repository = repo,
            categories = categories,
            features = features,
            removalItems = removals,
            heavyBugs = bugs,
            heavyBugMetrics = metrics,
            issueCreationEnabled = issueCreation,
            isSyncing = syncUi.isSyncing,
            snackbarMessage = syncUi.snackbarMessage
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), RepositoryDetailUiState())

    fun selectSection(section: RepoSection) {
        _selectedSection.value = section
    }

    fun clearSnackbar() {
        _syncUi.update { it.copy(snackbarMessage = null) }
    }

    fun syncIssues() {
        viewModelScope.launch {
            _syncUi.update { it.copy(isSyncing = true, snackbarMessage = null) }
            val msg = when (val res = syncRepository.syncRepositoryIssues(repoId)) {
                is SyncResult.Success -> "Synced ${res.data} GitHub issue(s)."
                is SyncResult.NetworkError -> res.message
                is SyncResult.Unauthorized -> res.message
                is SyncResult.RateLimited -> res.message
                is SyncResult.Error -> res.message
            }
            _syncUi.update { it.copy(isSyncing = false, snackbarMessage = msg) }
        }
    }

    // --- Drafts (preserved across section switches) ---
    fun setFeatureDraft(draft: FeatureEntity?) { _featureDraft.value = draft }
    fun setRemovalDraft(draft: RemovalItemEntity?) { _removalDraft.value = draft }
    fun setBugDraft(draft: HeavyBugEntity?) { _bugDraft.value = draft }

    // --- Categories ---
    fun createCategory(name: String, type: CategoryFeatureType = CategoryFeatureType.BOTH, onCreated: (CategoryEntity) -> Unit = {}) {
        if (name.isBlank()) return
        viewModelScope.launch {
            val created = planningRepository.createCategory(repoId, name, type)
            onCreated(created)
        }
    }

    fun renameCategory(categoryId: String, newName: String) {
        if (newName.isBlank()) return
        viewModelScope.launch { planningRepository.renameCategory(categoryId, newName) }
    }

    fun mergeCategories(sourceId: String, targetId: String) {
        viewModelScope.launch {
            runCatching { planningRepository.mergeCategories(sourceId, targetId) }
                .onSuccess { _syncUi.update { it.copy(snackbarMessage = "Categories merged.") } }
                .onFailure { e -> _syncUi.update { it.copy(snackbarMessage = e.message ?: "Merge failed.") } }
        }
    }

    fun deleteCategorySafely(categoryId: String, targetCategoryId: String?) {
        viewModelScope.launch {
            runCatching { planningRepository.deleteCategorySafely(categoryId, targetCategoryId) }
                .onSuccess { _syncUi.update { it.copy(snackbarMessage = "Category deleted.") } }
                .onFailure { e -> _syncUi.update { it.copy(snackbarMessage = e.message ?: "Cannot delete category.") } }
        }
    }

    fun moveCategoryOrder(categoryId: String, moveUp: Boolean) {
        val current = uiState.value.categories.map { it.id }.toMutableList()
        val idx = current.indexOf(categoryId)
        if (idx == -1) return
        val target = if (moveUp) idx - 1 else idx + 1
        if (target !in current.indices) return
        current.add(target, current.removeAt(idx))
        viewModelScope.launch { planningRepository.reorderCategories(current) }
    }

    // --- Features ---
    fun saveFeature(feature: FeatureEntity) {
        viewModelScope.launch {
            planningRepository.saveFeature(feature)
            _featureDraft.value = null
            _syncUi.update { it.copy(snackbarMessage = "Feature saved.") }
        }
    }

    fun duplicateFeature(featureId: String) {
        viewModelScope.launch {
            planningRepository.duplicateFeature(featureId)
            _syncUi.update { it.copy(snackbarMessage = "Feature duplicated.") }
        }
    }

    fun toggleArchiveFeature(featureId: String) {
        viewModelScope.launch { planningRepository.toggleArchiveFeature(featureId) }
    }

    fun deleteFeature(featureId: String) {
        viewModelScope.launch {
            planningRepository.deleteFeature(featureId)
            _syncUi.update { it.copy(snackbarMessage = "Feature deleted.") }
        }
    }

    fun bulkUpdateFeatureStatus(ids: List<String>, status: FeatureStatus) {
        viewModelScope.launch {
            planningRepository.bulkUpdateFeatureStatus(ids, status)
            _syncUi.update { it.copy(snackbarMessage = "Updated ${ids.size} feature(s) to ${status.label}.") }
        }
    }

    fun bulkMoveFeaturesToCategory(ids: List<String>, categoryId: String) {
        viewModelScope.launch {
            planningRepository.bulkMoveFeaturesToCategory(ids, categoryId)
            _syncUi.update { it.copy(snackbarMessage = "Moved ${ids.size} feature(s).") }
        }
    }

    fun bulkArchiveFeatures(ids: List<String>, archived: Boolean) {
        viewModelScope.launch {
            planningRepository.bulkArchiveFeatures(ids, archived)
            _syncUi.update { it.copy(snackbarMessage = if (archived) "Archived ${ids.size} feature(s)." else "Unarchived ${ids.size} feature(s).") }
        }
    }

    // --- Removals ---
    fun saveRemovalItem(item: RemovalItemEntity) {
        viewModelScope.launch {
            planningRepository.saveRemovalItem(item)
            _removalDraft.value = null
            _syncUi.update { it.copy(snackbarMessage = "Removal item saved.") }
        }
    }

    fun toggleArchiveRemovalItem(itemId: String) {
        viewModelScope.launch { planningRepository.toggleArchiveRemovalItem(itemId) }
    }

    fun deleteRemovalItem(itemId: String) {
        viewModelScope.launch {
            planningRepository.deleteRemovalItem(itemId)
            _syncUi.update { it.copy(snackbarMessage = "Removal item deleted.") }
        }
    }

    // --- Heavy Bugs ---
    fun saveHeavyBug(bug: HeavyBugEntity) {
        viewModelScope.launch {
            planningRepository.saveHeavyBug(bug)
            _bugDraft.value = null
            _syncUi.update { it.copy(snackbarMessage = "Bug saved.") }
        }
    }

    fun toggleMarkAsHeavyBug(bugId: String) {
        viewModelScope.launch { planningRepository.toggleMarkAsHeavyBug(bugId) }
    }

    fun deleteHeavyBug(bugId: String) {
        viewModelScope.launch {
            planningRepository.deleteHeavyBug(bugId)
            _syncUi.update { it.copy(snackbarMessage = "Bug deleted.") }
        }
    }

    fun publishHeavyBugToGitHub(bugId: String) {
        viewModelScope.launch {
            _syncUi.update { it.copy(isSyncing = true) }
            val msg = when (val res = syncRepository.publishHeavyBugToGitHub(bugId)) {
                is SyncResult.Success -> "Published as GitHub issue #${res.data.issueNumber}."
                is SyncResult.Unauthorized -> res.message
                is SyncResult.RateLimited -> res.message
                is SyncResult.NetworkError -> res.message
                is SyncResult.Error -> res.message
            }
            _syncUi.update { it.copy(isSyncing = false, snackbarMessage = msg) }
        }
    }

    fun newDefaultFeature(categoryId: String, difficulty: FeatureDifficulty = FeatureDifficulty.SIMPLE): FeatureEntity {
        return FeatureEntity(
            repositoryId = repoId,
            categoryId = categoryId,
            title = "",
            difficulty = difficulty,
            status = FeatureStatus.IDEA,
            priority = Priority.MEDIUM
        )
    }

    fun newDefaultRemoval(): RemovalItemEntity {
        return RemovalItemEntity(
            repositoryId = repoId,
            title = "",
            risk = RemovalRisk.MEDIUM,
            status = RemovalStatus.PROPOSED
        )
    }

    fun newDefaultHeavyBug(): HeavyBugEntity {
        return HeavyBugEntity(
            repositoryId = repoId,
            title = "",
            isHeavyBug = true,
            severity = BugSeverity.HIGH,
            status = IssueState.OPEN
        )
    }
}

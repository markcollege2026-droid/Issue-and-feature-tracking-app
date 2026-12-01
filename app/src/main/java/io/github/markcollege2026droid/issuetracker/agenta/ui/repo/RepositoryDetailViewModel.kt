package io.github.markcollege2026droid.issuetracker.agenta.ui.repo

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.BugSeverity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.CategoryEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.FeatureDifficulty
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.FeatureEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.FeatureStatus
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.HeavyBugEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.ItemLinkEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.Priority
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RemovalItemEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RemovalRisk
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RemovalStatus
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RepositoryEntity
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

enum class RepoSection(val label: String) {
    HEAVY_BUGS("Heavy Bugs"),
    FEATURES("Features to Add"),
    REMOVALS("Things to Remove")
}

data class HeavyBugMetrics(
    val totalHeavy: Int = 0,
    val critical: Int = 0,
    val open: Int = 0,
    val recentlyUpdated: Int = 0
)

data class RepoDetailUiState(
    val repository: RepositoryEntity? = null,
    val selectedSection: RepoSection = RepoSection.HEAVY_BUGS,
    val categories: List<CategoryEntity> = emptyList(),
    val features: List<FeatureEntity> = emptyList(),
    val removalItems: List<RemovalItemEntity> = emptyList(),
    val heavyBugs: List<HeavyBugEntity> = emptyList(),
    val links: List<ItemLinkEntity> = emptyList(),
    val bugMetrics: HeavyBugMetrics = HeavyBugMetrics(),
    val allowGitHubIssueCreation: Boolean = false,
    val isSyncing: Boolean = false,
    val message: String? = null,
    val errorMessage: String? = null
)

@HiltViewModel
class RepositoryDetailViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val authRepository: AuthRepository,
    private val planningRepository: PlanningRepository,
    private val syncRepository: GitHubSyncRepository
) : ViewModel() {

    val repoId: Long = checkNotNull(savedStateHandle.get<Long>("repoId"))

    private val sectionFlow = MutableStateFlow(RepoSection.HEAVY_BUGS)
    private val syncingFlow = MutableStateFlow(false)
    private val messageFlow = MutableStateFlow<String?>(null)
    private val errorFlow = MutableStateFlow<String?>(null)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val accountIdFlow = authRepository.activeUserFlow.flatMapLatest { flowOf(it?.githubId) }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val repoFlow = accountIdFlow.flatMapLatest { accId ->
        if (accId == null) flowOf(null) else planningRepository.observeRepository(repoId, accId)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val categoriesFlow = accountIdFlow.flatMapLatest { accId ->
        if (accId == null) flowOf(emptyList()) else planningRepository.observeCategories(repoId, accId)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val featuresFlow = accountIdFlow.flatMapLatest { accId ->
        if (accId == null) flowOf(emptyList()) else planningRepository.observeFeatures(repoId, accId)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val removalsFlow = accountIdFlow.flatMapLatest { accId ->
        if (accId == null) flowOf(emptyList()) else planningRepository.observeRemovalItems(repoId, accId)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val bugsFlow = accountIdFlow.flatMapLatest { accId ->
        if (accId == null) flowOf(emptyList()) else planningRepository.observeHeavyBugs(repoId, accId)
    }

    private val linksFlow = planningRepository.observeLinks(repoId)

    val uiState: StateFlow<RepoDetailUiState> = combine(
        combine(repoFlow, sectionFlow, categoriesFlow, featuresFlow) { r, s, c, f -> Quad(r, s, c, f) },
        combine(removalsFlow, bugsFlow, linksFlow, authRepository.settingsFlow) { rm, b, l, st -> Quad(rm, b, l, st) },
        combine(syncingFlow, messageFlow, errorFlow) { sy, m, e -> Triple(sy, m, e) }
    ) { (repo, section, categories, features), (removals, bugs, links, settings), (syncing, msg, err) ->
        val sevenDaysAgo = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
        val heavyOnly = bugs.filter { it.isHeavyBug }
        val metrics = HeavyBugMetrics(
            totalHeavy = heavyOnly.size,
            critical = heavyOnly.count { it.severity == BugSeverity.CRITICAL },
            open = heavyOnly.count { it.githubState == "open" },
            recentlyUpdated = heavyOnly.count { it.updatedAt >= sevenDaysAgo }
        )
        RepoDetailUiState(
            repository = repo,
            selectedSection = section,
            categories = categories,
            features = features,
            removalItems = removals,
            heavyBugs = bugs,
            links = links,
            bugMetrics = metrics,
            allowGitHubIssueCreation = settings.allowGitHubIssueCreation,
            isSyncing = syncing,
            message = msg,
            errorMessage = err
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), RepoDetailUiState())

    fun selectSection(section: RepoSection) {
        sectionFlow.value = section
    }

    fun syncIssues() {
        viewModelScope.launch {
            val repo = repoFlow.first() ?: return@launch
            syncingFlow.value = true
            errorFlow.value = null
            val result = syncRepository.syncRepositoryIssues(repo)
            syncingFlow.value = false
            result.onSuccess { count ->
                messageFlow.value = "Synced $count GitHub issues."
            }.onFailure { err ->
                errorFlow.value = err.message ?: "Issue sync failed."
            }
        }
    }

    // --- Categories ---
    fun createCategory(name: String, type: FeatureDifficulty, onCreated: (CategoryEntity) -> Unit = {}) {
        viewModelScope.launch {
            val accId = accountIdFlow.first() ?: return@launch
            runCatching {
                planningRepository.createCategory(repoId, accId, name, type)
            }.onSuccess { cat ->
                messageFlow.value = "Category '${cat.name}' created."
                onCreated(cat)
            }.onFailure { errorFlow.value = it.message }
        }
    }

    fun renameCategory(category: CategoryEntity, newName: String) {
        viewModelScope.launch {
            runCatching { planningRepository.renameCategory(category, newName) }
                .onFailure { errorFlow.value = it.message }
        }
    }

    fun mergeCategories(sourceId: String, targetId: String) {
        viewModelScope.launch {
            runCatching { planningRepository.mergeCategories(sourceId, targetId) }
                .onSuccess { messageFlow.value = "Categories merged." }
                .onFailure { errorFlow.value = it.message }
        }
    }

    fun deleteCategorySafely(categoryId: String, reassignToId: String?) {
        viewModelScope.launch {
            runCatching { planningRepository.deleteCategorySafely(categoryId, reassignToId) }
                .onSuccess { messageFlow.value = "Category deleted." }
                .onFailure { errorFlow.value = it.message }
        }
    }

    fun reorderCategories(ordered: List<CategoryEntity>) {
        viewModelScope.launch { planningRepository.reorderCategories(ordered) }
    }

    // --- Features ---
    fun saveFeature(feature: FeatureEntity) {
        viewModelScope.launch {
            runCatching { planningRepository.saveFeature(feature) }
                .onSuccess { messageFlow.value = "Feature saved." }
                .onFailure { errorFlow.value = it.message }
        }
    }

    fun createQuickFeature(
        title: String,
        categoryId: String,
        difficulty: FeatureDifficulty = FeatureDifficulty.SIMPLE,
        status: FeatureStatus = FeatureStatus.IDEA,
        priority: Priority = Priority.MEDIUM,
        description: String = "",
        notes: String = "",
        estimatedEffort: String = "",
        targetVersion: String = "",
        linkedIssueOrPr: String = "",
        acceptanceCriteria: String = "",
        problemOrGoal: String = "",
        proposedApproach: String = "",
        affectedAreas: String = "",
        dependencies: String = ""
    ) {
        viewModelScope.launch {
            val accId = accountIdFlow.first() ?: return@launch
            val entity = FeatureEntity(
                repositoryId = repoId,
                accountGithubId = accId,
                title = title,
                description = description,
                difficulty = difficulty,
                categoryId = categoryId,
                status = status,
                priority = priority,
                estimatedEffort = estimatedEffort,
                targetVersion = targetVersion,
                linkedIssueOrPr = linkedIssueOrPr,
                notes = notes,
                acceptanceCriteria = acceptanceCriteria,
                problemOrGoal = problemOrGoal,
                proposedApproach = proposedApproach,
                affectedAreas = affectedAreas,
                dependencies = dependencies
            )
            runCatching { planningRepository.saveFeature(entity) }
                .onSuccess { messageFlow.value = "Feature '${entity.title.trim()}' saved." }
                .onFailure { errorFlow.value = it.message }
        }
    }

    fun duplicateFeature(feature: FeatureEntity) {
        viewModelScope.launch {
            planningRepository.duplicateFeature(feature)
            messageFlow.value = "Feature duplicated."
        }
    }

    fun moveFeatureToCategory(featureId: String, targetCategoryId: String) {
        viewModelScope.launch { planningRepository.moveFeatureToCategory(featureId, targetCategoryId) }
    }

    fun setFeaturesArchived(ids: List<String>, archived: Boolean) {
        viewModelScope.launch {
            planningRepository.setFeaturesArchived(ids, archived)
            messageFlow.value = if (archived) "Archived ${ids.size} item(s)." else "Restored ${ids.size} item(s)."
        }
    }

    fun bulkUpdateFeatureStatus(ids: List<String>, status: FeatureStatus) {
        viewModelScope.launch {
            planningRepository.bulkUpdateFeatureStatus(ids, status)
            messageFlow.value = "Updated ${ids.size} feature(s) to ${status.label}."
        }
    }

    fun deleteFeatures(ids: List<String>) {
        viewModelScope.launch {
            planningRepository.deleteFeatures(ids)
            messageFlow.value = "Deleted ${ids.size} feature(s)."
        }
    }

    // --- Removals ---
    fun saveRemovalItem(item: RemovalItemEntity) {
        viewModelScope.launch {
            runCatching { planningRepository.saveRemovalItem(item) }
                .onSuccess { messageFlow.value = "Removal item saved." }
                .onFailure { errorFlow.value = it.message }
        }
    }

    fun createRemovalItem(
        title: String,
        description: String,
        reason: String,
        risk: RemovalRisk,
        status: RemovalStatus,
        affectedComponent: String,
        replacementBehavior: String,
        linkedIssueOrPr: String,
        notes: String
    ) {
        viewModelScope.launch {
            val accId = accountIdFlow.first() ?: return@launch
            val entity = RemovalItemEntity(
                repositoryId = repoId,
                accountGithubId = accId,
                title = title,
                description = description,
                reason = reason,
                risk = risk,
                status = status,
                affectedComponent = affectedComponent,
                replacementBehavior = replacementBehavior,
                linkedIssueOrPr = linkedIssueOrPr,
                notes = notes
            )
            runCatching { planningRepository.saveRemovalItem(entity) }
                .onSuccess { messageFlow.value = "Removal item created." }
                .onFailure { errorFlow.value = it.message }
        }
    }

    fun deleteRemovalItem(item: RemovalItemEntity) {
        viewModelScope.launch {
            planningRepository.deleteRemovalItem(item)
            messageFlow.value = "Removal item permanently deleted."
        }
    }

    // --- Heavy Bugs ---
    fun saveHeavyBug(bug: HeavyBugEntity) {
        viewModelScope.launch {
            runCatching { planningRepository.saveHeavyBug(bug) }
                .onSuccess { messageFlow.value = "Heavy bug saved." }
                .onFailure { errorFlow.value = it.message }
        }
    }

    fun createLocalHeavyBug(
        title: String,
        description: String,
        severity: BugSeverity,
        impactNotes: String,
        reproductionSteps: String,
        notes: String
    ) {
        viewModelScope.launch {
            val accId = accountIdFlow.first() ?: return@launch
            val bug = HeavyBugEntity(
                repositoryId = repoId,
                accountGithubId = accId,
                title = title,
                description = description,
                severity = severity,
                impactNotes = impactNotes,
                reproductionSteps = reproductionSteps,
                notes = notes,
                isHeavyBug = true
            )
            runCatching { planningRepository.saveHeavyBug(bug) }
                .onSuccess { messageFlow.value = "Local heavy bug created." }
                .onFailure { errorFlow.value = it.message }
        }
    }

    fun toggleHeavyBug(bug: HeavyBugEntity, isHeavy: Boolean) {
        viewModelScope.launch { planningRepository.toggleHeavyBugFlag(bug, isHeavy) }
    }

    fun deleteHeavyBug(bug: HeavyBugEntity) {
        viewModelScope.launch {
            planningRepository.deleteHeavyBug(bug)
            messageFlow.value = "Bug deleted."
        }
    }

    fun createGitHubIssueForBug(bug: HeavyBugEntity) {
        viewModelScope.launch {
            val repo = repoFlow.first() ?: return@launch
            val allowed = authRepository.settingsFlow.first().allowGitHubIssueCreation
            syncingFlow.value = true
            val result = syncRepository.createGitHubIssueForHeavyBug(repo, bug, allowed)
            syncingFlow.value = false
            result.onSuccess { updated ->
                messageFlow.value = "Created GitHub issue #${updated.githubIssueNumber}."
            }.onFailure { err ->
                errorFlow.value = err.message ?: "Failed to create GitHub issue."
            }
        }
    }

    fun clearMessages() {
        messageFlow.value = null
        errorFlow.value = null
    }

    private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
}

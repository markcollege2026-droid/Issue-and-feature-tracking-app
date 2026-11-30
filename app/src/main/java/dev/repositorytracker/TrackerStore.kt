package dev.repositorytracker

import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class TrackerStore @Inject constructor(private val db: TrackerDatabase, private val api: GithubApi,
    private val vault: TokenVault, private val settings: Settings) {
    val dao get() = db.dao()
    private val remote = Mutex()
    private var retryAt = 0L

    suspend fun authorized(user: Long, write: Boolean = false) = withContext(Dispatchers.IO) { vault.get(user, write) != null }
    suspend fun disconnect(user: Long, writeOnly: Boolean) = remote.withLock {
        withContext(Dispatchers.IO) {
            vault.clear(user, true)
            if (!writeOnly) vault.clear(user, false)
        }
        if (!writeOnly) settings.account(null)
    }
    private suspend fun <T> authenticated(user: Long, write: Boolean = false, block: suspend (String) -> T): T {
        if (now() < retryAt) throw GitFailure(429, retryAt)
        val token = withContext(Dispatchers.IO) { vault.get(user, write) } ?: throw GitFailure(401)
        return try { block(auth(token)) } catch (e: GitFailure) {
            if (e.status == 401) withContext(Dispatchers.IO) { vault.clearIfMatching(user, write, token) }
            e.retryAt?.let { retryAt = it }
            throw e
        }
    }
    suspend fun refreshWorkspace(user: Long) = remote.withLock {
        authenticated(user) { bearer ->
            refreshRepos(user, bearer)
            for (repo in dao.watchedRepos(user)) {
                try { refreshIssues(repo, bearer) }
                catch (e: GitFailure) { if (e.status !in listOf(403, 404, 410)) throw e }
            }
        }
    }
    suspend fun syncRepos(user: Long) = remote.withLock { authenticated(user) { refreshRepos(user, it) } }
    private suspend fun refreshRepos(user: Long, bearer: String) {
        val list = pages({ api.repos(bearer) }, { api.repoPage(it, bearer) }).distinctBy { it.id }
        db.withTransaction {
            val known = dao.repos(user).first().associateBy { it.id }
            dao.hideRepos(user)
            dao.saveRepos(list.map { Repo(user, it.id, it.owner.login, it.name, it.description,
                it.visibility ?: if (it.privateRepo) "private" else "public", it.language, it.url,
                it.openIssues, githubTime(it.updated), known[it.id]?.lastSyncedAt ?: 0, watchIssues = known[it.id]?.watchIssues ?: false) })
        }
    }
    suspend fun watchIssues(repo: Repo) = dao.watchIssues(repo.userId, repo.id)
    suspend fun syncIssues(repo: Repo) = remote.withLock {
        authenticated(repo.userId) { refreshIssues(dao.repo(repo.userId, repo.id) ?: repo, it) }
    }
    private suspend fun refreshIssues(repo: Repo, bearer: String) {
        val rows = pages({ api.issues(bearer, repo.owner, repo.name) }, { api.issuePage(it, bearer) })
            .distinctBy { it.id }.map { it.local(repo.key) }
        // Replace the snapshot only after all pages succeed. Issue metadata and editable triage notes never overwrite each other.
        db.withTransaction {
            dao.clearIssues(repo.userId, repo.id)
            dao.saveIssues(rows)
            dao.markSynced(repo.userId, repo.id, now())
        }
    }
    suspend fun publish(repo: Repo, bug: HeavyBug) = remote.withLock {
        if (!repo.available || repo.userId == SAMPLE || repo.userId != bug.userId || repo.id != bug.repoId ||
            settings.data.first().active != repo.userId) throw UserError("This repository is not connected.")
        val current = dao.bugs(repo.userId).first().firstOrNull { it.id == bug.id }
            ?: throw UserError("This bug no longer exists.")
        if (current.issueId != null || current.archived) throw UserError("Only unlinked, active bugs can be published.")
        authenticated(repo.userId, write = true) { bearer ->
            val body = buildString {
                append(current.description)
                append("\n\nSeverity: ${current.severity}")
                if (current.steps.isNotBlank()) append("\n\n## Reproduction steps\n${current.steps}")
                if (current.notes.isNotBlank()) append("\n\n## Impact and notes\n${current.notes}")
            }
            // Never retry POST automatically: a transport failure can happen after GitHub creates the issue.
            val issue = try { api.createIssue(bearer, repo.owner, repo.name, NewIssue(current.title, body)).checked().local(repo.key) }
                catch (_: java.io.IOException) { throw UserError("GitHub may have created the issue. Refresh and check GitHub before retrying.") }
            db.withTransaction {
                dao.saveIssues(listOf(issue))
                dao.attachIssue(current.id, issue.id, issue.number, issue.url)
                dao.saveLinks(listOf(Link(userId = current.userId, repoId = current.repoId, sourceId = current.id,
                    target = issue.url, relationship = "GitHub issue")))
            }
        }
    }
    private suspend fun category(key: RepoKey, value: String, type: String = ADD): Category {
        val name = value.trim().take(80)
        val nameKey = "$type:${categoryKey(name)}"
        return dao.category(key.userId, key.repoId, nameKey) ?: Category(userId = key.userId, repoId = key.repoId,
            name = name, nameKey = nameKey, type = type).also { dao.saveCategory(it) }
    }
    suspend fun createCategory(key: RepoKey, name: String) = db.withTransaction {
        if (name.isBlank()) throw UserError("Enter a category name.")
        category(key, name)
    }
    suspend fun rename(value: Category, name: String) = db.withTransaction {
        val clean = name.trim().take(80)
        if (clean.isEmpty()) throw UserError("Enter a category name.")
        val key = "$ADD:${categoryKey(clean)}"
        if (dao.category(value.userId, value.repoId, key)?.id?.let { it != value.id } == true) throw UserError("That name already exists. Merge the categories instead.")
        dao.saveCategory(value.copy(name = clean, nameKey = key))
    }
    suspend fun merge(value: Category, destination: Category?) = db.withTransaction {
        val target = destination ?: category(RepoKey(value.userId, value.repoId), "Uncategorized")
        if (target.id == value.id) throw UserError("Choose another category before deleting the default category.")
        require(target.userId == value.userId && target.repoId == value.repoId && target.type == value.type)
        dao.moveCategory(value.userId, value.repoId, value.id, target.id, now())
        dao.deleteCategory(value)
    }
    suspend fun reorderCategories(categories: List<Category>, id: String, delta: Int) = db.withTransaction {
        swap(categories, id, delta) { it.id }.forEachIndexed { i, c -> dao.saveCategory(c.copy(sortOrder = i.toLong())) }
    }
    suspend fun reorderFeatures(features: List<Feature>, id: String, delta: Int) = db.withTransaction {
        dao.saveFeatures(swap(features, id, delta) { it.id }.mapIndexed { i, f -> f.copy(sortOrder = i.toLong()) })
    }
    suspend fun save(item: Feature, categoryName: String) = db.withTransaction {
        val name = if (item.type == REMOVE) "Removal backlog" else categoryName.ifBlank { "Uncategorized" }
        val errors = featureErrors(item, name)
        if (errors.isNotEmpty()) throw UserError("Check: ${errors.joinToString()}.")
        val c = category(RepoKey(item.userId, item.repoId), name, item.type)
        persist(item.copy(title = item.title.trim(), githubUrl = item.githubUrl.trim(), categoryId = c.id, updatedAt = now()))
    }
    private suspend fun persist(item: Feature) {
        dao.saveFeatures(listOf(item))
        links(item.userId, item.repoId, item.id, listOfNotNull(
            item.githubUrl.takeIf(String::isNotBlank)?.let { it to "GitHub issue or pull request" },
            item.linkedSimpleId?.let { it to "Simple feature" }))
    }
    suspend fun bulk(items: List<Feature>, status: String? = null, difficulty: String? = null, category: Category? = null, archived: Boolean? = null) = db.withTransaction {
        val changed = items.map { it.copy(status = status ?: it.status, difficulty = difficulty ?: it.difficulty,
            categoryId = category?.id ?: it.categoryId, archived = archived ?: it.archived, updatedAt = now()) }
        if (difficulty != null && changed.any { featureErrors(it, "Assigned").isNotEmpty() }) throw UserError("Add the required planning details in the editor before assigning Hard difficulty.")
        dao.saveFeatures(changed)
    }
    suspend fun delete(items: List<Feature>) = db.withTransaction {
        if (items.any { it.type == REMOVE && !it.archived }) throw UserError("Archive removal items before deleting them.")
        items.forEach {
            dao.clearLinks(it.id)
            dao.clearTargetLinks(it.userId, it.repoId, it.id)
            dao.unlinkFeature(it.userId, it.repoId, it.id)
            dao.unlinkBug(it.userId, it.repoId, it.id)
        }
        dao.deleteFeatures(items)
    }
    suspend fun mark(issue: RemoteIssue) = db.withTransaction {
        if (dao.findBug(issue.userId, issue.repoId, issue.id) == null) saveBugInternal(HeavyBug(userId = issue.userId, repoId = issue.repoId,
            issueId = issue.id, issueNumber = issue.number, issueUrl = issue.url, title = issue.title,
            description = issue.description, status = issue.status, createdAt = issue.createdAt, syncStatus = "Synced"))
    }
    suspend fun saveBug(bug: HeavyBug) = db.withTransaction {
        if (bug.title.isBlank()) throw UserError("Enter a title.")
        val current = dao.bugs(bug.userId).first().firstOrNull { it.id == bug.id }
        // A publish finishing while the editor was open must not be accidentally undone.
        val value = if (current?.issueId != null) bug.copy(issueId = current.issueId, issueNumber = current.issueNumber,
            issueUrl = current.issueUrl, syncStatus = current.syncStatus) else bug
        saveBugInternal(value.copy(title = value.title.trim(), updatedAt = now()))
    }
    private suspend fun saveBugInternal(bug: HeavyBug) {
        dao.saveBug(bug)
        links(bug.userId, bug.repoId, bug.id, listOfNotNull(bug.issueUrl?.let { it to "GitHub issue" },
            bug.linkedItemId?.let { it to "Tracked item" }))
    }
    private suspend fun links(user: Long, repo: Long, source: String, targets: List<Pair<String, String>>) {
        dao.clearLinks(source)
        if (targets.isNotEmpty()) dao.saveLinks(targets.map { Link(userId = user, repoId = repo, sourceId = source,
            target = it.first, relationship = it.second) })
    }
    suspend fun sample() {
        db.withTransaction {
            if (dao.user(SAMPLE).first() != null) return@withTransaction
            dao.saveUser(User(SAMPLE, "studio-labs", null))
            val ago = now() - 86_400_000L
            val repos = listOf(
                Repo(SAMPLE, -101, "studio-labs", "Timer App", "A focused timer for deeper work.", "private", "Kotlin", "", 4, now()),
                Repo(SAMPLE, -102, "studio-labs", "Design System", "Shared components and design tokens for our apps.", "public", "TypeScript", "", 2, ago),
                Repo(SAMPLE, -103, "studio-labs", "Pocket Notes", "A minimal, offline notebook for everyday ideas.", "private", "Kotlin", "", 0, ago - 86_400_000L),
                Repo(SAMPLE, -104, "studio-labs", "Launch Tools", "Small utilities that make releases easier.", "public", "Python", "", 1, ago - 172_800_000L))
            dao.saveRepos(repos)
            val key = repos.first().key
            val timers = category(key, "Timers")
            val ui = category(key, "Interface")
            category(key, "Notifications")
            val removals = category(key, "Removal backlog", REMOVE)
            val simple = Feature(userId = SAMPLE, repoId = key.repoId, title = "Change default timer duration", categoryId = timers.id,
                notes = "Change the default from 5 minutes to 10 minutes.")
            persist(simple)
            persist(simple.copy(id = uuid(), title = "Add custom timer labels", categoryId = ui.id, status = "Planned", notes = ""))
            persist(simple.copy(id = uuid(), title = "Allow multiple simultaneous timers", difficulty = "Hard", status = "Planned",
                goal = "Track more than one activity at once.", approach = "Store independent timer state.", area = "Timer and notifications",
                effort = "1 sprint", criteria = "Two timers can run and finish independently.", notes = "", linkedSimpleId = simple.id))
            persist(Feature(userId = SAMPLE, repoId = key.repoId, categoryId = removals.id, type = REMOVE,
                title = "Retire the legacy timer preset", status = "Proposed", reason = "The new preset editor replaces it."))
            saveBugInternal(HeavyBug(userId = SAMPLE, repoId = key.repoId, title = "Timer resets after screen rotation",
                severity = "Critical", notes = "The running session is lost on rotation.", linkedItemId = simple.id))
            db.dao().saveIssues(listOf(RemoteIssue(SAMPLE, key.repoId, -301, 14, "Notifications arrive late", "", "", "Open", "bug", "", "Next release", ago, ago, false)))
        }
        settings.account(SAMPLE)
    }
}

fun <T> swap(list: List<T>, id: String, delta: Int, key: (T) -> String): List<T> {
    val from = list.indexOfFirst { key(it) == id }
    val to = from + delta
    if (from !in list.indices || to !in list.indices) return list
    return list.toMutableList().apply { java.util.Collections.swap(this, from, to) }
}

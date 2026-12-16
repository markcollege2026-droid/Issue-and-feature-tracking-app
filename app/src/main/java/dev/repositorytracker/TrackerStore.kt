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
class TrackerStore @Inject internal constructor(private val db: TrackerDatabase, private val api: GithubApi,
    private val vault: GithubCredentials, private val settings: Settings, private val rotation: CredentialRefresh) {
    val dao get() = db.dao()
    // Records every locally maintained mutation for device sync; sample data is ignored there.
    internal val syncRecorder = SyncRecorder(db)
    // Transaction-scoped coordinator: owns the transaction, installs triggers, settles gaps,
    // baselines sealed records and records every journaled write of the block.
    private val eventRecorder = SyncEventRecorder(db)
    private val remote = Mutex()
    // Order account changes with refresh and publication; a queued operation rechecks its account.
    internal suspend fun <T> accountTransition(block: suspend () -> T): T = remote.withLock { block() }
    private var retryAt = 0L

    private suspend fun load(user: Long, write: Boolean) = withContext(Dispatchers.IO) { vault.load(user, write) }
    internal suspend fun method(user: Long) = load(user, false)?.method
    suspend fun authorized(user: Long, write: Boolean = false): Boolean {
        val read = load(user, false) ?: return false
        if (!write) return true
        return if (read.method == AuthMethod.PAT) read.publish else load(user, true) != null
    }
    internal suspend fun setPatPublish(user: Long, enabled: Boolean) = remote.withLock {
        if (settings.data.first().active != user) throw UserError("The active account changed.")
        val current = load(user, false)?.takeIf { it.method == AuthMethod.PAT } ?: throw GitFailure(401)
        withContext(Dispatchers.IO) { vault.save(user, false, current.publishing(enabled)) }
    }
    suspend fun disconnect(user: Long, writeOnly: Boolean) = remote.withLock {
        withContext(Dispatchers.IO) {
            vault.clear(user, true)
            if (!writeOnly) vault.clear(user, false)
            else vault.load(user, false)?.takeIf { it.method == AuthMethod.PAT }?.let { vault.save(user, false, it.publishing(false)) }
        }
        if (!writeOnly && settings.data.first().active == user) settings.account(null)
    }
    // Called under the same remote mutex by UI, worker, and publication. Commit the rotated pair
    // together before verification, so a cancelled caller or temporary /user outage cannot lose it.
    private suspend fun rotate(user: Long, slot: Boolean, old: Credential): Credential =
        withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
            val next = try { rotation.rotate(old, slot) } catch (e: GitFailure) {
                if (e.status == 401) vault.clearIfMatching(user, slot, old.access)
                throw e
            }
            vault.save(user, slot, next)
            next
        }

    private suspend fun verify(user: Long, slot: Boolean, current: Credential): Credential {
        val identity = try { retryRead { api.user(auth(current.access)).checked() } } catch (e: GitFailure) {
            if (e.status == 401) withContext(Dispatchers.IO) { vault.clearIfMatching(user, slot, current.access) }
            throw e
        }
        if (identity.id != user) {
            withContext(Dispatchers.IO) { vault.clearIfMatching(user, slot, current.access) }
            throw UserError("GitHub returned a different account. Reconnect before continuing.")
        }
        return current.verified().also { withContext(Dispatchers.IO) { vault.save(user, slot, it) } }
    }

    private suspend fun <T> authenticated(user: Long, write: Boolean = false, block: suspend (String) -> T): T {
        if (now() < retryAt) throw GitFailure(429, retryAt)
        val read = load(user, false) ?: throw GitFailure(401)
        val slot = write && read.method != AuthMethod.PAT
        if (write && !slot && !read.publish) throw UserError("Enable issue creation for this token first.")
        if (slot && (!read.verified || read.expiresAt?.let { it <= now() + 60_000 } == true)) {
            authenticated(user) { /* Keep the active read identity valid before a write. */ }
        }
        var current = (if (slot) load(user, true) else read) ?: throw GitFailure(401)
        var rotated = false
        try {
            if (current.refresh != null && current.expiresAt?.let { it <= now() + 60_000 } == true) {
                current = rotate(user, slot, current)
                rotated = true
            }
            if (!current.verified) current = verify(user, slot, current)
            try { return block(auth(current.access)) }
            catch (e: GitFailure) {
                if (e.status != 401) throw e
                if (!rotated && current.refresh != null) {
                    val next = verify(user, slot, rotate(user, slot, current))
                    if (!write) return block(auth(next.access))
                    // Do not replay mutation callbacks, even after a definitive rejection.
                    throw UserError("GitHub authorization was refreshed. Review the issue and try publishing again.")
                }
                // A single endpoint's 401 is not enough to discard an access-only credential.
                verify(user, slot, current)
                throw e
            }
        } catch (e: GitFailure) {
            e.retryAt?.let { retryAt = it }
            throw e
        }
    }
    suspend fun refreshWorkspace(user: Long) = remote.withLock {
        if (settings.data.first().active != user) return@withLock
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
        // Only linkPublishedIssue writes a canonical row; the coordinator records it and the
        // cache-only path (issues, repos, timestamps) records nothing.
        eventRecorder.local(setOf(repo.userId)) {
            dao.clearIssues(repo.userId, repo.id)
            dao.saveIssues(rows)
            val byMarker = rows.filterNot { it.pull }.mapNotNull { issue ->
                publishMarkerId(issue.description)?.let { it to issue }
            }.groupBy({ it.first }, { it.second })
            for (bug in dao.unconfirmedBugs(repo.userId, repo.id)) {
                val issue = byMarker[bug.id]?.singleOrNull() ?: continue
                if (dao.findBug(repo.userId, repo.id, issue.id) == null) linkPublishedIssue(bug, issue)
            }
            dao.markSynced(repo.userId, repo.id, now())
        }
    }
    suspend fun publish(repo: Repo, bug: Bug): Unit = remote.withLock {
        val destination = dao.repo(repo.userId, repo.id)?.takeIf { it.available }
        if (destination == null || repo.userId == SAMPLE || repo.userId != bug.userId || repo.id != bug.repoId ||
            settings.data.first().active != repo.userId) throw UserError("This repository is not connected.")
        if (!authorized(repo.userId)) throw UserError("Reconnect the read account before publishing.")
        val current = dao.bug(bug.id)?.takeIf { it.userId == repo.userId && it.repoId == repo.id }
            ?: throw UserError("This bug no longer exists.")
        if (current.issueId != null || current.archived) throw UserError("Only unlinked, active bugs can be published.")
        if (current.syncStatus == PUBLISH_UNCONFIRMED) throw UserError(publishUnconfirmedMessage)
        authenticated(repo.userId, write = true) { bearer ->
            val body = buildString {
                append(current.description)
                append("\n\nSeverity: ${current.severity}")
                if (current.steps.isNotBlank()) append("\n\n## Reproduction steps\n${current.steps}")
                if (current.notes.isNotBlank()) append("\n\n## Impact and notes\n${current.notes}")
                append("\n\n${publishMarker(current.id)}")
            }
            // Persist the guard before sending the POST, including across cancellation or
            // process death. Its own coordinator transaction commits (and records the state
            // change) before the network call; the POST itself runs outside any transaction.
            eventRecorder.local(setOf(bug.userId)) {
                dao.setPublishState(current.id, PUBLISH_UNCONFIRMED)
                dao.bug(current.id)?.let { syncRecorder.touchBug(it) }
            }
            val issue = try {
                api.createIssue(bearer, destination.owner, destination.name, NewIssue(current.title, body)).checked().local(repo.key)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: GitFailure) {
                if (!publishWasRejected(e.status)) throw UserError(publishUnconfirmedMessage)
                eventRecorder.local(setOf(bug.userId)) {
                    dao.setPublishState(current.id, "Local only")
                    dao.bug(current.id)?.let { syncRecorder.touchBug(it) }
                }
                throw e
            } catch (_: Exception) {
                throw UserError(publishUnconfirmedMessage)
            }
            // Acknowledgement: record the link in its own transaction after the POST returned.
            eventRecorder.local(setOf(bug.userId)) {
                dao.saveIssues(listOf(issue))
                linkPublishedIssue(current, issue)
            }
        }
    }
    private suspend fun linkPublishedIssue(bug: Bug, issue: RemoteIssue) {
        dao.attachIssue(bug.id, issue.id, issue.number, issue.url)
        dao.saveLinks(listOf(Link(userId = bug.userId, repoId = bug.repoId, sourceId = bug.id,
            target = issue.url, relationship = "GitHub issue")))
        dao.bug(bug.id)?.let { syncRecorder.touchBug(it) }
    }
    suspend fun resetUnconfirmedPublish(bug: Bug) = remote.withLock {
        val current = dao.bug(bug.id)
        if (current?.userId == bug.userId && current.repoId == bug.repoId && current.syncStatus == PUBLISH_UNCONFIRMED) {
            eventRecorder.local(setOf(bug.userId)) {
                dao.setPublishState(bug.id, "Local only")
                dao.bug(bug.id)?.let { syncRecorder.touchBug(it) }
            }
        }
    }
    suspend fun archiveBug(bug: Bug, archived: Boolean) = eventRecorder.local(setOf(bug.userId)) {
        dao.archiveBug(bug.id, bug.userId, bug.repoId, archived, now())
        dao.bug(bug.id)?.let { syncRecorder.touchBug(it) }
    }
    private suspend fun category(key: RepoKey, value: String, type: String = ADD): Category {
        val name = value.trim().take(80)
        val nameKey = "$type:${categoryKey(name)}"
        return dao.category(key.userId, key.repoId, nameKey) ?: Category(userId = key.userId, repoId = key.repoId,
            name = name, nameKey = nameKey, type = type).also {
            dao.saveCategory(it)
            syncRecorder.touchCategory(it)
        }
    }
    suspend fun createCategory(key: RepoKey, name: String) = eventRecorder.local(setOf(key.userId)) {
        if (name.isBlank()) throw UserError("Enter a category name.")
        category(key, name)
    }
    suspend fun rename(value: Category, name: String) = eventRecorder.local(setOf(value.userId)) {
        val current = dao.ownedCategory(value.id, value.userId, value.repoId) ?: throw UserError("This category no longer exists.")
        val clean = name.trim().take(80)
        if (clean.isEmpty()) throw UserError("Enter a category name.")
        val key = "$ADD:${categoryKey(clean)}"
        if (dao.category(value.userId, value.repoId, key)?.id?.let { it != value.id } == true) throw UserError("That name already exists. Merge the categories instead.")
        val renamed = current.copy(name = clean, nameKey = key)
        dao.saveCategory(renamed)
        syncRecorder.touchCategory(renamed)
    }
    suspend fun merge(value: Category, destination: Category?) = eventRecorder.local(setOf(value.userId)) {
        val current = dao.ownedCategory(value.id, value.userId, value.repoId) ?: throw UserError("This category no longer exists.")
        val target = if (destination != null) dao.ownedCategory(destination.id, value.userId, value.repoId)
            ?: throw UserError("Choose a category from this repository.")
            else category(RepoKey(value.userId, value.repoId), "Uncategorized")
        if (target.id == value.id) throw UserError("Choose another category before deleting the default category.")
        require(target.userId == value.userId && target.repoId == value.repoId && target.type == value.type)
        val moved = db.syncDao().featuresInCategory(current.id)
        dao.moveCategory(value.userId, value.repoId, value.id, target.id, now())
        moved.forEach { syncRecorder.touchFeatureById(it.id) }
        syncRecorder.tombstoneCategory(current)
        dao.deleteCategory(current)
    }
    suspend fun reorderCategories(categories: List<Category>, id: String, delta: Int) =
        eventRecorder.local(categories.map { it.userId }.toSet()) {
            swap(categories, id, delta) { it.id }.forEachIndexed { i, c ->
                dao.orderCategory(c.id, c.userId, c.repoId, i.toLong())
                syncRecorder.touchCategoryById(c.id)
            }
        }
    suspend fun reorderFeatures(features: List<Feature>, id: String, delta: Int) =
        eventRecorder.local(features.map { it.userId }.toSet()) {
            swap(features, id, delta) { it.id }.forEachIndexed { i, f ->
                dao.orderFeature(f.id, f.userId, f.repoId, i.toLong())
                syncRecorder.touchFeatureById(f.id)
            }
        }
    suspend fun save(item: Feature, categoryName: String) = eventRecorder.local(setOf(item.userId)) {
        val existing = dao.feature(item.id)
        if (existing != null && !sameOwner(existing.userId, existing.repoId, item.userId, item.repoId)) throw UserError("The item belongs to a different workspace.")
        val name = if (item.type == REMOVE) "Removal backlog" else categoryName.ifBlank { "Uncategorized" }
        val errors = featureErrors(item, name)
        if (errors.isNotEmpty()) throw UserError("Check: ${errors.joinToString()}.")
        val c = category(RepoKey(item.userId, item.repoId), name, item.type)
        persist(item.copy(title = item.title.trim(), githubUrl = item.githubUrl.trim(), categoryId = c.id, updatedAt = now()))
    }
    private suspend fun persist(item: Feature) {
        if (item.linkedSimpleId != null && dao.feature(item.linkedSimpleId)?.let {
                sameOwner(it.userId, it.repoId, item.userId, item.repoId)
            } != true) throw UserError("The linked feature is not in this repository.")
        dao.saveFeatures(listOf(item))
        syncRecorder.touchFeature(item)
        links(item.userId, item.repoId, item.id, listOfNotNull(
            item.githubUrl.takeIf(String::isNotBlank)?.let { it to "GitHub issue or pull request" },
            item.linkedSimpleId?.let { it to "Simple feature" }))
    }
    suspend fun bulk(items: List<Feature>, status: String? = null, difficulty: String? = null, category: Category? = null, archived: Boolean? = null) =
        eventRecorder.local(items.map { it.userId }.toSet()) {
            if (category != null && items.any { !sameOwner(it.userId, it.repoId, category.userId, category.repoId) || it.type != category.type }) {
                throw UserError("Choose a category from this repository.")
            }
            val changed = items.mapNotNull { item -> dao.feature(item.id)?.takeIf { sameOwner(it.userId, it.repoId, item.userId, item.repoId) } }.map { it.copy(status = status ?: it.status, difficulty = difficulty ?: it.difficulty,
                categoryId = category?.id ?: it.categoryId, archived = archived ?: it.archived, updatedAt = now()) }
            if (difficulty != null && changed.any { featureErrors(it, "Assigned").isNotEmpty() }) throw UserError("Add the required planning details in the editor before assigning Hard difficulty.")
            dao.saveFeatures(changed)
            changed.forEach { syncRecorder.touchFeature(it) }
        }
    suspend fun delete(items: List<Feature>) = eventRecorder.local(items.map { it.userId }.toSet()) {
        val current = items.mapNotNull { item -> dao.feature(item.id)?.takeIf { sameOwner(it.userId, it.repoId, item.userId, item.repoId) } }
        if (current.any { it.type == REMOVE && !it.archived }) throw UserError("Archive removal items before deleting them.")
        val linkingFeatures = current.flatMap { db.syncDao().featuresLinkingTo(it.id) }.filter { linked -> current.none { it.id == linked.id } }
        val linkingBugs = current.flatMap { db.syncDao().bugsLinkingTo(it.id) }
        current.forEach {
            dao.clearLinks(it.id)
            dao.clearTargetLinks(it.userId, it.repoId, it.id)
            dao.unlinkFeature(it.userId, it.repoId, it.id)
            dao.unlinkBug(it.userId, it.repoId, it.id)
            syncRecorder.tombstoneFeature(it)
        }
        dao.deleteFeatures(current)
        linkingFeatures.forEach { syncRecorder.touchFeatureById(it.id) }
        linkingBugs.forEach { syncRecorder.touchBugById(it.id) }
    }
    suspend fun mark(issue: RemoteIssue) = eventRecorder.local(setOf(issue.userId)) {
        if (dao.findBug(issue.userId, issue.repoId, issue.id) == null) saveBugInternal(Bug(userId = issue.userId, repoId = issue.repoId,
            issueId = issue.id, issueNumber = issue.number, issueUrl = issue.url, title = issue.title,
            description = issue.description, status = issue.status, createdAt = issue.createdAt, syncStatus = "Synced"))
    }
    suspend fun saveBug(bug: Bug) = eventRecorder.local(setOf(bug.userId)) {
        if (bug.title.isBlank()) throw UserError("Enter a title.")
        val current = dao.bug(bug.id)
        if (current != null && !sameOwner(current.userId, current.repoId, bug.userId, bug.repoId)) throw UserError("The bug belongs to a different workspace.")
        // Preserve remote association and publishing state if they changed while the editor was open.
        val value = if (current != null) bug.copy(issueId = current.issueId, issueNumber = current.issueNumber,
            issueUrl = current.issueUrl, syncStatus = current.syncStatus, archived = current.archived) else bug
        saveBugInternal(value.copy(title = value.title.trim(), severity = BugSeverity.from(value.severity).label, updatedAt = now()))
    }
    private suspend fun saveBugInternal(bug: Bug) {
        if (bug.linkedItemId != null && dao.feature(bug.linkedItemId)?.let {
                sameOwner(it.userId, it.repoId, bug.userId, bug.repoId)
            } != true) throw UserError("The linked item is not in this repository.")
        dao.saveBug(bug)
        syncRecorder.touchBug(bug)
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
            saveBugInternal(Bug(userId = SAMPLE, repoId = key.repoId, title = "Timer resets after screen rotation",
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

internal const val publishUnconfirmedMessage = "GitHub may have created the issue. Sync before trying again."
internal fun publishMarker(id: String) = "<!-- repo-ledger-bug:$id -->"
internal fun publishMarkerId(body: String): String? =
    Regex("""<!-- repo-ledger-bug:([a-f0-9-]{36}) -->\s*$""").find(body)?.groupValues?.get(1)
internal fun publishWasRejected(status: Int) = status in setOf(400, 401, 403, 404, 410, 422, 429)

private fun sameOwner(user: Long, repo: Long, otherUser: Long, otherRepo: Long) = user == otherUser && repo == otherRepo

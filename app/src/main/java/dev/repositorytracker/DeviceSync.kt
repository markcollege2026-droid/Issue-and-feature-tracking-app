package dev.repositorytracker

import androidx.room.withTransaction
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.parseToJsonElement
import java.security.MessageDigest

/** Portable manual-transfer wire format. Credential and auth-session types are intentionally absent. */
@Serializable
data class SyncPackage(
    val schemaVersion: Int = CURRENT_SYNC_SCHEMA,
    val packageId: String,
    val createdAt: Long,
    val sourceDeviceId: String,
    val accountId: Long,
    val repositories: List<SyncRepository>,
    val records: List<SyncRecordEnvelope>,
    val checksumSha256: String
) {
    companion object { const val CURRENT_SYNC_SCHEMA = 1 }
}

@Serializable
data class SyncRepository(val repositoryId: Long, val owner: String, val name: String)

@Serializable
data class SyncRecordEnvelope(
    val schemaVersion: Int = 1,
    val recordType: String,
    val recordId: String,
    val accountId: Long,
    val repositoryId: Long,
    val revision: Long,
    val modifiedAt: Long,
    val originDeviceId: String,
    val deleted: Boolean,
    val payload: JsonObject? = null,
    val baseRevision: Long = 0,
    val basePayload: JsonObject? = null,
    val resolvedConflictId: String? = null
)

data class SyncPreview(
    val accountId: Long,
    val repositories: List<SyncRepository>,
    val additions: Int,
    val updates: Int,
    val deletions: Int,
    val conflicts: Int,
    val skipped: Int,
    val dependencies: List<String>,
    val packageId: String
) {
    val hasWarnings get() = conflicts > 0 || deletions > 0 || dependencies.isNotEmpty()
}

data class SyncImportResult(val added: Int, val updated: Int, val deleted: Int, val conflicts: Int, val skipped: Int, val dependencies: Int)
data class DeviceSyncStatus(val lastExportAt: Long, val lastImportAt: Long, val knownDevices: List<String>, val unresolvedConflicts: Int)
data class DeviceSyncUiState(
    val busy: Boolean = false, val preview: SyncPreview? = null, val packageText: String? = null,
    val error: String? = null, val result: String? = null, val status: DeviceSyncStatus? = null
)

/** GitHub's immutable numeric identities are the only account/repository synchronization keys. */
fun syncAccountIdentity(githubUserId: Long): Long = githubUserId.also { require(it > 0) }
fun syncRepositoryIdentity(githubRepositoryId: Long): Long = githubRepositoryId.also { require(it > 0) }

internal data class SyncKey(val type: String, val id: String)
internal enum class MergeKind { ADD, UPDATE, DELETE, SKIP, CONFLICT, DEPENDENCY }
internal data class PlannedRecord(val incoming: SyncRecordEnvelope, val kind: MergeKind, val explanation: String? = null)
internal data class SyncMergePlan(val records: List<PlannedRecord>) {
    val previewAdditions get() = records.count { it.kind == MergeKind.ADD }
    val previewUpdates get() = records.count { it.kind == MergeKind.UPDATE }
    val previewDeletes get() = records.count { it.kind == MergeKind.DELETE }
    val previewConflicts get() = records.count { it.kind == MergeKind.CONFLICT }
    val previewSkipped get() = records.count { it.kind == MergeKind.SKIP }
}

/** Keeps the JSON allow-list explicit so expanding Room entities cannot leak device/auth state. */
@Serializable
private data class CategoryData(val id: String, val userId: Long, val repoId: Long, val name: String,
    val nameKey: String, val type: String, val sortOrder: Long, val createdAt: Long)
@Serializable
private data class FeatureData(val id: String, val userId: Long, val repoId: Long, val title: String, val type: String,
    val categoryId: String, val description: String, val difficulty: String, val status: String, val priority: String,
    val effort: String, val target: String, val githubUrl: String, val notes: String, val criteria: String,
    val goal: String, val approach: String, val area: String, val blockers: String, val linkedSimpleId: String?,
    val risk: String, val reason: String, val replacement: String, val archived: Boolean, val sortOrder: Long,
    val createdAt: Long, val updatedAt: Long)
@Serializable
private data class BugData(val id: String, val userId: Long, val repoId: Long, val issueId: Long?, val issueNumber: Int?,
    val issueUrl: String?, val title: String, val description: String, val severity: String, val status: String,
    val steps: String, val notes: String, val linkedItemId: String?, val archived: Boolean,
    val createdAt: Long, val updatedAt: Long)
@Serializable
private data class LinkData(val id: String, val userId: Long, val repoId: Long, val sourceId: String,
    val target: String, val relationship: String)

private object WireJson {
    val codec = Json { encodeDefaults = true; explicitNulls = true; ignoreUnknownKeys = false; isLenient = false }
    fun objectOf(value: Category): JsonObject = codec.parseToJsonElement(codec.encodeToString(CategoryData.serializer(), value.toWire())).jsonObject()
    fun objectOf(value: Feature): JsonObject = codec.parseToJsonElement(codec.encodeToString(FeatureData.serializer(), value.toWire())).jsonObject()
    fun objectOf(value: Bug): JsonObject = codec.parseToJsonElement(codec.encodeToString(BugData.serializer(), value.toWire())).jsonObject()
    fun objectOf(value: Link): JsonObject = codec.parseToJsonElement(codec.encodeToString(LinkData.serializer(), value.toWire())).jsonObject()
    fun category(value: JsonObject) = codec.decodeFromString<CategoryData>(value.toString()).toRoom()
    fun feature(value: JsonObject) = codec.decodeFromString<FeatureData>(value.toString()).toRoom()
    fun bug(value: JsonObject) = codec.decodeFromString<BugData>(value.toString()).toRoom()
    fun link(value: JsonObject) = codec.decodeFromString<LinkData>(value.toString()).toRoom()
}

private fun JsonElement.jsonObject() = this as? JsonObject ?: throw SerializationException("Expected a record object")
private fun Category.toWire() = CategoryData(id, userId, repoId, name, nameKey, type, sortOrder, createdAt)
private fun Feature.toWire() = FeatureData(id, userId, repoId, title, type, categoryId, description, difficulty, status,
    priority, effort, target, githubUrl, notes, criteria, goal, approach, area, blockers, linkedSimpleId, risk, reason,
    replacement, archived, sortOrder, createdAt, updatedAt)
private fun Bug.toWire() = BugData(id, userId, repoId, issueId, issueNumber, issueUrl, title, description, severity,
    status, steps, notes, linkedItemId, archived, createdAt, updatedAt)
private fun Link.toWire() = LinkData(id, userId, repoId, sourceId, target, relationship)
private fun CategoryData.toRoom() = Category(id, userId, repoId, name, nameKey, type, sortOrder, createdAt)
private fun FeatureData.toRoom() = Feature(id, userId, repoId, title, type, categoryId, description, difficulty, status,
    priority, effort, target, githubUrl, notes, criteria, goal, approach, area, blockers, linkedSimpleId, risk, reason,
    replacement, archived, sortOrder, createdAt, updatedAt, "Local only")
private fun BugData.toRoom() = Bug(id, userId, repoId, issueId, issueNumber, issueUrl, title, description, severity,
    status, steps, notes, linkedItemId, archived, createdAt, updatedAt, "Local only")
private fun LinkData.toRoom() = Link(id, userId, repoId, sourceId, target, relationship)

private fun SyncRecordEntity.envelope(): SyncRecordEnvelope = SyncRecordEnvelope(
    recordType = recordType, recordId = recordId, accountId = userId, repositoryId = repoId,
    revision = revision, modifiedAt = modifiedAt, originDeviceId = originDeviceId, deleted = deleted,
    payload = payload?.let { WireJson.codec.parseToJsonElement(it) as? JsonObject }, baseRevision = baseRevision,
    basePayload = basePayload?.let { WireJson.codec.parseToJsonElement(it) as? JsonObject }, resolvedConflictId = resolvedConflictId
)
private fun SyncRecordEnvelope.entity() = SyncRecordEntity(recordType, recordId, accountId, repositoryId,
    revision, modifiedAt, originDeviceId, deleted, payload?.toString(), baseRevision, basePayload?.toString(), resolvedConflictId)

/** Validation/planning has no Android, file-picker, Firebase, auth-provider or UI dependency. */
object SyncPackageCodec {
    const val MAX_PACKAGE_BYTES = 8 * 1024 * 1024
    const val MAX_RECORDS = 20_000
    private val codec = WireJson.codec

    fun encode(value: SyncPackage): String {
        val canonical = value.copy(checksumSha256 = "")
        return codec.encodeToString(SyncPackage.serializer(), value.copy(checksumSha256 = checksum(codec.encodeToString(SyncPackage.serializer(), canonical))))
    }

    fun decode(raw: String): SyncPackage {
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_PACKAGE_BYTES) throw UserError("This sync package is larger than the 8 MB safety limit.")
        val pkg = try { codec.decodeFromString<SyncPackage>(raw) } catch (_: Exception) { throw UserError("The selected file is not a valid Repo Ledger sync package.") }
        validate(pkg)
        val expected = checksum(codec.encodeToString(SyncPackage.serializer(), pkg.copy(checksumSha256 = "")))
        if (!MessageDigest.isEqual(expected.toByteArray(), pkg.checksumSha256.lowercase().toByteArray()))
            throw UserError("The sync package failed its integrity check. Nothing was imported.")
        return pkg
    }

    fun validate(pkg: SyncPackage) {
        if (pkg.schemaVersion != SyncPackage.CURRENT_SYNC_SCHEMA) throw UserError("Unsupported sync package version ${pkg.schemaVersion}.")
        if (pkg.accountId <= 0 || pkg.packageId.isBlank() || pkg.packageId.length > 100 || pkg.sourceDeviceId.isBlank() || pkg.sourceDeviceId.length > 100)
            throw UserError("The sync package is missing valid account, package, or device identity.")
        if (pkg.records.size > MAX_RECORDS || pkg.repositories.size > 2_000) throw UserError("The sync package contains too many records.")
        val repos = pkg.repositories.map { it.repositoryId }
        if (repos.any { it <= 0 } || repos.distinct().size != repos.size || pkg.repositories.any { it.name.isBlank() || it.name.length > 200 || it.owner.length > 200 })
            throw UserError("The sync package contains invalid repository identity data.")
        val keys = pkg.records.map { SyncKey(it.recordType, it.recordId) }
        if (keys.distinct().size != keys.size) throw UserError("The sync package contains duplicate record identities.")
        val categoryNames = pkg.records.filter { it.recordType == DeviceSyncService.TYPE_CATEGORY && !it.deleted }
            .mapNotNull { record -> record.payload?.let { runCatching { WireJson.category(it) }.getOrNull() } }
            .map { "${it.userId}:${it.repoId}:${it.nameKey}" }
        if (categoryNames.distinct().size != categoryNames.size) throw UserError("The sync package contains duplicate category names in one repository.")
        val issueIdentities = pkg.records.filter { it.recordType == DeviceSyncService.TYPE_BUG && !it.deleted }
            .mapNotNull { record -> record.payload?.let { runCatching { WireJson.bug(it) }.getOrNull() } }
            .mapNotNull { bug -> bug.issueId?.let { "${bug.userId}:${bug.repoId}:$it" } }
        if (issueIdentities.distinct().size != issueIdentities.size) throw UserError("The sync package contains the same GitHub issue more than once in a repository.")
        pkg.records.forEach { record ->
            if (record.schemaVersion != 1 || record.recordId.isBlank() || record.recordId.length > 200 || record.accountId != pkg.accountId ||
                record.repositoryId !in repos || record.revision < 1 || record.baseRevision < 0 || record.baseRevision >= record.revision || record.modifiedAt < 0 || record.originDeviceId.isBlank())
                throw UserError("The sync package contains a malformed record envelope.")
            if (record.recordType !in setOf(DeviceSyncService.TYPE_CATEGORY, DeviceSyncService.TYPE_FEATURE, DeviceSyncService.TYPE_BUG, DeviceSyncService.TYPE_LINK))
                throw UserError("The sync package contains an unsupported record type.")
            if (record.deleted && (record.payload != null || record.revision <= record.baseRevision) || !record.deleted && record.payload == null)
                throw UserError("The sync package contains an invalid deletion record.")
            record.payload?.let { payload ->
                if (payload.toString().length > 512 * 1024) throw UserError("A sync record exceeds the 512 KB safety limit.")
                try {
                    val identity = when (record.recordType) {
                        DeviceSyncService.TYPE_CATEGORY -> WireJson.category(payload).let { it.id == record.recordId && it.userId == pkg.accountId && it.repoId == record.repositoryId && it.name.isNotBlank() && it.name.length <= 80 }
                        DeviceSyncService.TYPE_FEATURE -> WireJson.feature(payload).let { it.id == record.recordId && it.userId == pkg.accountId && it.repoId == record.repositoryId && it.title.isNotBlank() && it.title.length <= 500 && it.categoryId.isNotBlank() }
                        DeviceSyncService.TYPE_BUG -> WireJson.bug(payload).let { it.id == record.recordId && it.userId == pkg.accountId && it.repoId == record.repositoryId && it.title.isNotBlank() && it.title.length <= 500 }
                        DeviceSyncService.TYPE_LINK -> WireJson.link(payload).let { it.id == record.recordId && it.userId == pkg.accountId && it.repoId == record.repositoryId && it.sourceId.isNotBlank() && it.target.isNotBlank() }
                        else -> false
                    }
                    if (!identity) throw UserError("A sync record does not match its declared identity.")
                } catch (e: UserError) { throw e }
                catch (_: Exception) { throw UserError("The sync package contains a malformed ${record.recordType} record.") }
            }
        }
    }

    internal fun checksum(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}

private fun conflictIdentity(local: SyncRecordEnvelope, incoming: SyncRecordEnvelope): String {
    val versions = listOf(local, incoming).map { "${it.originDeviceId}:${it.revision}:${it.deleted}:${it.payload?.toString().orEmpty()}" }.sorted()
    return SyncPackageCodec.checksum("${local.accountId}:${local.recordType}:${local.recordId}:${versions.joinToString("|")}")
}

internal fun planSyncMerge(local: Map<SyncKey, SyncRecordEnvelope>, incoming: List<SyncRecordEnvelope>): SyncMergePlan {
    val plan = incoming.map { remote ->
        val current = local[SyncKey(remote.recordType, remote.recordId)]
        val kind = when {
            current == null -> if (remote.deleted) MergeKind.SKIP else MergeKind.ADD
            remote.resolvedConflictId != null && remote.revision > current.revision -> if (remote.deleted) MergeKind.DELETE else MergeKind.UPDATE
            current.revision == remote.revision && current.payload == remote.payload && current.deleted == remote.deleted -> MergeKind.SKIP
            remote.revision == current.baseRevision && remote.payload == current.basePayload -> MergeKind.SKIP
            remote.baseRevision == current.revision && remote.basePayload == current.payload && remote.deleted != current.deleted ->
                if (remote.deleted) MergeKind.DELETE else MergeKind.UPDATE
            remote.baseRevision == current.revision && remote.basePayload == current.payload ->
                if (remote.deleted) MergeKind.DELETE else MergeKind.UPDATE
            current.baseRevision == remote.revision && current.basePayload == remote.payload -> MergeKind.SKIP
            else -> MergeKind.CONFLICT
        }
        PlannedRecord(remote, kind)
    }
    return SyncMergePlan(plan)
}

/** Provides deterministic local journal, dry-run preview, and one-transaction import. */
class DeviceSyncService(private val db: TrackerDatabase) {
    private val dao get() = db.dao()

    suspend fun export(accountId: Long, at: Long = now()): String = db.withTransaction {
        requireStableAccount(accountId)
        val deviceId = deviceId()
        refreshJournal(accountId, deviceId, at)
        val repos = dao.repos(accountId).first().filter { it.id != SAMPLE }.sortedBy { it.id }
        val records = dao.syncRecords(accountId).map { it.envelope() }.sortedWith(compareBy<SyncRecordEnvelope>({ it.recordType }, { it.recordId }))
        if (records.size > SyncPackageCodec.MAX_RECORDS || repos.size > 2_000)
            throw UserError("This workspace is larger than the manual sync package record limit.")
        val unsigned = SyncPackage(packageId = uuid(), createdAt = at, sourceDeviceId = deviceId, accountId = accountId,
            repositories = repos.map { SyncRepository(syncRepositoryIdentity(it.id), it.owner, it.name) }, records = records, checksumSha256 = "")
        SyncPackageCodec.encode(unsigned).also { raw ->
            if (raw.toByteArray(Charsets.UTF_8).size > SyncPackageCodec.MAX_PACKAGE_BYTES)
                throw UserError("This workspace is larger than the 8 MB manual sync package limit. No package was exported.")
        }
    }

    suspend fun markExported(accountId: Long, at: Long = now()) = db.withTransaction {
        requireStableAccount(accountId)
        dao.markSyncExport(at)
    }

    suspend fun preview(raw: String, activeAccountId: Long): Pair<SyncPackage, SyncPreview> = db.withTransaction {
        val pkg = SyncPackageCodec.decode(raw)
        requireStableAccount(activeAccountId)
        if (pkg.accountId != activeAccountId) throw UserError("This package belongs to GitHub account ${pkg.accountId}, not the currently connected account. Nothing was changed.")
        if (dao.importHistory(pkg.packageId) != null) return@withTransaction pkg to SyncPreview(pkg.accountId, pkg.repositories, 0, 0, 0, 0, pkg.records.size, emptyList(), pkg.packageId)
        val deviceId = deviceId()
        refreshJournal(activeAccountId, deviceId, now())
        val existing = dao.syncRecords(activeAccountId).associate { it.envelope().let { e -> SyncKey(e.recordType, e.recordId) to e } }
        val plan = planSyncMerge(existing, pkg.records)
        val deps = mutableListOf<String>()
        val safePlan = mutableListOf<PlannedRecord>()
        for (row in plan.records) {
            if (row.kind !in setOf(MergeKind.ADD, MergeKind.UPDATE, MergeKind.DELETE)) {
                safePlan += row
            } else if (row.kind != MergeKind.DELETE && row.incoming.recordType == TYPE_BUG && duplicateTrackedIssue(row.incoming) != null) {
                safePlan += row.copy(kind = MergeKind.SKIP, explanation = "A local bug already tracks this GitHub issue.")
            } else {
                val problem = dependencyProblem(row.incoming, pkg.records) ?: if (row.kind == MergeKind.DELETE) null else identityProblem(row.incoming)
                if (problem != null) { deps += problem; safePlan += row.copy(kind = MergeKind.DEPENDENCY, explanation = problem) } else safePlan += row
            }
        }
        val result = SyncMergePlan(safePlan)
        pkg to SyncPreview(pkg.accountId, pkg.repositories, result.previewAdditions, result.previewUpdates,
            result.previewDeletes, result.previewConflicts, result.previewSkipped, deps.distinct(), pkg.packageId)
    }

    suspend fun import(raw: String, activeAccountId: Long, expectedPackageId: String, at: Long = now()): SyncImportResult = db.withTransaction {
        val (pkg, preview) = preview(raw, activeAccountId)
        if (pkg.packageId != expectedPackageId) throw UserError("The selected sync package changed after preview. Review it again.")
        if (dao.importHistory(pkg.packageId) != null) return@withTransaction SyncImportResult(0, 0, 0, 0, pkg.records.size, 0)
        if (preview.dependencies.isNotEmpty()) throw UserError("Import was cancelled without changing the workspace because dependencies or identity collisions need attention: ${preview.dependencies.take(5).joinToString("; ")}")
        val local = dao.syncRecords(activeAccountId).associate { it.envelope().let { e -> SyncKey(e.recordType, e.recordId) to e } }
        val plan = planSyncMerge(local, pkg.records)
        for (wireRepo in pkg.repositories) {
            val old = dao.repo(activeAccountId, wireRepo.repositoryId)
            if (old == null) dao.saveRepos(listOf(Repo(activeAccountId, wireRepo.repositoryId, wireRepo.owner, wireRepo.name,
                null, "unknown", null, "", 0, pkg.createdAt, available = false)))
        }
        var added = 0; var updated = 0; var deleted = 0; var conflicts = 0; var skipped = 0; var dependencyCount = 0
        for (row in plan.records.sortedWith(compareBy<PlannedRecord>({ orderFor(it) }, { it.incoming.recordType }, { it.incoming.recordId }))) {
            val incoming = row.incoming
            when (row.kind) {
                MergeKind.ADD, MergeKind.UPDATE, MergeKind.DELETE -> {
                    val issueDuplicate = if (incoming.recordType == TYPE_BUG && !incoming.deleted) duplicateTrackedIssue(incoming) else null
                    if (issueDuplicate != null) {
                        // The existing unique issue row remains authoritative on this device; do not create an alias row.
                        // The package stays in import history and the source device retains its separately tracked copy.
                        skipped++
                        continue
                    }
                    applyIncoming(incoming)
                    dao.saveSyncRecords(listOf(incoming.entity()))
                    incoming.resolvedConflictId?.let { dao.resolveSyncConflict(it, "resolution received") }
                    when (row.kind) { MergeKind.ADD -> added++; MergeKind.UPDATE -> updated++; MergeKind.DELETE -> deleted++; else -> Unit }
                }
                MergeKind.CONFLICT -> {
                    val current = local[SyncKey(incoming.recordType, incoming.recordId)] ?: continue
                    val id = conflictIdentity(current, incoming)
                    dao.saveSyncConflict(SyncConflictEntity(id, incoming.recordType, incoming.recordId, incoming.accountId,
                        incoming.repositoryId, current.payload?.toString(), incoming.payload?.toString(), current.revision,
                        incoming.revision, current.modifiedAt, incoming.modifiedAt, current.deleted, incoming.deleted,
                        current.originDeviceId, incoming.originDeviceId, at))
                    conflicts++
                }
                MergeKind.DEPENDENCY -> { dependencyCount++ }
                MergeKind.SKIP -> skipped++
            }
        }
        dao.saveImportHistory(SyncImportHistoryEntity(pkg.packageId, pkg.accountId, pkg.sourceDeviceId, pkg.schemaVersion, at,
            "added=$added,updated=$updated,deleted=$deleted,conflicts=$conflicts,skipped=$skipped,dependencies=$dependencyCount"))
        SyncImportResult(added, updated, deleted, conflicts, skipped, dependencyCount)
    }

    private suspend fun identityProblem(record: SyncRecordEnvelope): String? {
        if (record.resolvedConflictId != null) {
            val conflict = dao.syncConflict(record.resolvedConflictId)
            if (conflict == null || conflict.resolved || conflict.recordType != record.recordType || conflict.recordId != record.recordId)
                return "Conflict resolution ${record.resolvedConflictId.take(12)} does not match an unresolved local conflict."
        }
        val payload = record.payload ?: return null
        return when (record.recordType) {
            TYPE_CATEGORY -> {
                val incoming = WireJson.category(payload)
                val byId = dao.categoryById(incoming.id)
                val byName = dao.category(incoming.userId, incoming.repoId, incoming.nameKey)
                when {
                    byId != null && (byId.userId != incoming.userId || byId.repoId != incoming.repoId) -> "Category ID ${incoming.id} is already owned by another account or repository."
                    byName != null && byName.id != incoming.id -> "Category '${incoming.name}' already exists with a different local ID; merge or rename it before importing."
                    else -> null
                }
            }
            TYPE_FEATURE -> dao.feature(record.recordId)?.let { existing ->
                if (existing.userId != record.accountId || existing.repoId != record.repositoryId) "Feature ID ${record.recordId} is already owned by another account or repository." else null
            }
            TYPE_BUG -> dao.bug(record.recordId)?.let { existing ->
                if (existing.userId != record.accountId || existing.repoId != record.repositoryId) "Bug ID ${record.recordId} is already owned by another account or repository." else null
            }
            TYPE_LINK -> dao.link(record.recordId)?.let { existing ->
                if (existing.userId != record.accountId || existing.repoId != record.repositoryId) "Relationship ID ${record.recordId} is already owned by another account or repository." else null
            }
            else -> "The sync package contains an unsupported record type."
        }
    }

    private suspend fun requireStableAccount(account: Long) {
        if (account <= 0 || account == SAMPLE || syncAccountIdentity(account) != dao.user(account).first()?.id)
            throw UserError("Connect the GitHub account first. Device sync requires its immutable GitHub user ID.")
    }

    private suspend fun deviceId(): String {
        val old = dao.syncDevice()?.deviceId
        if (old != null) return old
        return uuid().also { dao.saveSyncDevice(SyncDeviceEntity(deviceId = it)) }
    }

    private suspend fun refreshJournal(account: Long, device: String, at: Long) {
        val live = buildList {
            dao.syncCategories(account).forEach { add(envelope(TYPE_CATEGORY, it.id, account, it.repoId, WireJson.objectOf(it), it.createdAt)) }
            dao.syncFeatures(account).forEach { add(envelope(TYPE_FEATURE, it.id, account, it.repoId, WireJson.objectOf(it), it.updatedAt)) }
            dao.syncBugs(account).filter { it.syncStatus != PUBLISH_UNCONFIRMED }.forEach { add(envelope(TYPE_BUG, it.id, account, it.repoId, WireJson.objectOf(it), it.updatedAt)) }
            dao.syncLinks(account).forEach { add(envelope(TYPE_LINK, it.id, account, it.repoId, WireJson.objectOf(it), at)) }
        }.associateBy { SyncKey(it.recordType, it.recordId) }
        val known = dao.syncRecords(account).associateBy { SyncKey(it.recordType, it.recordId) }
        val updates = mutableListOf<SyncRecordEntity>()
        live.forEach { (key, current) ->
            val old = known[key]
            if (old == null) updates += current.copy(revision = 1, modifiedAt = current.modifiedAt.coerceAtLeast(1), originDeviceId = device,
                deleted = false, payload = current.payload?.toString(), baseRevision = 0, basePayload = null)
            else if (old.deleted || old.payload != current.payload?.toString()) updates += old.copy(
                revision = old.revision + 1, modifiedAt = at, originDeviceId = device, deleted = false,
                payload = current.payload?.toString(), baseRevision = old.revision, basePayload = old.payload)
        }
        known.forEach { (key, old) -> if (key !in live && !old.deleted) updates += old.copy(
            revision = old.revision + 1, modifiedAt = at, originDeviceId = device, deleted = true,
            payload = null, baseRevision = old.revision, basePayload = old.payload) }
        if (updates.isNotEmpty()) dao.saveSyncRecords(updates)
    }

    private fun envelope(type: String, id: String, account: Long, repo: Long, payload: JsonObject, modified: Long) =
        SyncRecordEnvelope(recordType = type, recordId = id, accountId = account, repositoryId = repo, revision = 1,
            modifiedAt = modified.coerceAtLeast(1), originDeviceId = "pending", deleted = false, payload = payload)

    private fun dependencyProblems(records: List<SyncRecordEnvelope>, plan: SyncMergePlan): List<String> = plan.records.mapNotNull { row ->
        if (row.kind !in setOf(MergeKind.ADD, MergeKind.UPDATE, MergeKind.DELETE)) null else dependencyProblem(row.incoming, records)
    }.distinct()

    private fun referencesFeature(record: SyncRecordEnvelope, id: String): Boolean = runCatching {
        when (record.recordType) {
            TYPE_FEATURE -> record.payload?.let { WireJson.feature(it) }?.linkedSimpleId == id
            TYPE_BUG -> record.payload?.let { WireJson.bug(it) }?.linkedItemId == id
            TYPE_LINK -> record.payload?.let { WireJson.link(it) }?.let { it.sourceId == id || it.target == id } == true
            else -> false
        }
    }.getOrDefault(false)

    private fun dependencyProblem(record: SyncRecordEnvelope, all: List<SyncRecordEnvelope>): String? {
        if (record.deleted) {
            return when (record.recordType) {
                TYPE_CATEGORY -> all.firstOrNull { candidate -> candidate.recordType == TYPE_FEATURE && !candidate.deleted &&
                    runCatching { candidate.payload?.let { WireJson.feature(it) }?.categoryId == record.recordId }.getOrDefault(false) }
                    ?.let { "Category ${record.recordId} still has dependent feature ${it.recordId}." }
                TYPE_FEATURE -> all.firstOrNull { candidate -> !candidate.deleted && referencesFeature(candidate, record.recordId) }
                    ?.let { "Feature ${record.recordId} still has dependent record ${it.recordId}." }
                else -> null
            }
        }
        if (record.payload == null) return null
        return try {
            when (record.recordType) {
                TYPE_FEATURE -> {
                    val feature = WireJson.feature(record.payload)
                    val categoryHere = all.any { it.recordType == TYPE_CATEGORY && it.recordId == feature.categoryId && !it.deleted }
                    val linkedHere = feature.linkedSimpleId == null || all.any { it.recordType == TYPE_FEATURE && it.recordId == feature.linkedSimpleId && !it.deleted }
                    when {
                        !categoryHere -> "Feature ${record.recordId} references missing category ${feature.categoryId}."
                        !linkedHere -> "Feature ${record.recordId} references missing linked feature ${feature.linkedSimpleId}."
                        else -> null
                    }
                }
                TYPE_BUG -> {
                    val bug = WireJson.bug(record.payload)
                    val featureId = bug.linkedItemId
                    if (featureId != null && all.none { it.recordType == TYPE_FEATURE && it.recordId == featureId && !it.deleted })
                        "Bug ${record.recordId} references missing feature $featureId." else null
                }
                TYPE_LINK -> {
                    val link = WireJson.link(record.payload)
                    val sourceExists = all.any { it.recordId == link.sourceId && !it.deleted }
                    val targetExists = link.relationship in setOf("GitHub issue", "GitHub issue or pull request") || all.any { it.recordId == link.target && !it.deleted }
                    if (!sourceExists || !targetExists) "Relationship ${record.recordId} has a missing endpoint." else null
                }
                else -> null
            }
        } catch (_: Exception) { "Record ${record.recordId} has invalid relationship data." }
    }

    private suspend fun duplicateTrackedIssue(record: SyncRecordEnvelope): Bug? {
        val bug = record.payload?.let { WireJson.bug(it) } ?: return null
        return bug.issueId?.let { dao.findBug(bug.userId, bug.repoId, it)?.takeIf { existing -> existing.id != bug.id } }
    }

    private suspend fun applyIncoming(value: SyncRecordEnvelope) {
        if (value.deleted) {
            when (value.recordType) {
                TYPE_FEATURE -> dao.feature(value.recordId)?.let { dao.clearLinks(it.id); dao.clearTargetLinks(it.userId, it.repoId, it.id); dao.unlinkFeature(it.userId, it.repoId, it.id); dao.unlinkBug(it.userId, it.repoId, it.id); dao.deleteFeatures(listOf(it)) }
                TYPE_BUG -> dao.bug(value.recordId)?.let { dao.clearLinks(it.id); dao.deleteBugById(it.id) }
                TYPE_CATEGORY -> dao.ownedCategory(value.recordId, value.accountId, value.repositoryId)?.let { dao.deleteCategory(it) }
                TYPE_LINK -> dao.deleteLink(value.recordId)
            }
            return
        }
        val payload = value.payload ?: throw UserError("A live record has no payload.")
        when (value.recordType) {
            TYPE_CATEGORY -> dao.saveCategory(WireJson.category(payload))
            TYPE_FEATURE -> dao.saveFeatures(listOf(WireJson.feature(payload)))
            TYPE_BUG -> dao.saveBug(WireJson.bug(payload))
            TYPE_LINK -> dao.saveLink(WireJson.link(payload))
            else -> throw UserError("Unknown synchronized record type.")
        }
    }

    suspend fun resolveConflict(conflictId: String, keepImported: Boolean, at: Long = now()) = db.withTransaction {
        val conflict = dao.syncConflict(conflictId)?.takeIf { !it.resolved } ?: throw UserError("This conflict is no longer available.")
        val device = deviceId()
        val selectedPayload = if (keepImported) conflict.incomingPayload else conflict.localPayload
        val selectedDeleted = if (keepImported) conflict.incomingDeleted else conflict.localDeleted
        val selected = SyncRecordEnvelope(recordType = conflict.recordType, recordId = conflict.recordId,
            accountId = conflict.userId, repositoryId = conflict.repoId, revision = maxOf(conflict.localRevision, conflict.incomingRevision) + 1,
            modifiedAt = at, originDeviceId = device, deleted = selectedDeleted,
            payload = selectedPayload?.let { WireJson.codec.parseToJsonElement(it) as? JsonObject },
            baseRevision = maxOf(conflict.localRevision, conflict.incomingRevision),
            basePayload = selectedPayload?.let { WireJson.codec.parseToJsonElement(it) as? JsonObject },
            resolvedConflictId = conflict.id)
        if (selectedDeleted && selected.recordType == TYPE_CATEGORY && dao.syncFeatures(conflict.userId).any { it.repoId == conflict.repoId && it.categoryId == conflict.recordId })
            throw UserError("This category still has features. Resolve or move those features before accepting its deletion.")
        identityProblem(selected)?.let { throw UserError(it) }
        if (selected.recordType == TYPE_BUG && !selected.deleted && duplicateTrackedIssue(selected) != null)
            throw UserError("Another local bug already tracks this GitHub issue. Keep the local version and reconcile it manually.")
        applyIncoming(selected)
        dao.saveSyncRecords(listOf(selected.entity()))
        dao.resolveSyncConflict(conflict.id, if (keepImported) "imported" else "local")
    }

    suspend fun status(accountId: Long): DeviceSyncStatus {
        requireStableAccount(accountId)
        val device = dao.syncDevice()
        val lastImport = dao.lastSyncImport(accountId)
        val conflicts = dao.unresolvedConflictCount(accountId)
        return DeviceSyncStatus(device?.lastExportAt ?: 0, lastImport?.importedAt ?: 0,
            dao.knownSyncDevices(accountId).filter { it != device?.deviceId }, conflicts)
    }

    private fun orderFor(row: PlannedRecord) = when {
        row.kind == MergeKind.DELETE -> when (row.incoming.recordType) { TYPE_FEATURE, TYPE_BUG, TYPE_LINK -> 0; TYPE_CATEGORY -> 1; else -> 2 }
        row.incoming.recordType == TYPE_CATEGORY -> 0
        row.incoming.recordType == TYPE_FEATURE -> 1
        row.incoming.recordType == TYPE_BUG -> 2
        else -> 3
    }

    companion object {
        const val TYPE_CATEGORY = "category"
        const val TYPE_FEATURE = "feature"
        const val TYPE_BUG = "bug"
        const val TYPE_LINK = "link"
    }
}

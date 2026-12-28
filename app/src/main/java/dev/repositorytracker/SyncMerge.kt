package dev.repositorytracker

/**
 * Pure merge planning for device sync. The planner depends only on validated [SyncPackage] data
 * and a [LocalSyncState] snapshot; it has no Android, Room, file or Firebase dependencies, so a
 * future transport can feed received envelopes through exactly the same decisions.
 *
 * Decisions are based on content hashes and each side's recorded base (the last common version),
 * never on timestamps alone. A hash match is not treated as proof of ancestry by itself: content
 * can repeat (X -> Y -> X), so every automatic fast-forward, stale-version skip and deletion also
 * requires the revision counters to agree with that reading. When they do not, the versions are
 * preserved as a conflict for the user to resolve instead of guessing:
 * - identical content is skipped;
 * - a version whose base is the other side's current version is a one-sided fast-forward;
 * - a side that has not changed since its base yields to the other side;
 * - if both sides changed since their bases, both versions are preserved as a conflict.
 */
data class LocalRecordState(
    val recordType: String, val recordId: String, val userId: Long, val repoId: Long,
    val payloadJson: String, val contentHash: String, val revision: Long, val baseRevision: Long,
    val baseHash: String?, val modifiedAt: Long, val originDeviceId: String,
    val previousHash: String? = null, val previousRevision: Long = 0,
    val ancestorHashes: List<String> = emptyList()
)

data class LocalTombstoneState(
    val recordType: String, val recordId: String, val userId: Long, val repoId: Long,
    val payloadJson: String, val contentHash: String, val revision: Long, val baseRevision: Long,
    val baseHash: String?, val modifiedAt: Long, val originDeviceId: String,
    val previousHash: String? = null, val ancestorHashes: List<String> = emptyList()
)

data class LocalSyncState(
    val gitHubUserId: Long,
    val records: Map<Pair<String, String>, LocalRecordState> = emptyMap(),
    val tombstones: Map<Pair<String, String>, LocalTombstoneState> = emptyMap(),
    val existingConflictKeys: Set<String> = emptySet(),
    val importedPackageIds: Set<String> = emptySet(),
    /** Remote category ID -> canonical local category ID, from earlier name reconciliation. */
    val categoryAliases: Map<String, String> = emptyMap()
)

data class PlannedRecord(
    val envelope: SyncEnvelope, val canonicalId: String, val payloadJson: String, val contentHash: String
)

data class PlannedTombstone(
    val envelope: SyncEnvelope, val canonicalId: String, val payloadJson: String, val contentHash: String
)

data class PlannedConflict(
    val conflictKey: String, val recordType: String, val recordId: String, val repoId: Long,
    val localPayloadJson: String?, val localRevision: Long, val localModifiedAt: Long,
    val localOriginDeviceId: String, val localDeleted: Boolean,
    val remotePayloadJson: String?, val remoteRevision: Long, val remoteModifiedAt: Long,
    val remoteOriginDeviceId: String, val remoteDeleted: Boolean,
    val remoteBaseRevision: Long = 0, val remoteBaseHash: String? = null,
    val remotePreviousHash: String? = null, val remotePreviousRevision: Long = 0,
    val remoteAncestorHashes: List<String> = emptyList()
)

data class SkippedRecord(
    val recordType: String, val recordId: String, val envelope: SyncEnvelope?,
    val contentHash: String?, val reason: String
)

data class DependencyProblem(val recordType: String, val recordId: String, val message: String)

data class MergePlan(
    val packageId: String, val sourceDeviceId: String, val gitHubUserId: Long, val schemaVersion: Int,
    val createdAt: Long, val repositories: List<SyncRepoRef>,
    val additions: List<PlannedRecord> = emptyList(),
    val updates: List<PlannedRecord> = emptyList(),
    val deletions: List<PlannedTombstone> = emptyList(),
    val tombstoneStores: List<PlannedTombstone> = emptyList(),
    val conflicts: List<PlannedConflict> = emptyList(),
    val skipped: List<SkippedRecord> = emptyList(),
    val problems: List<DependencyProblem> = emptyList(),
    val warnings: List<String> = emptyList(),
    val duplicatePackage: Boolean = false,
    /** Newly reconciled remote category ID -> canonical local category ID, to persist on apply. */
    val categoryAliases: Map<String, String> = emptyMap()
) {
    /** Deletion records applied by this plan, including tombstones for already-absent records. */
    val deletionCount get() = deletions.size + tombstoneStores.size
}

object SyncMergePlanner {
    fun plan(pkg: SyncPackage, local: LocalSyncState): MergePlan {
        if (pkg.gitHubUserId != local.gitHubUserId) {
            throw SyncRejectException(
                "This package belongs to a different GitHub account and cannot be imported into this workspace."
            )
        }
        val base = MergePlan(
            packageId = pkg.packageId, sourceDeviceId = pkg.sourceDeviceId,
            gitHubUserId = pkg.gitHubUserId, schemaVersion = pkg.schemaVersion,
            createdAt = pkg.createdAt, repositories = pkg.repositories
        )
        if (pkg.packageId in local.importedPackageIds) return base.copy(duplicatePackage = true)

        val localBugsByIssue = mutableMapOf<String, LocalRecordState>()
        for (record in local.records.values) {
            when (record.recordType) {
                SYNC_BUG -> runCatching { decodeBugPayloadJson(record.payloadJson) }.getOrNull()?.let { bug ->
                    bug.issueId?.let { localBugsByIssue["${bug.userId}:${bug.repoId}:$it"] = record }
                }
            }
        }

        // A GitHub issue ID is a stable scoped natural identity for tracked bugs. Categories
        // reconcile by scoped name key (user + repository + type + normalized name): creating
        // "Bugs" independently on both phones merges into one category instead of blocking the
        // import. The receiving device's local ID becomes canonical so no uniqueness constraint
        // is broken, and the remote-to-local mapping is persisted as an alias so a later rename
        // or deletion of that category still lands on the same local record.
        val localCategoriesByNameKey = mutableMapOf<String, LocalRecordState>()
        for (record in local.records.values) {
            if (record.recordType == SYNC_CATEGORY) {
                runCatching { decodeCategoryPayloadJson(record.payloadJson) }.getOrNull()?.let { category ->
                    localCategoriesByNameKey["${category.userId}:${category.repoId}:${category.nameKey}"] = record
                }
            }
        }
        val remap = mutableMapOf<Pair<String, String>, String>()
        val newCategoryAliases = mutableMapOf<String, String>()
        // Name keys already claimed by an incoming category in this package, so two same-name
        // categories in one package converge on one canonical ID instead of colliding.
        val packageCategoryKeys = mutableMapOf<String, String>()
        fun canonicalId(envelope: SyncEnvelope): String {
            remap[envelope.recordType to envelope.recordId]?.let { return it }
            val payload = envelope.payload ?: return envelope.recordId
            fun remember(result: String): String {
                remap[envelope.recordType to envelope.recordId] = result
                return result
            }
            if (envelope.recordType to envelope.recordId in local.records ||
                envelope.recordType to envelope.recordId in local.tombstones) {
                return remember(envelope.recordId)
            }
            // A persisted alias identifies the canonical record even after a rename, and also
            // routes its tombstone. A stale alias whose target is gone entirely is ignored.
            if (envelope.recordType == SYNC_CATEGORY) {
                local.categoryAliases[envelope.recordId]?.let { aliased ->
                    if (SYNC_CATEGORY to aliased in local.records ||
                        SYNC_CATEGORY to aliased in local.tombstones) return remember(aliased)
                }
            }
            // A tombstone must never identify a new live record merely by a reused key, so
            // name reconciliation applies only to live category records.
            if (envelope.deleted) return remember(envelope.recordId)
            val canonical = when (envelope.recordType) {
                SYNC_BUG -> runCatching { decodeBugPayload(payload) }.getOrNull()?.let { bug ->
                    bug.issueId?.let { localBugsByIssue["${bug.userId}:${bug.repoId}:$it"] }
                        ?.takeUnless { existing -> pkg.tombstones.any { tomb ->
                            tomb.recordType == SYNC_BUG && tomb.recordId == existing.recordId
                        } }?.recordId
                }
                SYNC_CATEGORY -> runCatching { decodeCategoryPayload(payload) }.getOrNull()?.let { category ->
                    val key = "${category.userId}:${category.repoId}:${category.nameKey}"
                    // Never reconcile into a local category this same package deletes: that is
                    // a replacement created after the old one was merged/deleted away.
                    val localMatch = localCategoriesByNameKey[key]?.recordId?.takeUnless { existing ->
                        pkg.tombstones.any { tomb ->
                            tomb.recordType == SYNC_CATEGORY && tomb.recordId == existing
                        }
                    }
                    val matched = localMatch ?: packageCategoryKeys[key]
                    if (matched != null) {
                        if (matched != envelope.recordId) newCategoryAliases[envelope.recordId] = matched
                        matched
                    } else {
                        packageCategoryKeys[key] = envelope.recordId
                        null
                    }
                }
                else -> null
            }
            return remember(canonical ?: envelope.recordId)
        }
        /** True when this category envelope reached its canonical ID through name reconciliation. */
        fun isReconciledCategory(envelope: SyncEnvelope, canonicalId: String): Boolean =
            envelope.recordType == SYNC_CATEGORY && envelope.recordId != canonicalId

        fun normalized(envelope: SyncEnvelope): PlannedRecord {
            val canonical = canonicalId(envelope)
            val payload = envelope.payload!!
            val json = when (envelope.recordType) {
                SYNC_CATEGORY -> {
                    val category = decodeCategoryPayload(payload)
                    // A reconciled category keeps the local row's sort order and creation time:
                    // identity bookkeeping must not read as a content change, so a same-name
                    // match with no real edit is identical, and a rename updates only the name.
                    val localCategory = if (isReconciledCategory(envelope, canonical)) {
                        local.records[SYNC_CATEGORY to canonical]
                            ?.let { runCatching { decodeCategoryPayloadJson(it.payloadJson) }.getOrNull() }
                    } else null
                    categoryPayloadJson(category.copy(
                        id = canonical,
                        sortOrder = localCategory?.sortOrder ?: category.sortOrder,
                        createdAt = localCategory?.createdAt ?: category.createdAt
                    ))
                }
                SYNC_FEATURE -> {
                    val feature = decodeFeaturePayload(payload)
                    featurePayloadJson(feature.copy(
                        categoryId = remap[SYNC_CATEGORY to feature.categoryId] ?: feature.categoryId,
                        linkedSimpleId = feature.linkedSimpleId?.let { remap[SYNC_FEATURE to it] ?: it }
                    ))
                }
                else -> {
                    val bug = decodeBugPayload(payload)
                    bugPayloadJson(bug.copy(
                        id = canonical,
                        linkedItemId = bug.linkedItemId?.let { remap[SYNC_FEATURE to it] ?: it }
                    ))
                }
            }
            return PlannedRecord(envelope, canonical, json, syncContentHash(json))
        }

        // Normalize categories and bugs first so feature references can be remapped.
        val normalizedRecords = pkg.records.filter { it.recordType != SYNC_FEATURE }.map(::normalized) +
            pkg.records.filter { it.recordType == SYNC_FEATURE }.map(::normalized)
        val normalizedTombstones = pkg.tombstones.filter { it.recordType != SYNC_FEATURE }.map(::normalized) +
            pkg.tombstones.filter { it.recordType == SYNC_FEATURE }.map(::normalized)

        val additions = mutableListOf<PlannedRecord>()
        val updates = mutableListOf<PlannedRecord>()
        val deletions = mutableListOf<PlannedTombstone>()
        val tombstoneStores = mutableListOf<PlannedTombstone>()
        val conflicts = mutableListOf<PlannedConflict>()
        val skipped = mutableListOf<SkippedRecord>()
        val problems = mutableListOf<DependencyProblem>()
        val plannedConflictKeys = mutableSetOf<String>()

        fun addConflict(remote: PlannedRecord, canonicalId: String, localPayload: String?,
            localRevision: Long, localModifiedAt: Long, localOrigin: String, localDeleted: Boolean, localHash: String) {
            val key = syncConflictKey(remote.envelope.recordType, canonicalId, localHash,
                remote.contentHash, localDeleted, false)
            if (key in local.existingConflictKeys || !plannedConflictKeys.add(key)) {
                skipped += SkippedRecord(remote.envelope.recordType, canonicalId, remote.envelope, remote.contentHash, "duplicate-conflict")
                return
            }
            conflicts += PlannedConflict(key, remote.envelope.recordType, canonicalId, remote.envelope.gitHubRepositoryId,
                localPayload, localRevision, localModifiedAt, localOrigin, localDeleted,
                remote.payloadJson, remote.envelope.revision, remote.envelope.modifiedAt, remote.envelope.originDeviceId, false,
                remote.envelope.baseRevision, remote.envelope.baseHash,
                remote.envelope.previousHash, remote.envelope.previousRevision, remote.envelope.ancestorHashes)
        }

        fun addDeleteConflict(remote: PlannedTombstone, canonicalId: String, localRecord: LocalRecordState) {
            val key = syncConflictKey(remote.envelope.recordType, canonicalId, localRecord.contentHash,
                remote.contentHash, false, true)
            if (key in local.existingConflictKeys || !plannedConflictKeys.add(key)) {
                skipped += SkippedRecord(remote.envelope.recordType, canonicalId, remote.envelope, remote.contentHash, "duplicate-conflict")
                return
            }
            conflicts += PlannedConflict(key, remote.envelope.recordType, canonicalId, remote.envelope.gitHubRepositoryId,
                localRecord.payloadJson, localRecord.revision, localRecord.modifiedAt, localRecord.originDeviceId, false,
                remote.payloadJson, remote.envelope.revision, remote.envelope.modifiedAt, remote.envelope.originDeviceId, true,
                remote.envelope.baseRevision, remote.envelope.baseHash,
                remote.envelope.previousHash, remote.envelope.previousRevision, remote.envelope.ancestorHashes)
        }

        fun addTombstoneConflict(remote: PlannedTombstone, localTombstone: LocalTombstoneState) {
            val key = syncConflictKey(remote.envelope.recordType, remote.canonicalId,
                localTombstone.contentHash, remote.contentHash, true, true)
            if (key in local.existingConflictKeys || !plannedConflictKeys.add(key)) {
                skipped += SkippedRecord(remote.envelope.recordType, remote.canonicalId, remote.envelope,
                    remote.contentHash, "duplicate-conflict")
                return
            }
            conflicts += PlannedConflict(key, remote.envelope.recordType, remote.canonicalId,
                remote.envelope.gitHubRepositoryId, localTombstone.payloadJson, localTombstone.revision,
                localTombstone.modifiedAt, localTombstone.originDeviceId, true, remote.payloadJson,
                remote.envelope.revision, remote.envelope.modifiedAt, remote.envelope.originDeviceId, true,
                remote.envelope.baseRevision, remote.envelope.baseHash, remote.envelope.previousHash,
                remote.envelope.previousRevision, remote.envelope.ancestorHashes)
        }

        for (remote in normalizedRecords) {
            val type = remote.envelope.recordType
            val localRecord = local.records[type to remote.canonicalId]
            val localTombstone = local.tombstones[type to remote.canonicalId]
            when {
                localRecord != null -> {
                    val envelope = remote.envelope
                    when {
                        remote.contentHash == localRecord.contentHash ->
                            skipped += SkippedRecord(type, remote.canonicalId, envelope, remote.contentHash, "identical")
                        envelope.schemaVersion >= 2 && localRecord.contentHash in envelope.ancestorHashes &&
                            envelope.revision > localRecord.revision -> updates += remote
                        remote.contentHash in localRecord.ancestorHashes &&
                            envelope.revision < localRecord.revision ->
                            skipped += SkippedRecord(type, remote.canonicalId, envelope, remote.contentHash, "known-ancestor")
                        envelope.baseHash != null && envelope.baseHash == localRecord.contentHash &&
                            envelope.revision > localRecord.revision -> updates += remote
                        envelope.previousHash != null && envelope.previousHash == localRecord.contentHash &&
                            envelope.revision > localRecord.revision -> updates += remote
                        localRecord.baseHash != null && localRecord.baseHash == remote.contentHash &&
                            envelope.revision < localRecord.revision ->
                            skipped += SkippedRecord(type, remote.canonicalId, envelope, remote.contentHash, "keep-local")
                        localRecord.previousHash != null && localRecord.previousHash == remote.contentHash &&
                            envelope.revision < localRecord.revision ->
                            skipped += SkippedRecord(type, remote.canonicalId, envelope, remote.contentHash, "keep-local")
                        localRecord.contentHash == localRecord.baseHash && envelope.baseHash != null &&
                            envelope.baseHash == localRecord.baseHash &&
                            envelope.revision > localRecord.revision -> updates += remote
                        // Reconciled category: hash lineage was recorded under the other device's
                        // ID, so it cannot corroborate ancestry. The alias plus an unchanged
                        // local record since the last common version is the corroboration; a
                        // local edit since then still conflicts below.
                        isReconciledCategory(envelope, remote.canonicalId) &&
                            localRecord.contentHash == localRecord.baseHash &&
                            envelope.revision > localRecord.baseRevision -> updates += remote
                        else -> addConflict(remote, remote.canonicalId, localRecord.payloadJson,
                            localRecord.revision, localRecord.modifiedAt, localRecord.originDeviceId, false, localRecord.contentHash)
                    }
                }
                localTombstone != null -> {
                    // A live version that explicitly descends from this deletion (its base is
                    // the tombstone revision and deleted payload, as conflict resolution
                    // records) resurrects the record. A merely newer live version with no
                    // such lineage is a concurrent edit and conflicts instead.
                    val descendsFromDeletion = remote.envelope.revision > localTombstone.revision &&
                        remote.envelope.baseRevision >= localTombstone.revision &&
                        (remote.envelope.baseHash == localTombstone.contentHash ||
                            remote.envelope.previousHash == localTombstone.contentHash ||
                            localTombstone.contentHash in remote.envelope.ancestorHashes)
                    if (descendsFromDeletion) {
                        updates += remote
                    } else if (isReconciledCategory(remote.envelope, remote.canonicalId) &&
                        remote.envelope.revision <= localTombstone.revision) {
                        // The live version predates the deletion of its reconciled category.
                        skipped += SkippedRecord(type, remote.canonicalId, remote.envelope, remote.contentHash, "already-deleted")
                    } else if (remote.envelope.revision < localTombstone.revision &&
                        (remote.contentHash == localTombstone.baseHash ||
                        remote.contentHash == localTombstone.contentHash ||
                        remote.contentHash == localTombstone.previousHash ||
                        remote.contentHash in localTombstone.ancestorHashes)) {
                        skipped += SkippedRecord(type, remote.canonicalId, remote.envelope, remote.contentHash, "already-deleted")
                    } else {
                        addConflict(remote, remote.canonicalId, localTombstone.payloadJson,
                            localTombstone.revision, localTombstone.modifiedAt, localTombstone.originDeviceId, true,
                            localTombstone.contentHash)
                    }
                }
                else -> additions += remote
            }
        }

        for (remote in normalizedTombstones) {
            val planned = PlannedTombstone(remote.envelope, remote.canonicalId, remote.payloadJson, remote.contentHash)
            val type = remote.envelope.recordType
            val localRecord = local.records[type to remote.canonicalId]
            val localTombstone = local.tombstones[type to remote.canonicalId]
            when {
                localRecord != null -> {
                    val envelope = remote.envelope
                    when {
                        envelope.revision > localRecord.revision &&
                            remote.contentHash == localRecord.contentHash -> deletions += planned
                        envelope.schemaVersion >= 2 && envelope.revision > localRecord.revision &&
                            localRecord.contentHash in envelope.ancestorHashes -> deletions += planned
                        envelope.revision > localRecord.revision &&
                            envelope.baseHash != null && envelope.baseHash == localRecord.contentHash -> deletions += planned
                        envelope.revision > localRecord.revision &&
                            envelope.previousHash != null && envelope.previousHash == localRecord.contentHash -> deletions += planned
                        envelope.revision > localRecord.revision &&
                            localRecord.contentHash == localRecord.baseHash && envelope.baseHash != null &&
                            envelope.baseHash == localRecord.baseHash -> deletions += planned
                        // Reconciled category deletion, corroborated as for updates above.
                        isReconciledCategory(envelope, remote.canonicalId) &&
                            localRecord.contentHash == localRecord.baseHash &&
                            envelope.revision > localRecord.baseRevision -> deletions += planned
                        else -> addDeleteConflict(planned, remote.canonicalId, localRecord)
                    }
                }
                localTombstone != null -> {
                    val remoteIsAncestor = remote.contentHash == localTombstone.contentHash ||
                        remote.contentHash == localTombstone.baseHash ||
                        remote.contentHash in localTombstone.ancestorHashes
                    val localIsAncestor = localTombstone.contentHash in remote.envelope.ancestorHashes
                    when {
                        remoteIsAncestor -> skipped += SkippedRecord(type, remote.canonicalId, remote.envelope,
                            remote.contentHash, "already-deleted")
                        localIsAncestor -> tombstoneStores += planned
                        remote.envelope.schemaVersion < 2 && localTombstone.contentHash == remote.contentHash ->
                            skipped += SkippedRecord(type, remote.canonicalId, remote.envelope, remote.contentHash, "already-deleted")
                        else -> addTombstoneConflict(planned, localTombstone)
                    }
                }
                else -> tombstoneStores += planned
            }
        }

        // Compute final category ownership, not the transient order in which names are changed.
        // Removing a rejected rename restores its old key; iterate to a fixed point.
        val categoryDeletions = deletions.filter { it.envelope.recordType == SYNC_CATEGORY }.map { it.canonicalId }.toSet()
        val localCategories = local.records.values.filter { it.recordType == SYNC_CATEGORY && it.recordId !in categoryDeletions }
            .map { decodeCategoryPayloadJson(it.payloadJson) }
        fun key(c: CategoryPayload) = "${c.userId}:${c.repoId}:${c.nameKey}"
        while (true) {
            val changes = (updates + additions).filter { it.envelope.recordType == SYNC_CATEGORY }
            val changedIds = changes.map { it.canonicalId }.toSet()
            val holders = mutableMapOf<String, MutableSet<String>>()
            localCategories.filter { it.id !in changedIds }.forEach {
                holders.getOrPut(key(it)) { mutableSetOf() }.add(it.id)
            }
            changes.forEach { item ->
                val category = decodeCategoryPayloadJson(item.payloadJson)
                holders.getOrPut(key(category)) { mutableSetOf() }.add(item.canonicalId)
            }
            val rejected = changes.filter { item -> holders[key(decodeCategoryPayloadJson(item.payloadJson))]!!.size > 1 }
            if (rejected.isEmpty()) break
            for (item in rejected) {
                val category = decodeCategoryPayloadJson(item.payloadJson)
                problems += DependencyProblem(SYNC_CATEGORY, item.canonicalId,
                    "Category name “${category.name}” is already in use by a different category. Review it before importing.")
                additions.remove(item)
                updates.remove(item)
            }
        }
        val finalCategoryTypes = mutableMapOf<String, String>()
        val finalCategoryOwners = mutableMapOf<String, Pair<Long, Long>>()
        for (category in localCategories) {
            finalCategoryTypes[category.id] = category.type
            finalCategoryOwners[category.id] = category.userId to category.repoId
        }
        for (item in (updates + additions).filter { it.envelope.recordType == SYNC_CATEGORY }) {
            val category = decodeCategoryPayloadJson(item.payloadJson)
            finalCategoryTypes[item.canonicalId] = category.type
            finalCategoryOwners[item.canonicalId] = category.userId to category.repoId
        }

        // Feature dependencies: required category must survive, soft links must resolve.
        val featureDeletions = deletions.filter { it.envelope.recordType == SYNC_FEATURE }.map { it.canonicalId }.toSet()
        val survivingFeatureIds = mutableSetOf<String>()
        val featureOwners = mutableMapOf<String, Pair<Long, Long>>()
        for (record in local.records.values.filter { it.recordType == SYNC_FEATURE }) {
            if (record.recordId !in featureDeletions) {
                survivingFeatureIds += record.recordId
                featureOwners[record.recordId] = record.userId to record.repoId
            }
        }
        additions.filter { it.envelope.recordType == SYNC_FEATURE }.forEach {
            survivingFeatureIds += it.canonicalId
            featureOwners[it.canonicalId] = it.envelope.gitHubUserId to it.envelope.gitHubRepositoryId
        }
        var removedFeature = true
        while (removedFeature) {
            removedFeature = false
            for (list in listOf(additions, updates)) {
                val iterator = list.iterator()
                while (iterator.hasNext()) {
                    val item = iterator.next()
                    if (item.envelope.recordType != SYNC_FEATURE) continue
                    val feature = decodeFeaturePayloadJson(item.payloadJson)
                    val problem = when {
                        feature.categoryId !in finalCategoryTypes ->
                            "Feature “${feature.title}” references a category that is not available on this device."
                        finalCategoryOwners[feature.categoryId] != (feature.userId to feature.repoId) ->
                            "Feature “${feature.title}” references a category in a different workspace."
                        finalCategoryTypes[feature.categoryId] != feature.type ->
                            "Feature “${feature.title}” references a category of a different kind."
                        feature.linkedSimpleId != null && (feature.linkedSimpleId !in survivingFeatureIds ||
                            featureOwners[feature.linkedSimpleId] != (feature.userId to feature.repoId)) ->
                            "Feature “${feature.title}” links to a feature that is not available on this device."
                        else -> null
                    }
                    if (problem != null) {
                        problems += DependencyProblem(SYNC_FEATURE, item.canonicalId, problem)
                        iterator.remove()
                        // Rejecting an update leaves the existing local feature intact.
                        if (list === additions && survivingFeatureIds.remove(item.canonicalId)) removedFeature = true
                    }
                }
            }
        }

        // Bug dependencies: linked feature must survive and the GitHub issue must not collide.
        val bugDeletions = deletions.filter { it.envelope.recordType == SYNC_BUG }.map { it.canonicalId }.toSet()
        val finalBugIssues = mutableMapOf<String, String>()
        for (record in local.records.values.filter { it.recordType == SYNC_BUG }) {
            if (record.recordId in bugDeletions) continue
            runCatching { decodeBugPayloadJson(record.payloadJson) }.getOrNull()?.let { bug ->
                bug.issueId?.let { finalBugIssues["${bug.userId}:${bug.repoId}:$it"] = bug.id }
            }
        }
        for (list in listOf(updates, additions)) {
            val iterator = list.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (item.envelope.recordType != SYNC_BUG) continue
                val bug = decodeBugPayloadJson(item.payloadJson)
                val issueKey = bug.issueId?.let { "${bug.userId}:${bug.repoId}:$it" }
                val holder = issueKey?.let { finalBugIssues[it] }
                val problem = when {
                    bug.linkedItemId != null && (bug.linkedItemId !in survivingFeatureIds ||
                        featureOwners[bug.linkedItemId] != (bug.userId to bug.repoId)) ->
                        "Bug “${bug.title}” links to a feature that is not available on this device."
                    holder != null && holder != item.canonicalId ->
                        "Bug “${bug.title}” tracks a GitHub issue already tracked by a different record on this device."
                    else -> null
                }
                if (problem != null) {
                    problems += DependencyProblem(SYNC_BUG, item.canonicalId, problem)
                    iterator.remove()
                } else if (issueKey != null) {
                    finalBugIssues[issueKey] = item.canonicalId
                }
            }
        }

        // A feature deletion must not silently unlink locally surviving dependents. The user can
        // unlink them explicitly and retry; planned updates/deletions are evaluated as a final graph.
        val plannedFeatures = (additions + updates).filter { it.envelope.recordType == SYNC_FEATURE }.associateBy { it.canonicalId }
        val plannedBugs = (additions + updates).filter { it.envelope.recordType == SYNC_BUG }.associateBy { it.canonicalId }
        for (deletedId in featureDeletions) {
            val linkedFeature = local.records.values.filter { it.recordType == SYNC_FEATURE && it.recordId !in featureDeletions }
                .any { record ->
                    val value = plannedFeatures[record.recordId]?.payloadJson ?: record.payloadJson
                    decodeFeaturePayloadJson(value).linkedSimpleId == deletedId
                }
            val linkedBug = local.records.values.filter { it.recordType == SYNC_BUG && it.recordId !in bugDeletions }
                .any { record ->
                    val value = plannedBugs[record.recordId]?.payloadJson ?: record.payloadJson
                    decodeBugPayloadJson(value).linkedItemId == deletedId
                }
            if (linkedFeature || linkedBug) problems += DependencyProblem(SYNC_FEATURE, deletedId,
                "A feature deletion has linked local records. Unlink or move them before retrying.")
        }

        // A category deletion must not strand features that remain on this device. Convert it to
        // a conflict preserving both the deletion and the category instead of breaking references.
        val finalFeatureCategories = mutableMapOf<String, String>()
        val plannedFeatureById = (additions + updates)
            .filter { it.envelope.recordType == SYNC_FEATURE }
            .associateBy { it.canonicalId }
        for (record in local.records.values.filter { it.recordType == SYNC_FEATURE }) {
            if (record.recordId in featureDeletions) continue
            val planned = plannedFeatureById[record.recordId]
            finalFeatureCategories[record.recordId] = planned?.let { decodeFeaturePayloadJson(it.payloadJson).categoryId }
                ?: decodeFeaturePayloadJson(record.payloadJson).categoryId
        }
        for (item in plannedFeatureById.values) {
            if (item.canonicalId !in finalFeatureCategories) {
                finalFeatureCategories[item.canonicalId] = decodeFeaturePayloadJson(item.payloadJson).categoryId
            }
        }
        val deletionIterator = deletions.iterator()
        while (deletionIterator.hasNext()) {
            val deletion = deletionIterator.next()
            if (deletion.envelope.recordType != SYNC_CATEGORY) continue
            if (finalFeatureCategories.values.contains(deletion.canonicalId)) {
                deletionIterator.remove()
                val localCategory = local.records[SYNC_CATEGORY to deletion.canonicalId]
                if (localCategory != null) {
                    addDeleteConflict(deletion, deletion.canonicalId, localCategory)
                }
            }
        }

        val warnings = buildList {
            if (conflicts.isNotEmpty()) add("Some records changed on both devices. Both versions are preserved for your review; nothing was overwritten silently.")
            if (deletions.isNotEmpty() || tombstoneStores.isNotEmpty()) add("Deletions from the other device will be applied. Deleted records keep a tombstone so the deletion can continue to propagate.")
            if (problems.isNotEmpty()) add("The package will not be applied until its dependency problems are resolved. You can retry the same file.")
        }
        return base.copy(
            additions = additions.toList(), updates = updates.toList(), deletions = deletions.toList(),
            tombstoneStores = tombstoneStores.toList(), conflicts = conflicts.toList(),
            skipped = skipped.toList(), problems = problems.toList(), warnings = warnings,
            categoryAliases = newCategoryAliases.toMap()
        )
    }
}

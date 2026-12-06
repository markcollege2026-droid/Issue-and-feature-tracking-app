package dev.repositorytracker

/**
 * Pure merge planning for device sync. The planner depends only on validated [SyncPackage] data
 * and a [LocalSyncState] snapshot; it has no Android, Room, file or Firebase dependencies, so a
 * future transport can feed received envelopes through exactly the same decisions.
 *
 * Decisions are based on content hashes and each side's recorded base (the last common version),
 * never on timestamps alone:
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
    val importedPackageIds: Set<String> = emptySet()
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
    val duplicatePackage: Boolean = false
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

        val localCategoriesByNameKey = mutableMapOf<String, LocalRecordState>()
        val localBugsByIssue = mutableMapOf<String, LocalRecordState>()
        for (record in local.records.values) {
            when (record.recordType) {
                SYNC_CATEGORY -> runCatching { decodeCategoryPayloadJson(record.payloadJson) }.getOrNull()?.let { category ->
                    localCategoriesByNameKey["${category.userId}:${category.repoId}:${category.nameKey}"] = record
                }
                SYNC_BUG -> runCatching { decodeBugPayloadJson(record.payloadJson) }.getOrNull()?.let { bug ->
                    bug.issueId?.let { localBugsByIssue["${bug.userId}:${bug.repoId}:$it"] = record }
                }
            }
        }

        // Reconcile independently created records that share a stable natural identity: categories
        // by (user, repository, nameKey) and tracked bugs by (user, repository, GitHub issue ID).
        // The receiving device's local ID becomes canonical so no uniqueness constraint is broken.
        val remap = mutableMapOf<Pair<String, String>, String>()
        fun canonicalId(envelope: SyncEnvelope): String {
            remap[envelope.recordType to envelope.recordId]?.let { return it }
            val payload = envelope.payload ?: return envelope.recordId
            val canonical = when (envelope.recordType) {
                SYNC_CATEGORY -> runCatching { decodeCategoryPayload(payload) }.getOrNull()?.let { category ->
                    localCategoriesByNameKey["${category.userId}:${category.repoId}:${category.nameKey}"]?.recordId
                }
                SYNC_BUG -> runCatching { decodeBugPayload(payload) }.getOrNull()?.let { bug ->
                    bug.issueId?.let { localBugsByIssue["${bug.userId}:${bug.repoId}:$it"] }?.recordId
                }
                else -> null
            }
            val result = if (envelope.recordType to envelope.recordId in local.records ||
                envelope.recordType to envelope.recordId in local.tombstones) envelope.recordId else canonical ?: envelope.recordId
            remap[envelope.recordType to envelope.recordId] = result
            return result
        }

        fun normalized(envelope: SyncEnvelope): PlannedRecord {
            val canonical = canonicalId(envelope)
            val payload = envelope.payload!!
            val json = when (envelope.recordType) {
                SYNC_CATEGORY -> categoryPayloadJson(decodeCategoryPayload(payload).copy(id = canonical))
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
                        envelope.schemaVersion >= 2 && localRecord.contentHash in envelope.ancestorHashes ->
                            updates += remote
                        remote.contentHash in localRecord.ancestorHashes ->
                            skipped += SkippedRecord(type, remote.canonicalId, envelope, remote.contentHash, "known-ancestor")
                        envelope.baseHash != null && envelope.baseHash == localRecord.contentHash ->
                            updates += remote
                        envelope.previousHash != null && envelope.previousHash == localRecord.contentHash ->
                            updates += remote
                        localRecord.baseHash != null && localRecord.baseHash == remote.contentHash ->
                            skipped += SkippedRecord(type, remote.canonicalId, envelope, remote.contentHash, "keep-local")
                        localRecord.previousHash != null && localRecord.previousHash == remote.contentHash ->
                            skipped += SkippedRecord(type, remote.canonicalId, envelope, remote.contentHash, "keep-local")
                        localRecord.contentHash == localRecord.baseHash && envelope.baseHash != null &&
                            envelope.baseHash == localRecord.baseHash -> updates += remote
                        else -> addConflict(remote, remote.canonicalId, localRecord.payloadJson,
                            localRecord.revision, localRecord.modifiedAt, localRecord.originDeviceId, false, localRecord.contentHash)
                    }
                }
                localTombstone != null -> {
                    if (remote.contentHash == localTombstone.baseHash ||
                        remote.contentHash == localTombstone.contentHash ||
                        remote.contentHash == localTombstone.previousHash ||
                        remote.contentHash in localTombstone.ancestorHashes) {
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
                        remote.contentHash == localRecord.contentHash -> deletions += planned
                        envelope.schemaVersion >= 2 && localRecord.contentHash in envelope.ancestorHashes -> deletions += planned
                        envelope.baseHash != null && envelope.baseHash == localRecord.contentHash -> deletions += planned
                        envelope.previousHash != null && envelope.previousHash == localRecord.contentHash -> deletions += planned
                        localRecord.contentHash == localRecord.baseHash && envelope.baseHash != null &&
                            envelope.baseHash == localRecord.baseHash -> deletions += planned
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

        // Category name collisions: simulate the final nameKey map (deletions free their keys).
        val categoryDeletions = deletions.filter { it.envelope.recordType == SYNC_CATEGORY }.map { it.canonicalId }.toSet()
        val finalCategoryKeys = mutableMapOf<String, String>() // nameKey -> category id
        val finalCategoryTypes = mutableMapOf<String, String>()
        for (record in local.records.values.filter { it.recordType == SYNC_CATEGORY }) {
            if (record.recordId in categoryDeletions) continue
            runCatching { decodeCategoryPayloadJson(record.payloadJson) }.getOrNull()?.let { category ->
                finalCategoryKeys["${category.userId}:${category.repoId}:${category.nameKey}"] = category.id
                finalCategoryTypes[category.id] = category.type
            }
        }
        fun filterCategoryCollisions(list: MutableList<PlannedRecord>) {
            val iterator = list.iterator()
            while (iterator.hasNext()) {
                val item = iterator.next()
                if (item.envelope.recordType != SYNC_CATEGORY) continue
                val category = decodeCategoryPayloadJson(item.payloadJson)
                val key = "${category.userId}:${category.repoId}:${category.nameKey}"
                val holder = finalCategoryKeys[key]
                if (holder != null && holder != item.canonicalId) {
                    problems += DependencyProblem(SYNC_CATEGORY, item.canonicalId,
                        "Category name “${category.name}” already exists on this device with different contents.")
                    iterator.remove()
                } else {
                    finalCategoryKeys[key] = item.canonicalId
                    finalCategoryTypes[item.canonicalId] = category.type
                }
            }
        }
        filterCategoryCollisions(updates)
        filterCategoryCollisions(additions)

        // Feature dependencies: required category must survive, soft links must resolve.
        val featureDeletions = deletions.filter { it.envelope.recordType == SYNC_FEATURE }.map { it.canonicalId }.toSet()
        val survivingFeatureIds = mutableSetOf<String>()
        for (record in local.records.values.filter { it.recordType == SYNC_FEATURE }) {
            if (record.recordId !in featureDeletions) survivingFeatureIds += record.recordId
        }
        survivingFeatureIds += additions.filter { it.envelope.recordType == SYNC_FEATURE }.map { it.canonicalId }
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
                        finalCategoryTypes[feature.categoryId] != feature.type ->
                            "Feature “${feature.title}” references a category of a different kind."
                        feature.linkedSimpleId != null && feature.linkedSimpleId !in survivingFeatureIds ->
                            "Feature “${feature.title}” links to a feature that is not available on this device."
                        else -> null
                    }
                    if (problem != null) {
                        problems += DependencyProblem(SYNC_FEATURE, item.canonicalId, problem)
                        iterator.remove()
                        if (survivingFeatureIds.remove(item.canonicalId)) removedFeature = true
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
                    bug.linkedItemId != null && bug.linkedItemId !in survivingFeatureIds ->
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
            if (problems.isNotEmpty()) add("Some records were skipped because their dependencies are not available on this device. No broken relationships were created.")
        }
        return base.copy(
            additions = additions.toList(), updates = updates.toList(), deletions = deletions.toList(),
            tombstoneStores = tombstoneStores.toList(), conflicts = conflicts.toList(),
            skipped = skipped.toList(), problems = problems.toList(), warnings = warnings
        )
    }
}

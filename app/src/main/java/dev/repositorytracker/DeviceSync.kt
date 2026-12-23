package dev.repositorytracker

import androidx.room.withTransaction
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

data class ImportSummary(
    val packageId: String, val additions: Int = 0, val updates: Int = 0, val deletions: Int = 0,
    val conflictsCreated: Int = 0, val skipped: Int = 0, val problems: Int = 0,
    val duplicatePackage: Boolean = false, val blocked: Boolean = false,
    /** D4-3 identical-state joins this import performed (plan E10); always 0 for schema 2. */
    val joins: Int = 0
)

data class ExchangeStatus(
    val deviceId: String = "", val lastExportAt: Long = 0, val lastExportPackageId: String? = null,
    val lastImportAt: Long = 0, val lastImportPackageId: String? = null,
    val knownDeviceIds: List<String> = emptyList(), val openConflictCount: Int = 0,
    val lastRejectedAt: Long = 0, val lastRejection: String? = null
)

data class ExportedSyncPackage(val pkg: SyncPackage, val json: String, val fileName: String)

/** The confirmed preview no longer describes the current transaction's plan. */
class SyncPreviewChangedException(val updatedPlan: MergePlan) : Exception("The workspace changed. Review the updated import before confirming.")

/**
 * Maintains synchronization metadata for locally maintained records. Every TrackerStore mutation
 * path records its change here (or through [DeviceSyncService] repair on export) so exports always
 * carry current revisions and hashes. Sample-workspace records (user ID <= 0) are never tracked.
 */
class SyncRecorder(private val db: TrackerDatabase) {
    private val dao get() = db.dao()
    private val syncDao get() = db.syncDao()

    suspend fun deviceId(): String = deviceLock.withLock {
        syncDao.device()?.let { return@withLock it.deviceId }
        val created = SyncDeviceRow(1, uuid(), now())
        syncDao.saveDevice(created)
        syncDao.device()?.deviceId ?: created.deviceId
    }

    suspend fun touchCategory(category: Category, modifiedAt: Long = now()) {
        if (category.userId <= 0) return
        val json = canonicalPayloadJson(SYNC_CATEGORY, category)
        touch(SYNC_CATEGORY, category.id, category.userId, category.repoId, json, modifiedAt)
    }

    suspend fun touchFeature(feature: Feature) {
        if (feature.userId <= 0) return
        val json = canonicalPayloadJson(SYNC_FEATURE, feature)
        touch(SYNC_FEATURE, feature.id, feature.userId, feature.repoId, json,
            feature.updatedAt.takeIf { it > 0 } ?: now())
    }

    suspend fun touchBug(bug: Bug) {
        if (bug.userId <= 0) return
        val json = canonicalPayloadJson(SYNC_BUG, bug)
        touch(SYNC_BUG, bug.id, bug.userId, bug.repoId, json, bug.updatedAt.takeIf { it > 0 } ?: now())
    }

    suspend fun touchCategoryById(id: String) = syncDao.categoryById(id)?.let { touchCategory(it) }
    suspend fun touchFeatureById(id: String) = dao.feature(id)?.let { touchFeature(it) }
    suspend fun touchBugById(id: String) = dao.bug(id)?.let { touchBug(it) }

    suspend fun tombstoneCategory(category: Category) {
        if (category.userId <= 0) return
        tombstone(SYNC_CATEGORY, category.id, category.userId, category.repoId,
            canonicalPayloadJson(SYNC_CATEGORY, category))
    }

    suspend fun tombstoneFeature(feature: Feature) {
        if (feature.userId <= 0) return
        tombstone(SYNC_FEATURE, feature.id, feature.userId, feature.repoId,
            canonicalPayloadJson(SYNC_FEATURE, feature))
    }

    suspend fun tombstoneBug(bug: Bug) {
        if (bug.userId <= 0) return
        tombstone(SYNC_BUG, bug.id, bug.userId, bug.repoId, canonicalPayloadJson(SYNC_BUG, bug))
    }

    private suspend fun touch(type: String, id: String, userId: Long, repoId: Long, json: String, modifiedAt: Long) {
        val meta = syncDao.meta(type, id)
        syncDao.saveMeta(SyncRecordMeta(type, id, userId, repoId,
            revision = (meta?.revision ?: 0) + 1, baseRevision = meta?.baseRevision ?: 0,
            baseHash = meta?.baseHash, contentHash = syncContentHash(json),
            modifiedAt = modifiedAt, originDeviceId = deviceId(),
            previousHash = meta?.contentHash, previousRevision = meta?.revision ?: 0,
            ancestorHashesJson = encodeAncestorHashes(retainAncestorHashes(
                syncContentHash(json), listOfNotNull(meta?.contentHash), decodeAncestorHashes(meta?.ancestorHashesJson ?: "[]"),
                listOfNotNull(meta?.baseHash, meta?.previousHash)))))
        if (syncDao.tombstone(type, id) != null) syncDao.deleteTombstone(type, id)
    }

    private suspend fun tombstone(type: String, id: String, userId: Long, repoId: Long, json: String) {
        val meta = syncDao.meta(type, id)
        val hash = syncContentHash(json)
        // The tombstone's base is the last genuinely common version (meta.base*), never the
        // version being deleted: a deleter-side edit that was never synchronized must not make
        // the deletion look based on a version the other device has seen. previousHash is the
        // known ancestor preceding the deleted version on this device.
        val previousHash = when {
            meta == null -> null
            meta.contentHash == hash -> meta.previousHash
            else -> meta.contentHash
        }
        val previousRevision = when {
            meta == null -> 0L
            meta.contentHash == hash -> meta.previousRevision
            else -> meta.revision
        }
        val ancestors = retainAncestorHashes(hash,
            if (meta?.contentHash == hash) emptyList() else listOfNotNull(meta?.contentHash),
            decodeAncestorHashes(meta?.ancestorHashesJson ?: "[]"),
            listOfNotNull(previousHash, meta?.baseHash))
        syncDao.saveTombstone(SyncTombstone(type, id, userId, repoId,
            revision = (meta?.revision ?: 0) + 1, baseRevision = meta?.baseRevision ?: 0,
            baseHash = meta?.baseHash,
            modifiedAt = now(), originDeviceId = deviceId(), payloadJson = json,
            previousHash = previousHash, previousRevision = previousRevision,
            ancestorHashesJson = encodeAncestorHashes(ancestors)))
        syncDao.deleteMeta(type, id)
    }

    companion object {
        private val deviceLock = Mutex()
    }
}

/**
 * Room-bound device synchronization service: export, validated preview, transactional import and
 * conflict resolution. Serialization ([SyncPackageCodec]), planning ([SyncMergePlanner]) and this
 * persistence layer are separate so a future Firebase transport can reuse the same package format
 * and merge rules. This service never reads credentials or authentication state; synchronization
 * identity is solely the immutable GitHub user ID and repository IDs carried by the records.
 */
@Singleton
class DeviceSyncService @Inject constructor(private val db: TrackerDatabase) {
    private val dao get() = db.dao()
    private val syncDao get() = db.syncDao()
    private val recorder = SyncRecorder(db)
    private val eventRecorder = SyncEventRecorder(db)

    suspend fun deviceId(): String = recorder.deviceId()

    internal suspend fun setDeviceIdForTests(deviceId: String) {
        syncDao.saveDevice(SyncDeviceRow(1, deviceId, now()))
    }

    suspend fun createExport(userId: Long, createdAt: Long = now()): ExportedSyncPackage {
        val pkg = exportPackage(userId, createdAt)
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(createdAt))
        return ExportedSyncPackage(pkg, SyncPackageCodec.encode(pkg), "repo-ledger-sync-$date-${pkg.packageId.take(8)}.json")
    }

    /**
     * Builds a package containing every eligible record and tombstone for [userId]. Metadata is
     * repaired first (records predating sync, or changed by a path that missed recording, receive
     * a fresh revision), then envelopes carry each record's current revision, its genuine common
     * base and its immediate predecessor. Export deliberately does NOT advance any base: creating
     * a package proves nothing about whether another device receives it, and advancing the base
     * would make a later independent edit on the other device look one-sided. Bases advance only
     * when a version is successfully imported here or a conflict is resolved.
     */
    suspend fun exportPackage(userId: Long, createdAt: Long = now()): SyncPackage {
        if (userId <= 0) throw UserError("Connect a GitHub account before exporting a sync package. The sample workspace stays on this device.")
        // Baseline first (plan 5.1): a graph needs a sealed frontier for every record.
        return eventRecorder.local(setOf(userId)) {
            if (db.inTransaction()) buildExportLocked(userId, createdAt, withGraph = true)
            else db.withTransaction { buildExportLocked(userId, createdAt, withGraph = true) }
        }
    }

    /**
     * Schema-2 compatibility export (D4-1): records and tombstones exactly as Stage 3 built
     * them — no event graph, so the file stays readable by older installations. This is the
     * export the over-limit message points at; it succeeds whenever Stage 3's export did.
     */
    suspend fun exportLegacyPackage(userId: Long, createdAt: Long = now()): SyncPackage {
        if (userId <= 0) throw UserError("Connect a GitHub account before exporting a sync package. The sample workspace stays on this device.")
        return if (db.inTransaction()) buildExportLocked(userId, createdAt, withGraph = false)
        else db.withTransaction { buildExportLocked(userId, createdAt, withGraph = false) }
    }

    /** Builds the export inside a transaction: its caller's, or one it opens itself. */
    private suspend fun buildExportLocked(userId: Long, createdAt: Long, withGraph: Boolean): SyncPackage {
            val deviceId = recorder.deviceId()
            repairMetasLocked(userId, createdAt)
            val categories = dao.categories(userId).first()
            val features = dao.features(userId).first()
            val bugs = dao.bugs(userId).first()
            val metas = syncDao.metas(userId).associateBy { it.recordType to it.recordId }
            fun envelope(type: String, id: String, repoId: Long, json: String): SyncEnvelope {
                val meta = metas.getValue(type to id)
                return SyncEnvelope(SYNC_SCHEMA_VERSION, type, id, userId, repoId, meta.revision,
                    meta.baseRevision, meta.baseHash, meta.contentHash, meta.modifiedAt,
                    meta.originDeviceId, deleted = false, payload = payloadJsonOf(type, json),
                    previousHash = meta.previousHash, previousRevision = meta.previousRevision,
                    ancestorHashes = retainAncestorHashes(meta.contentHash,
                        decodeAncestorHashes(meta.ancestorHashesJson),
                        listOfNotNull(meta.previousHash, meta.baseHash)))
            }
            val records = mutableListOf<SyncEnvelope>()
            categories.forEach { records += envelope(SYNC_CATEGORY, it.id, it.repoId, canonicalPayloadJson(SYNC_CATEGORY, it)) }
            features.forEach { records += envelope(SYNC_FEATURE, it.id, it.repoId, canonicalPayloadJson(SYNC_FEATURE, it)) }
            bugs.forEach { records += envelope(SYNC_BUG, it.id, it.repoId, canonicalPayloadJson(SYNC_BUG, it)) }
            val tombstones = syncDao.tombstones(userId).filter { it.repoId > 0 }.map { tomb ->
                SyncEnvelope(SYNC_SCHEMA_VERSION, tomb.recordType, tomb.recordId, userId, tomb.repoId,
                    tomb.revision, tomb.baseRevision, tomb.baseHash, syncContentHash(tomb.payloadJson),
                    tomb.modifiedAt, tomb.originDeviceId, deleted = true, payload = payloadJsonOf(tomb.recordType, tomb.payloadJson),
                    previousHash = tomb.previousHash, previousRevision = tomb.previousRevision,
                    ancestorHashes = retainAncestorHashes(syncContentHash(tomb.payloadJson),
                        decodeAncestorHashes(tomb.ancestorHashesJson),
                        listOfNotNull(tomb.previousHash, tomb.baseHash)))
            }
            val reposById = dao.repos(userId).first().filter { it.id > 0 }.associateBy { it.id }
            val referencedRepoIds = (records.map { it.gitHubRepositoryId } + tombstones.map { it.gitHubRepositoryId }).toSet()
            val repositories = (reposById.keys + referencedRepoIds).sorted().map { repoId ->
                reposById[repoId]?.let { SyncRepoRef(repoId, it.owner, it.name, it.url) }
                    ?: SyncRepoRef(repoId)
            }
            val base = SyncPackage(SYNC_FORMAT, uuid(), SYNC_SCHEMA_VERSION, createdAt, deviceId, userId,
                repositories,
                records.sortedWith(compareBy({ it.recordType }, { it.recordId })),
                tombstones.sortedWith(compareBy({ it.recordType }, { it.recordId })))
            if (!withGraph) {
                SyncPackageCodec.validate(base)
                return base
            }
            // Defect B (owner policy 2026-12-23): the default export is a schema-3 package
            // or it fails with a clear error — never a silent schema-2 fallback, never a
            // partial file or database write.
            val pkg = base.copy(eventGraph = eventGraphLocked(base))
            checkGraphCapacity(pkg)
            return pkg
    }

    /**
     * Full-ancestry graph for [pkg]'s records (plan 5.1): every sealed record contributes its
     * frontier plus all ancestors reachable in storage, and a parent row that is missing is an
     * explicit external boundary. Owner policy 2026-12-23 (defect B): an unusable seal, a
     * malformed frontier, a missing event, an envelope/graph disagreement or an over-limit
     * package fails the whole export with a clear, actionable error — the default export
     * never degrades to schema 2 and never writes a partial result.
     */
    private suspend fun eventGraphLocked(pkg: SyncPackage): SyncPackageV3 {
        val eventDao = db.syncEventDao()
        val shipped = mutableListOf<WireEvent>()
        val heads = mutableListOf<WireHead>()
        val external = LinkedHashMap<String, WireExternalEvent>()
        val included = mutableSetOf<String>()
        for (envelope in pkg.records + pkg.tombstones) {
            val source = WireSource(envelope.gitHubUserId, envelope.gitHubRepositoryId,
                envelope.recordType, envelope.recordId)
            val seal = eventDao.alignment(source.userId, source.repoId, source.recordType,
                source.sourceId) ?: exportRefuse("This record has no sync seal")
            val logical = seal.logicalId ?: exportRefuse(
                "This record's sync seal is incomplete (no logical identity)")
            val shownId = seal.eventId ?: exportRefuse("This record's sync seal names no event")
            if (seal.reason != null) exportRefuse(
                "This record's sync seal is missing or damaged (${seal.reason})")
            val frontier = try {
                Json.decodeFromString<List<String>>(seal.expectedHeads).toSet()
            } catch (e: Exception) {
                exportRefuse("This record's event head frontier is malformed")
            }
            if (frontier.isEmpty() || shownId !in frontier) exportRefuse(
                "This record's sync seal is not on its event frontier")
            val stored = eventDao.heads(source.userId, source.repoId, source.recordType, logical)
                .map { it.eventId }.toSet()
            if (stored != frontier) exportRefuse(
                "This record's stored event heads no longer match its seal")
            val shown = loadWireEvent(shownId) ?: exportRefuse(
                "This record's event history is missing a referenced event")
            if (shown.source != source || shown.logicalId != logical ||
                shown.deleted != envelope.deleted
            ) exportRefuse("This record's recorded event history does not match its current state")
            val payload = envelope.payload ?: exportRefuse("This record has no data to export")
            try {
                if (SyncPackageV3Codec.canonicalPayload(shown.payload) !=
                    SyncPackageV3Codec.canonicalPayload(payload)
                ) exportRefuse("This record's recorded event history does not match its current state")
            } catch (e: SyncRejectException) {
                exportRefuse("This record's recorded event history does not match its current state")
            }
            val stack = ArrayDeque<String>()
            for (id in frontier) if (id !in included) stack.addLast(id)
            while (stack.isNotEmpty()) {
                val id = stack.removeLast()
                if (!included.add(id)) continue
                val wire = loadWireEvent(id) ?: exportRefuse(
                    "This record's event history is missing a referenced event")
                if (wire.source != source || wire.logicalId != logical) exportRefuse(
                    "This record's recorded event history does not match its current state")
                shipped += wire
                for (parent in wire.parents) {
                    if (eventDao.event(parent) != null) {
                        stack.addLast(parent)
                    } else if (parent !in external) {
                        external[parent] = WireExternalEvent(parent, wire.source, wire.logicalId)
                    }
                }
            }
            heads += WireHead(logical, shownId)
            for (id in frontier.sorted()) if (id != shownId) heads += WireHead(logical, id)
        }
        return SyncPackageV3(SYNC_FORMAT, SYNC_EVENT_SCHEMA_VERSION, pkg.packageId,
            pkg.sourceDeviceId, pkg.gitHubUserId, pkg.createdAt,
            // Defect A: the wire file itself carries each declared repository's owner, name
            // and URL so a fresh importing device materialises a populated placeholder.
            pkg.repositories.map { WireRepoRef(it.repoId, it.owner, it.name, it.url) }, shipped,
            external.values.toList(), heads, emptyList())
    }

    /** Defect B: an export that cannot be built as schema 3 fails clearly and changes nothing. */
    private fun exportRefuse(detail: String): Nothing = throw UserError(
        "$detail, so a schema-3 export cannot be created. No export was created. Nothing was changed.")

    private suspend fun loadWireEvent(eventId: String): WireEvent? {
        val eventDao = db.syncEventDao()
        val row = eventDao.event(eventId) ?: return null
        return try {
            StoredWireEventCodec.load(row, eventDao.parents(eventId))
        } catch (e: Exception) {
            null
        }
    }

    /**
     * F6/D4-5, revised 2026-12-23 (defect B): a workspace whose full history would exceed
     * the codec limits fails safely — nothing is truncated, nothing is changed, no file is
     * produced. The old "export the compatibility package" instruction is gone with the
     * legacy export; there is no smaller export format and no history compaction, so the
     * error states exactly that.
     */
    private fun checkGraphCapacity(pkg: SyncPackage) {
        val graph = pkg.eventGraph ?: return
        val edges = graph.events.sumOf { it.parents.size }
        if (graph.events.size > SYNC_V3_MAX_EVENTS || edges > SYNC_V3_MAX_EDGES) {
            throw UserError("This workspace's full sync history (${graph.events.size} events, " +
                "$edges edges) exceeds the safe package limits ($SYNC_V3_MAX_EVENTS events, " +
                "$SYNC_V3_MAX_EDGES edges). No export was created. Nothing was changed. " +
                "This version ships no smaller export format.")
        }
        try {
            SyncPackageCodec.validate(pkg)
            SyncPackageCodec.encode(pkg)
        } catch (e: SyncRejectException) {
            throw UserError("This workspace's full sync history could not be packaged " +
                "(${e.message ?: "it is too large"}). No export was created. Nothing was changed.")
        }
    }

    /** Record a successful file save or initiation of sharing, not merely package creation. */
    suspend fun recordExport(packageId: String, at: Long = now()) = db.withTransaction {
        val state = syncDao.state() ?: SyncStateRow()
        syncDao.saveState(state.copy(lastExportAt = at, lastExportPackageId = packageId))
    }

    /**
     * Validates [pkg] against the target account and computes a preview without applying it.
     * Preview is strictly read-only: it writes nothing — no metadata repair, no tombstones, no
     * conflicts, no import history, not even a device row. Missing or stale metadata is
     * synthesized in memory by [loadLocalStateLocked] with exactly the rules the import-time
     * repair uses, so the preview matches what confirmation will compute. Confirmation always
     * re-validates and re-plans inside the import transaction, so a stale preview can never
     * authorize an unsafe import.
     */
    suspend fun preview(pkg: SyncPackage, targetUserId: Long): MergePlan {
        SyncPackageCodec.validate(pkg)
        if (pkg.gitHubUserId != targetUserId) {
            throw SyncRejectException("This package belongs to a different GitHub account and cannot be imported into this workspace.")
        }
        // §5.1 (I16): only a package whose records and event history agree takes the event
        // path; anything else keeps the schema-2 planner and its byte-identical behaviour.
        val eventPath = eventPathUsable(pkg)
        if (eventPath) validateEventGraphScope(pkg, targetUserId)
        return db.withTransaction {
            validateExistingImportLocked(pkg, targetUserId)
            validateGlobalOwnershipLocked(pkg)
            val plan = if (eventPath) {
                SyncEventMerge.plan(pkg, loadEventViewLocked(pkg, targetUserId))
            } else {
                SyncMergePlanner.plan(pkg, loadLocalStateLocked(targetUserId))
            }
            fillPreviewTokensLocked(plan, targetUserId)
        }
    }

    suspend fun previewJson(text: String, targetUserId: Long): Pair<SyncPackage, MergePlan> {
        val pkg = SyncPackageCodec.decode(text)
        return pkg to preview(pkg, targetUserId)
    }

    /**
     * Re-plans and applies [pkg] in a single transaction. Any failure rolls back every change and
     * the package is not recorded as imported.
     */
    suspend fun importPackage(pkg: SyncPackage, targetUserId: Long, expectedPlan: MergePlan? = null): ImportSummary {
        SyncPackageCodec.validate(pkg)
        if (pkg.gitHubUserId != targetUserId) {
            throw SyncRejectException("This package belongs to a different GitHub account and cannot be imported into this workspace.")
        }
        // §5.1 (I16): same gate as preview — a package whose records and event history
        // disagree keeps the schema-2 path and its byte-identical behaviour.
        val eventPath = eventPathUsable(pkg)
        if (eventPath) validateEventGraphScope(pkg, targetUserId)
        return db.withTransaction {
            val previousImport = validateExistingImportLocked(pkg, targetUserId)
            validateGlobalOwnershipLocked(pkg)
            // Plan before repair, using the same in-memory synthesis as preview. Both steps
            // run in the write transaction, so an approved plan cannot become stale while applied.
            // The event path plans from causal frontiers; either way the plan is computed
            // BEFORE the recorder's settle/baseline steps (§5.2 step 4: not even a baseline
            // may change the plan behind the confirmation).
            val plan = fillPreviewTokensLocked(
                if (eventPath) SyncEventMerge.plan(pkg, loadEventViewLocked(pkg, targetUserId))
                else SyncMergePlanner.plan(pkg, loadLocalStateLocked(targetUserId)),
                targetUserId)
            if (expectedPlan != null && plan != expectedPlan) throw SyncPreviewChangedException(plan)
            if (previousImport != null || plan.duplicatePackage)
                return@withTransaction ImportSummary(pkg.packageId, duplicatePackage = true)
            // Until individual outcomes can be recorded durably, never partially apply a
            // dependency-blocked package. The original file remains safe to retry later.
            if (plan.problems.isNotEmpty())
                return@withTransaction ImportSummary(pkg.packageId, problems = plan.problems.size,
                    skipped = plan.skipped.size, blocked = true)
            if (eventPath) {
                // §5.2: ingest the package's own history, apply the plan, move the local
                // frontiers onto the incoming heads, then — inside the recorder, after its
                // settle/baseline steps — verify every applied key against its incoming
                // event and clear its journal (§5.7: applied keys record no boundaries).
                // The recorder wraps everything in one transaction (I13): any failure rolls
                // back the ingest, the plan and the frontier move together.
                val graph = pkg.eventGraph ?: throw SyncRejectException(
                    "This package's records and event history disagree; it cannot be imported safely.")
                eventRecorder.eventImport(setOf(targetUserId), "import:${pkg.packageId}",
                    eventImportProofs(pkg, plan, targetUserId)) {
                    SyncEventIngest.ingest(db, graph.events,
                        graph.externalParents.mapTo(mutableSetOf()) { it.eventId })
                    repairMetasLocked(targetUserId, now())
                    val summary = applyPlanLocked(pkg, plan, targetUserId, now())
                    moveFrontiersLocked(pkg, plan, targetUserId)
                    applyJoinsLocked(plan, now())
                    summary
                }
            } else {
                // Record history for every changed record through the coordinator: baseline
                // the old state, apply the merge, then a legacy boundary per changed record
                // (or a child of the record's own seal when it is unchanged). Nothing here
                // can refuse: the old guard's refusals were the bug this stage fixes.
                eventRecorder.legacy(setOf(targetUserId), "import:${pkg.packageId}", appliedKeysOf(plan, targetUserId)) {
                    repairMetasLocked(targetUserId, now())
                    applyPlanLocked(pkg, plan, targetUserId, now())
                }
            }
        }
    }

    suspend fun importJson(text: String, targetUserId: Long): ImportSummary =
        importPackage(SyncPackageCodec.decode(text), targetUserId)

    /** Applies a previously computed plan transactionally. Used by tests to force a rollback. */
    internal suspend fun applyPlan(pkg: SyncPackage, plan: MergePlan, targetUserId: Long): ImportSummary =
        db.withTransaction {
            eventRecorder.legacy(setOf(targetUserId), "import:${pkg.packageId}", appliedKeysOf(plan, targetUserId)) {
                applyPlanLocked(pkg, plan, targetUserId, now())
            }
        }

    suspend fun openConflicts(userId: Long): List<SyncConflict> =
        syncDao.conflictList(userId).filter { it.status == SyncConflict.OPEN }

    suspend fun exchangeStatus(userId: Long): ExchangeStatus {
        val state = syncDao.state() ?: SyncStateRow()
        return ExchangeStatus(
            deviceId = recorder.deviceId(), lastExportAt = state.lastExportAt,
            lastExportPackageId = state.lastExportPackageId, lastImportAt = state.lastImportAt,
            lastImportPackageId = state.lastImportPackageId,
            knownDeviceIds = syncDao.imports(userId).map { it.sourceDeviceId }.distinct(),
            openConflictCount = openConflicts(userId).size,
            lastRejectedAt = state.lastRejectedAt, lastRejection = state.lastRejection
        )
    }

    suspend fun recordRejection(message: String) {
        db.withTransaction {
            val state = syncDao.state() ?: SyncStateRow()
            syncDao.saveState(state.copy(lastRejectedAt = now(), lastRejection = message.take(500)))
        }
    }

    /**
     * Resolves an open conflict. The chosen version becomes current with a fresh revision whose
     * base records the other version, so the resolution propagates on the next exchange instead of
     * re-conflicting. The losing version remains in the resolved conflict row.
     *
     * An event conflict (plan sections 5.5-5.6) additionally persists a `resolve` event whose
     * parents are exactly the two reviewed heads: the choice is refused unless that captured head
     * pair is still the record's shown frontier, and the frontier and seal move onto the new event
     * so every device holding either parent converges on the chosen state.
     */
    suspend fun resolveConflict(conflictId: String, keepLocal: Boolean, at: Long = now()) {
        val seed = syncDao.conflict(conflictId) ?: throw UserError("This conflict no longer exists.")
        val seedKey = RecordKey(seed.userId, seed.repoId, seed.recordType, seed.recordId)
        // The whole resolution runs as one coordinator boundary: keep-local changes no
        // canonical row (metadata only), while accepting the remote writes a child of the
        // record's own seal, or a legacy conflict boundary when it has no seal yet.
        // An event conflict journals under its reviewed head-pair key (plan 5.5); the record's
        // state matches the resolve event, so recording settles that entry against the new seal
        // without writing a boundary or a child of it.
        val index = if (seed.conflictKey.startsWith("event:")) seed.conflictKey else "conflict:$conflictId"
        eventRecorder.legacy(setOf(seed.userId), index, mapOf(seedKey to null)) {
            val conflict = syncDao.conflict(conflictId) ?: throw UserError("This conflict no longer exists.")
            if (conflict.status != SyncConflict.OPEN) throw UserError("This conflict was already resolved.")
            repairMetasLocked(conflict.userId, at)
            val deviceId = recorder.deviceId()
            val type = conflict.recordType
            val id = conflict.recordId
            val metaBefore = syncDao.meta(type, id)
            val tombBefore = syncDao.tombstone(type, id)
            val localHash = currentHashLocked(type, id) ?: metaBefore?.contentHash
                ?: tombBefore?.payloadJson?.let(::syncContentHash)
            val localAncestors = decodeAncestorHashes(metaBefore?.ancestorHashesJson
                ?: tombBefore?.ancestorHashesJson ?: "[]")
            val remoteHash = conflict.remotePayloadJson?.let { syncContentHash(it) }
            val remoteAncestors = decodeAncestorHashes(conflict.remoteAncestorHashesJson)
            // A conflict captures a specific local revision. Never discard a later edit,
            // deletion, or restoration by applying a decision made for that old snapshot.
            val liveHash = currentHashLocked(type, id)
            val snapshotHash = conflict.localPayloadJson?.let(::syncContentHash)
            val currentRevision = if (conflict.localDeleted) tombBefore?.revision else metaBefore?.revision
            val stateMatches = if (conflict.localDeleted) liveHash == null && tombBefore != null
                else liveHash != null && tombBefore == null
            val currentSnapshotHash = if (conflict.localDeleted) tombBefore?.payloadJson?.let(::syncContentHash) else liveHash
            // Plan 5.6: an event conflict is decided only while the captured head pair is
            // still the record's shown frontier. The resolve event is built and wire-validated
            // against that live frontier here, before the shared snapshot guard below; nothing
            // is written until both guards have passed.
            val resolveEvent = if (conflict.conflictKey.startsWith("event:")) {
                buildResolveEventLocked(conflict, keepLocal, at, deviceId)
            } else null
            if (!stateMatches || currentRevision != conflict.localRevision || currentSnapshotHash != snapshotHash) {
                throw UserError("This record changed after the conflict was created. Review a fresh conflict before deciding.")
            }
            if (resolveEvent != null) persistResolveEventLocked(resolveEvent)
            if (keepLocal) {
                when {
                    conflict.localDeleted -> {
                        val tomb = syncDao.tombstone(type, id)
                        if (tomb != null) {
                            val lineage = retainAncestorHashes(syncContentHash(tomb.payloadJson),
                                listOfNotNull(remoteHash ?: tomb.previousHash), decodeAncestorHashes(tomb.ancestorHashesJson), remoteAncestors,
                                listOfNotNull(tomb.previousHash, tomb.baseHash))
                            syncDao.saveTombstone(tomb.copy(
                                revision = maxOf(tomb.revision, conflict.remoteRevision) + 1,
                                baseRevision = conflict.remoteRevision, baseHash = remoteHash,
                                modifiedAt = at, originDeviceId = deviceId,
                                previousHash = remoteHash ?: tomb.previousHash,
                                previousRevision = conflict.remoteRevision,
                                ancestorHashesJson = encodeAncestorHashes(lineage)))
                        }
                    }
                    else -> {
                        val meta = syncDao.meta(type, id)
                        val hash = currentHashLocked(type, id) ?: meta?.contentHash
                        if (meta != null && hash != null) {
                            val lineage = retainAncestorHashes(hash, listOfNotNull(remoteHash ?: meta.previousHash),
                                decodeAncestorHashes(meta.ancestorHashesJson), remoteAncestors,
                                listOfNotNull(meta.previousHash, meta.baseHash))
                            syncDao.saveMeta(meta.copy(
                                revision = maxOf(meta.revision, conflict.remoteRevision) + 1,
                                baseRevision = conflict.remoteRevision, baseHash = remoteHash,
                                contentHash = hash, modifiedAt = at, originDeviceId = deviceId,
                                previousHash = remoteHash ?: meta.previousHash,
                                previousRevision = conflict.remoteRevision,
                                ancestorHashesJson = encodeAncestorHashes(lineage)))
                        }
                    }
                }
            } else if (conflict.remoteDeleted) {
                if (type == SYNC_CATEGORY && syncDao.featuresInCategory(id).isNotEmpty())
                    throw UserError("Move this category's features before accepting its deletion.")
                if (type == SYNC_FEATURE && (syncDao.featuresLinkingTo(id).any { it.id != id } || syncDao.bugsLinkingTo(id).isNotEmpty()))
                    throw UserError("Unlink dependent records before accepting this feature deletion.")
                deleteRecordLocked(type, id, conflict.userId, conflict.repoId, at, moveCategoryDependents = false)
                // Preserve both known branches in the deletion lineage. The remote tombstone's
                // last live payload remains the tombstone content; the local competing version
                // is retained as a known ancestor of this explicit conflict resolution.
                val hasRemoteBase = conflict.remoteBaseHash != null
                val remotePayload = conflict.remotePayloadJson.orEmpty()
                val deletedPayloadHash = syncContentHash(remotePayload)
                val lineage = retainAncestorHashes(deletedPayloadHash, listOfNotNull(conflict.remotePreviousHash ?: localHash),
                    remoteAncestors, listOfNotNull(localHash), localAncestors, listOfNotNull(conflict.remoteBaseHash))
                syncDao.saveTombstone(SyncTombstone(type, id, conflict.userId, conflict.repoId,
                    revision = maxOf(metaBefore?.revision ?: tombBefore?.revision ?: 0, conflict.remoteRevision) + 1,
                    baseRevision = if (hasRemoteBase) conflict.remoteBaseRevision else conflict.remoteRevision,
                    baseHash = if (hasRemoteBase) conflict.remoteBaseHash else remoteHash, modifiedAt = at,
                    originDeviceId = deviceId, payloadJson = remotePayload,
                    previousHash = conflict.remotePreviousHash ?: localHash,
                    previousRevision = conflict.remotePreviousRevision.takeIf { it > 0 } ?: metaBefore?.revision ?: 0,
                    ancestorHashesJson = encodeAncestorHashes(lineage)))
                syncDao.deleteMeta(type, id)
            } else {
                val payloadJson = conflict.remotePayloadJson ?: throw UserError("This conflict has no imported version to accept.")
                val currentHash = remoteHash ?: syncContentHash(payloadJson)
                val localRevision = metaBefore?.revision ?: tombBefore?.revision ?: 0
                val lineage = retainAncestorHashes(currentHash, listOfNotNull(localHash ?: conflict.remotePreviousHash),
                    remoteAncestors, localAncestors,
                    listOfNotNull(conflict.remotePreviousHash, conflict.remoteBaseHash))
                val newRevision = maxOf(localRevision, conflict.remoteRevision) + 1
                validateResolvedPayloadLocked(type, payloadJson, conflict.userId, conflict.repoId, id)
                upsertPayloadLocked(type, payloadJson)
                syncDao.deleteTombstone(type, id)
                syncDao.saveMeta(SyncRecordMeta(type, id, conflict.userId, conflict.repoId,
                    revision = newRevision, baseRevision = conflict.remoteRevision,
                    baseHash = remoteHash, contentHash = currentHash, modifiedAt = at,
                    originDeviceId = deviceId, previousHash = localHash ?: conflict.remotePreviousHash,
                    previousRevision = metaBefore?.revision ?: conflict.remotePreviousRevision,
                    ancestorHashesJson = encodeAncestorHashes(lineage)))
            }
            if (resolveEvent != null) swapFrontierOntoResolveLocked(resolveEvent)
            syncDao.saveConflictResolved(conflict.copy(status = SyncConflict.RESOLVED,
                resolution = if (keepLocal) SyncConflict.KEPT_LOCAL else SyncConflict.ACCEPTED_REMOTE, resolvedAt = at))
        }
    }

    /**
     * Plan 5.6 for an event conflict: re-read the record's frontier, refuse a stale choice, and
     * build the `resolve` event naming exactly the two reviewed heads - the captured local head
     * (or, for a conflict captured before this record had any event, the baseline boundary that
     * now holds that same state) and the incoming head. Pure apart from reads: the event is only
     * wire-validated here and persisted after the shared snapshot guard has also passed.
     */
    private suspend fun buildResolveEventLocked(
        conflict: SyncConflict, keepLocal: Boolean, at: Long, deviceId: String,
    ): WireEvent {
        fun stale(): Nothing = throw UserError(
            "This record changed after the conflict was created. Review a fresh conflict before deciding.")
        val user = conflict.userId
        val repo = conflict.repoId
        val type = conflict.recordType
        val id = conflict.recordId
        val dao = db.syncEventDao()
        val parts = conflict.conflictKey.removePrefix("event:").split(":")
        if (parts.size != 2 || parts.any { it.isEmpty() }) stale()
        val capturedLocal = parts[0]
        val incomingHead = parts[1]
        val seal = dao.alignment(user, repo, type, id)
        if (seal == null || seal.logicalId == null || seal.eventId == null) stale()
        if (seal.reason != null) throw UserError(
            "The recorded history of this record does not match its workspace state. " +
                "Repair is required before it can change again; no other records were modified.")
        val logical = seal.logicalId ?: stale()
        // The captured local head must still be the shown head of an intact frontier (I16 guard
        // extended to heads, plan 5.6); a conflict captured before any local event exists is
        // decided against the baseline boundary that now holds that same captured state.
        val localHead = if (capturedLocal == "unsealed") seal.eventId ?: stale() else capturedLocal
        if (capturedLocal != "unsealed" && (seal.eventId != capturedLocal ||
                dao.heads(user, repo, type, logical).none { it.eventId == capturedLocal })) stale()
        val localEvent = loadWireEvent(localHead) ?: stale()
        val incomingEvent = loadWireEvent(incomingHead) ?: stale()
        val source = WireSource(user, repo, type, id)
        if (localEvent.source != source || incomingEvent.source != source ||
            localEvent.logicalId != logical || incomingEvent.logicalId != logical) stale()
        val chosenJson = when {
            keepLocal -> conflict.localPayloadJson ?: stale()
            else -> conflict.remotePayloadJson
                ?: throw UserError("This conflict has no imported version to accept.")
        }
        val payload = payloadJsonOf(type, chosenJson)
        val event = WireEvent(
            eventId = uuid(), source = source, logicalId = logical, operation = "resolve",
            parents = listOf(localHead, incomingHead),
            deleted = if (keepLocal) conflict.localDeleted else conflict.remoteDeleted,
            payload = payload, payloadHash = SyncPackageV3Codec.payloadHash(payload),
            originDeviceId = deviceId, createdAt = at, ancestryUnknown = false)
        // The choice must be a reviewable, wire-valid event before anything is written: both
        // reviewed heads travel as explicit boundaries for validation only (they are stored).
        SyncPackageV3Codec.validate(SyncPackageV3(
            SYNC_FORMAT, SYNC_EVENT_SCHEMA_VERSION, "resolve-validation", deviceId,
            user, at, listOf(WireRepoRef(repo, "", "", "")), listOf(event),
            listOf(WireExternalEvent(localEvent.eventId, localEvent.source, localEvent.logicalId),
                WireExternalEvent(incomingEvent.eventId, incomingEvent.source, incomingEvent.logicalId)),
            emptyList(), emptyList()))
        return event
    }

    /** Store the validated resolve event and both parent edges (I4: nothing is ever rewritten). */
    private suspend fun persistResolveEventLocked(event: WireEvent) {
        val dao = db.syncEventDao()
        val stored = StoredWireEventCodec.store(event, legacyOrigin = false)
        dao.insertEvent(stored.row)
        stored.parents.forEach { dao.insertEventParent(it) }
    }

    /**
     * Both reviewed heads leave the frontier because the resolve event names them; it becomes
     * the only head and the shown event (plan 5.6). Existing events and edges are never touched.
     */
    private suspend fun swapFrontierOntoResolveLocked(event: WireEvent) {
        val dao = db.syncEventDao()
        val user = event.source.userId
        val repo = event.source.repoId
        val type = event.source.recordType
        for (old in dao.heads(user, repo, type, event.logicalId)) {
            dao.deleteHead(user, repo, type, event.logicalId, old.eventId)
        }
        dao.insertEventHead(SyncEventHeadRow(user, repo, type, event.logicalId, event.eventId))
        dao.upsertAlignment(SyncRecordAlignmentRow(user, repo, type, event.source.sourceId,
            event.logicalId, event.eventId, encodeExpectedHeads(setOf(event.eventId)), null))
    }

    /**
     * D4-3 (plan section 5.3, E10): wire-validate the `resolve` event that joins a fork
     * whose heads already carry identical state. The captured frontier must still hold,
     * every joined parent must still carry the shared canonical payload and deleted flag,
     * and the event passes the same single-event package validation as an explicit
     * resolution before anything is written. Pure apart from reads.
     */
    private suspend fun buildJoinEventLocked(join: PlannedJoin, at: Long, deviceId: String): WireEvent {
        fun stale(): Nothing = throw UserError(
            "This record changed while the package was being imported. No data was changed.")
        val user = join.gitHubUserId
        val repo = join.repoId
        val type = join.recordType
        val id = join.recordId
        val dao = db.syncEventDao()
        val seal = dao.alignment(user, repo, type, id)
        if (seal == null || seal.logicalId == null || seal.eventId == null) stale()
        if (seal.reason != null) throw UserError(
            "The recorded history of this record does not match its workspace state. " +
                "Repair is required before it can change again; no other records were modified.")
        if (seal.logicalId != join.logicalId) stale()
        val current = dao.heads(user, repo, type, join.logicalId).map { it.eventId }.toSet()
        if (current != join.localHeads.toSet()) stale()
        val parentIds = join.localHeads + join.incomingHeads
        if (parentIds.size < 2 || parentIds.toSet().size != parentIds.size) stale()
        val source = WireSource(user, repo, type, id)
        val payload = join.payload
        val sharedCanonical = SyncPackageV3Codec.canonicalPayload(payload)
        val parentEvents = parentIds.map { parentId ->
            val parent = loadWireEvent(parentId) ?: stale()
            if (parent.source != source || parent.logicalId != join.logicalId) stale()
            // Recheck D4-3 at write time: both states must still be byte-identical.
            if (parent.deleted != join.deleted) stale()
            val canonical = runCatching { SyncPackageV3Codec.canonicalPayload(parent.payload) }.getOrNull()
            if (canonical == null || canonical != sharedCanonical) stale()
            parent
        }
        val event = WireEvent(
            eventId = uuid(), source = source, logicalId = join.logicalId, operation = "resolve",
            parents = parentIds, deleted = join.deleted, payload = payload,
            payloadHash = SyncPackageV3Codec.payloadHash(payload),
            originDeviceId = deviceId, createdAt = at, ancestryUnknown = false)
        // The join must be a reviewable, wire-valid event before anything is written: every
        // joined head travels as an explicit boundary for validation only (they are stored).
        SyncPackageV3Codec.validate(SyncPackageV3(
            SYNC_FORMAT, SYNC_EVENT_SCHEMA_VERSION, "join-validation", deviceId,
            user, at, listOf(WireRepoRef(repo, "", "", "")), listOf(event),
            parentEvents.map { WireExternalEvent(it.eventId, it.source, it.logicalId) },
            emptyList(), emptyList()))
        return event
    }

    /**
     * Apply the plan's D4-3 joins inside the import transaction: one validated `resolve`
     * event per fork, stored through the existing event path, then the frontier and seal
     * move onto it. The workspace row and tombstone are untouched because the joined
     * states already matched; a failure anywhere rolls the whole import back (I13).
     */
    private suspend fun applyJoinsLocked(plan: MergePlan, at: Long) {
        if (plan.joins.isEmpty()) return
        val deviceId = recorder.deviceId()
        for (join in plan.joins) {
            val event = buildJoinEventLocked(join, at, deviceId)
            persistResolveEventLocked(event)
            swapFrontierOntoResolveLocked(event)
        }
    }

    /** Bind new import IDs to canonical package content. This digest is not authentication. */
    private suspend fun validateExistingImportLocked(pkg: SyncPackage, targetUserId: Long): SyncImport? {
        val previous = syncDao.importById(pkg.packageId) ?: return null
        if (previous.gitHubUserId != targetUserId)
            throw SyncRejectException("This package identifier belongs to a different account.")
        val storedDigest = previous.summary.split(';').firstOrNull { it.startsWith("digest=") }?.removePrefix("digest=")
        if (storedDigest != null && storedDigest != syncContentHash(SyncPackageCodec.encode(pkg)))
            throw SyncRejectException("This package identifier was already used for different contents.")
        // Historical imports have no digest; keep their existing duplicate behavior rather than
        // inventing a digest or replaying an unknown previously applied package.
        return previous
    }

    /** Workspace IDs and derived-link source IDs are globally keyed, not account-keyed. */
    private suspend fun validateGlobalOwnershipLocked(pkg: SyncPackage) {
        val types = mutableMapOf<String, String>()
        for (envelope in pkg.records + pkg.tombstones) {
            val id = envelope.recordId
            val type = envelope.recordType
            val priorType = types.putIfAbsent(id, type)
            if (priorType != null && priorType != type)
                throw SyncRejectException("This package reuses a record identifier across different record types.")
            fun check(existingType: String, user: Long, repo: Long) {
                if (existingType != type || user != envelope.gitHubUserId || repo != envelope.gitHubRepositoryId)
                    throw SyncRejectException("A record identifier belongs to a different workspace or record type.")
            }
            syncDao.categoryById(id)?.let { check(SYNC_CATEGORY, it.userId, it.repoId) }
            dao.feature(id)?.let { check(SYNC_FEATURE, it.userId, it.repoId) }
            dao.bug(id)?.let { check(SYNC_BUG, it.userId, it.repoId) }
            for (existingType in syncRecordTypes) {
                syncDao.meta(existingType, id)?.let { check(existingType, it.userId, it.repoId) }
                syncDao.tombstone(existingType, id)?.let { check(existingType, it.userId, it.repoId) }
            }
        }
    }

    private suspend fun repairMetasLocked(userId: Long, at: Long) {
        val deviceId = recorder.deviceId()
        suspend fun repair(type: String, id: String, repoId: Long, json: String, modifiedAt: Long) {
            val hash = syncContentHash(json)
            val meta = syncDao.meta(type, id)
            when {
                meta == null -> syncDao.saveMeta(SyncRecordMeta(type, id, userId, repoId, 1, 0, null,
                    hash, modifiedAt, deviceId))
                meta.contentHash != hash || meta.userId != userId || meta.repoId != repoId ->
                    syncDao.saveMeta(meta.copy(userId = userId, repoId = repoId,
                        revision = meta.revision + 1, contentHash = hash, modifiedAt = modifiedAt,
                        originDeviceId = deviceId,
                        previousHash = meta.contentHash, previousRevision = meta.revision,
                        ancestorHashesJson = encodeAncestorHashes(retainAncestorHashes(hash,
                            listOf(meta.contentHash), decodeAncestorHashes(meta.ancestorHashesJson),
                            listOfNotNull(meta.previousHash, meta.baseHash)))))
            }
        }
        dao.categories(userId).first().forEach { repair(SYNC_CATEGORY, it.id, it.repoId, canonicalPayloadJson(SYNC_CATEGORY, it), it.createdAt) }
        dao.features(userId).first().forEach { repair(SYNC_FEATURE, it.id, it.repoId, canonicalPayloadJson(SYNC_FEATURE, it), it.updatedAt.takeIf { v -> v > 0 } ?: it.createdAt) }
        dao.bugs(userId).first().forEach { repair(SYNC_BUG, it.id, it.repoId, canonicalPayloadJson(SYNC_BUG, it), it.updatedAt.takeIf { v -> v > 0 } ?: it.createdAt) }
    }

    private suspend fun loadLocalStateLocked(userId: Long): LocalSyncState {
        val metas = syncDao.metas(userId).associateBy { it.recordType to it.recordId }
        fun state(type: String, id: String, repoId: Long, json: String): LocalRecordState {
            val meta = metas[type to id]
            val hash = syncContentHash(json)
            // Mirror repairMetasLocked in memory only: a missing meta starts at revision 1, and a
            // meta whose recorded hash no longer matches the live row counts as one new local
            // revision on top of the recorded predecessor. Preview relies on this without writing.
            if (meta == null) {
                return LocalRecordState(type, id, userId, repoId, json, hash,
                    revision = 1, baseRevision = 0, baseHash = null,
                    modifiedAt = 0, originDeviceId = "")
            }
            val stale = meta.contentHash != hash || meta.userId != userId || meta.repoId != repoId
            return LocalRecordState(type, id, userId, repoId, json, hash,
                revision = if (stale) meta.revision + 1 else meta.revision,
                baseRevision = meta.baseRevision, baseHash = meta.baseHash,
                modifiedAt = meta.modifiedAt, originDeviceId = meta.originDeviceId,
                previousHash = if (stale) meta.contentHash else meta.previousHash,
                previousRevision = if (stale) meta.revision else meta.previousRevision,
                ancestorHashes = retainAncestorHashes(hash,
                    if (stale) listOf(meta.contentHash) else emptyList(),
                    decodeAncestorHashes(meta.ancestorHashesJson),
                    listOfNotNull(meta.previousHash, meta.baseHash)))
        }
        val records = mutableMapOf<Pair<String, String>, LocalRecordState>()
        dao.categories(userId).first().forEach { records[SYNC_CATEGORY to it.id] = state(SYNC_CATEGORY, it.id, it.repoId, canonicalPayloadJson(SYNC_CATEGORY, it)) }
        dao.features(userId).first().forEach { records[SYNC_FEATURE to it.id] = state(SYNC_FEATURE, it.id, it.repoId, canonicalPayloadJson(SYNC_FEATURE, it)) }
        dao.bugs(userId).first().forEach { records[SYNC_BUG to it.id] = state(SYNC_BUG, it.id, it.repoId, canonicalPayloadJson(SYNC_BUG, it)) }
        val tombstones = syncDao.tombstones(userId).associate { tomb ->
            (tomb.recordType to tomb.recordId) to LocalTombstoneState(tomb.recordType, tomb.recordId,
                userId, tomb.repoId, tomb.payloadJson, syncContentHash(tomb.payloadJson), tomb.revision,
                tomb.baseRevision, tomb.baseHash, tomb.modifiedAt, tomb.originDeviceId,
                previousHash = tomb.previousHash,
                ancestorHashes = retainAncestorHashes(syncContentHash(tomb.payloadJson),
                    decodeAncestorHashes(tomb.ancestorHashesJson), listOfNotNull(tomb.previousHash, tomb.baseHash)))
        }
        return LocalSyncState(userId, records, tombstones,
            syncDao.conflictList(userId).map { it.conflictKey }.toSet(),
            syncDao.imports(userId).map { it.packageId }.toSet())
    }

    /** §5.2 scope: every event belongs to the target account and a repository the package declares. */
    private fun validateEventGraphScope(pkg: SyncPackage, targetUserId: Long) {
        val graph = pkg.eventGraph ?: return
        val repoIds = pkg.repositories.map { it.repoId }.toSet()
        fun check(userId: Long, repoId: Long) {
            if (userId != targetUserId) throw SyncRejectException(
                "This package's event history belongs to a different GitHub account and cannot be imported into this workspace.")
            if (repoId !in repoIds) throw SyncRejectException(
                "This package's event history references a repository it does not declare.")
        }
        for (event in graph.events) check(event.source.userId, event.source.repoId)
        for (external in graph.externalParents) check(external.source.userId, external.source.repoId)
    }

    /** Incoming heads grouped by source; a graph whose records and events disagree is rejected. */
    private fun incomingHeadsBySource(graph: SyncPackageV3): Map<WireSource, List<WireHead>> {
        val eventsById = graph.events.associateBy { it.eventId }
        val heads = mutableMapOf<WireSource, MutableList<WireHead>>()
        for (head in graph.heads) {
            val event = eventsById[head.eventId] ?: throw SyncRejectException(
                "This package's records and event history disagree; it cannot be imported safely.")
            heads.getOrPut(event.source) { mutableListOf() } += head
        }
        return heads
    }

    /**
     * Read-only event-path planning inputs (plan section 5.2): local row state, one frontier
     * per package source, and a [GraphView] preloaded over the union of stored events, the
     * package's events and its external boundaries. Writing nothing — preview calls this too.
     * The preload keeps the pure planner's [GraphView] non-suspend (the graph unit tests,
     * GR1–GR9, call [SyncEventGraph.compare] from plain test functions) and bounds every
     * visited node by the review traversal budget (I15).
     */
    private suspend fun loadEventViewLocked(pkg: SyncPackage, targetUserId: Long): LocalEventView {
        val state = loadLocalStateLocked(targetUserId)
        val graph = pkg.eventGraph ?: throw SyncRejectException(
            "This package carries no event history to plan against.")
        val dao = db.syncEventDao()
        val frontiers = mutableMapOf<Pair<String, String>, LocalEventFrontier>()
        val seedIds = mutableSetOf<String>()
        for (envelope in pkg.records + pkg.tombstones) {
            val seal = dao.alignment(envelope.gitHubUserId, envelope.gitHubRepositoryId,
                envelope.recordType, envelope.recordId)
            val logical = seal?.logicalId
            if (seal == null || logical == null) continue
            val heads = dao.heads(envelope.gitHubUserId, envelope.gitHubRepositoryId,
                envelope.recordType, logical).map { it.eventId }.toSet()
            // D4-3: the planner compares every head's stored payload and deleted flag, so
            // each local head's state travels with the frontier (a head that cannot be
            // decoded has unknown state and never joins).
            val baselineHeads = heads.filterTo(mutableSetOf()) { dao.baselineCheckpoint(it) != null }
            val headStates = heads.mapNotNull { id ->
                val wire = loadWireEvent(id) ?: return@mapNotNull null
                val canonical = runCatching {
                    SyncPackageV3Codec.canonicalPayload(wire.payload)
                }.getOrNull()
                id to EventHeadState(canonical, wire.deleted)
            }.toMap()
            frontiers[envelope.recordType to envelope.recordId] =
                LocalEventFrontier(logical, seal.eventId, heads, headStates, baselineHeads)
            seedIds += heads
        }
        val externalIds = graph.externalParents.mapTo(mutableSetOf()) { it.eventId }
        val nodes = HashMap<String, GraphNode>()
        val queue = ArrayDeque<String>()
        for (event in graph.events) {
            nodes[event.eventId] = GraphNode.Event(event.parents)
            queue.addLast(event.eventId)
        }
        for (id in seedIds) if (id !in nodes) queue.addLast(id)
        val budget = Budget(SYNC_V3_MAX_REVIEW_TRAVERSAL.toLong())
        val done = HashSet<String>()
        while (queue.isNotEmpty()) {
            val id = queue.removeLast()
            if (!done.add(id)) continue
            budget.spend()
            val node = nodes.getOrPut(id) {
                val row = dao.event(id)
                when {
                    row != null -> GraphNode.Event(dao.parents(id).map { it.parentEventId })
                    id in externalIds -> GraphNode.Boundary
                    else -> GraphNode.Missing
                }
            }
            if (node is GraphNode.Event) {
                for (parent in node.parents) {
                    if (parent !in done && parent !in nodes) queue.addLast(parent)
                }
            }
        }
        return LocalEventView(state, frontiers) { id -> nodes[id] ?: GraphNode.Missing }
    }

    /**
     * The incoming event each applied key is replaced with (plan section 5.2 step 5): the
     * shown head matching the envelope, picked by the same rule the frontier move uses so
     * verification can never disagree with what the move wrote.
     */
    private fun eventImportProofs(
        pkg: SyncPackage, plan: MergePlan, targetUserId: Long,
    ): Map<RecordKey, ImportedEventState> {
        val graph = pkg.eventGraph ?: return emptyMap()
        val eventsById = graph.events.associateBy { it.eventId }
        val headsBySource = incomingHeadsBySource(graph)
        val proofs = mutableMapOf<RecordKey, ImportedEventState>()
        fun add(envelope: SyncEnvelope) {
            val shown = envelopeMatchingHead(eventsById, headsBySource, envelope)
                ?: throw SyncRejectException(
                    "This package's records and event history disagree; it cannot be imported safely.")
            val payload = envelope.payload ?: throw SyncRejectException(
                "This package's records and event history disagree; it cannot be imported safely.")
            proofs[RecordKey(targetUserId, envelope.gitHubRepositoryId, envelope.recordType, envelope.recordId)] =
                ImportedEventState(shown.eventId, payload, envelope.deleted)
        }
        plan.additions.forEach { add(it.envelope) }
        plan.updates.forEach { add(it.envelope) }
        plan.deletions.forEach { add(it.envelope) }
        plan.tombstoneStores.forEach { add(it.envelope) }
        return proofs
    }

    /**
     * Move each applied source's local frontier onto the incoming heads (plan section 5.2,
     * step 5): deterministic identity claims for sources this device has never seen, then
     * the head swap and the seal move. Every write is existence-checked, and a logical
     * identity that disagrees with this device's claims fails closed instead of rewriting
     * anything (D4-6: existing events, edges and heads are never touched).
     */
    private suspend fun moveFrontiersLocked(pkg: SyncPackage, plan: MergePlan, targetUserId: Long) {
        val graph = pkg.eventGraph ?: throw SyncRejectException(
            "This package's records and event history disagree; it cannot be imported safely.")
        val dao = db.syncEventDao()
        val eventsById = graph.events.associateBy { it.eventId }
        val headsBySource = incomingHeadsBySource(graph)
        val appliedEnvelopes = (plan.additions + plan.updates).map { it.envelope } +
            plan.deletions.map { it.envelope } + plan.tombstoneStores.map { it.envelope }
        for (envelope in appliedEnvelopes) {
            val source = WireSource(envelope.gitHubUserId, envelope.gitHubRepositoryId,
                envelope.recordType, envelope.recordId)
            val heads = headsBySource[source] ?: throw SyncRejectException(
                "This package's records and event history disagree; it cannot be imported safely.")
            val shown = envelopeMatchingHead(eventsById, headsBySource, envelope)
                ?: throw SyncRejectException(
                    "This package's records and event history disagree; it cannot be imported safely.")
            val logical = heads.map { it.logicalId }.distinct().singleOrNull()
                ?: throw SyncRejectException(
                    "This package's records and event history disagree; it cannot be imported safely.")
            val user = envelope.gitHubUserId
            val repo = envelope.gitHubRepositoryId
            val type = envelope.recordType
            val sourceId = envelope.recordId
            val existing = dao.alignment(user, repo, type, sourceId)
            if (existing == null) {
                val projection = dao.projectionForLocal(user, repo, type, sourceId)
                when {
                    projection != null && projection.logicalId != logical -> throw SyncRejectException(
                        "This package's recorded history does not match this device's identities; no data was changed.")
                    projection == null && dao.sources(user, repo, type, sourceId).isEmpty() -> {
                        // E7: first history for this source here — claim the deterministic
                        // D4-2 identity before the heads and seal that reference it.
                        dao.insertLogicalIdentity(SyncLogicalIdentityRow(user, repo, type, logical, now()))
                        dao.insertSourceIdentity(SyncSourceIdentityRow(user, repo, type, sourceId, logical))
                        dao.insertProjection(SyncProjectionRow(user, repo, type, logical, sourceId))
                    }
                    projection == null -> throw SyncRejectException(
                        "This package's recorded history does not match this device's identities; no data was changed.")
                }
            } else if (existing.logicalId != null && existing.logicalId != logical) {
                throw SyncRejectException(
                    "This package's recorded history does not match this device's identities; no data was changed.")
            }
            for (old in dao.heads(user, repo, type, logical)) {
                dao.deleteHead(user, repo, type, logical, old.eventId)
            }
            for (head in heads) dao.insertEventHead(SyncEventHeadRow(user, repo, type, logical, head.eventId))
            dao.upsertAlignment(SyncRecordAlignmentRow(user, repo, type, sourceId, logical,
                shown.eventId, encodeExpectedHeads(heads.map { it.eventId }.toSet()), null))
        }
    }

    private fun lineageFromEnvelope(envelope: SyncEnvelope): List<String> = retainAncestorHashes(
        envelope.contentHash, envelope.ancestorHashes,
        listOfNotNull(envelope.previousHash, envelope.baseHash))

    /**
     * Canonical records this plan may change: additions, updates, deletions, tombstone
     * stores, conflicts, skips, and ordinary local children of deleted records (the old
     * guard's dependent scan, reused verbatim). Map value is the sealed non-baseline event
     * ID for that record, or null when it has no seal or only an untouched baseline.
     */
    private suspend fun fillPreviewTokensLocked(plan: MergePlan, userId: Long): MergePlan {
        val affected = linkedSetOf<Triple<Long, String, String>>()
        fun add(repo: Long, type: String, id: String) { affected += Triple(repo, type, id) }
        (plan.additions + plan.updates).forEach { add(it.envelope.gitHubRepositoryId, it.envelope.recordType, it.canonicalId) }
        (plan.deletions + plan.tombstoneStores).forEach { add(it.envelope.gitHubRepositoryId, it.envelope.recordType, it.canonicalId) }
        plan.conflicts.forEach { add(it.repoId, it.recordType, it.recordId) }
        plan.joins.forEach { join -> add(join.repoId, join.recordType, join.recordId) }
        plan.skipped.forEach { skip -> skip.envelope?.let { add(it.gitHubRepositoryId, skip.recordType, skip.recordId) } }
        for (deletion in plan.deletions) {
            val repo = deletion.envelope.gitHubRepositoryId
            when (deletion.envelope.recordType) {
                SYNC_FEATURE -> {
                    syncDao.featuresLinkingTo(deletion.canonicalId).filter { it.userId == userId && it.repoId == repo }
                        .forEach { add(repo, SYNC_FEATURE, it.id) }
                    syncDao.bugsLinkingTo(deletion.canonicalId).filter { it.userId == userId && it.repoId == repo }
                        .forEach { add(repo, SYNC_BUG, it.id) }
                }
                SYNC_CATEGORY -> syncDao.featuresInCategory(deletion.canonicalId).filter { it.userId == userId && it.repoId == repo }
                    .forEach { add(repo, SYNC_FEATURE, it.id) }
            }
        }
        val tokens = affected.associate { (repo, type, id) ->
            "$repo:$type:$id" to sealedEventTokenLocked(userId, repo, type, id)
        }
        // Frontier heads that travel with each token (plan section 5.2): a key without a
        // token records an empty set, so a baseline taken between preview and confirmation
        // never invalidates the plan, while any other change of the head set does.
        val frontiers = mutableMapOf<String, List<String>>()
        for ((repo, type, id) in affected) {
            val key = "$repo:$type:$id"
            val seal = db.syncEventDao().alignment(userId, repo, type, id)
            frontiers[key] = if (seal?.logicalId == null || tokens[key] == null) emptyList()
            else db.syncEventDao().heads(userId, repo, type, seal.logicalId)
                .map { it.eventId }.sorted()
        }
        val note = if (tokens.values.any { it != null })
            listOf("Changed records start new history. Earlier history is kept on this device.")
        else emptyList()
        return plan.copy(previewToken = tokens, previewFrontier = frontiers, warnings = plan.warnings + note)
    }

    /**
     * The sealed event ID of [id], or null when the record has no seal or only an untouched
     * live/deleted baseline. A baseline taken between preview and confirmation must not
     * invalidate the preview; any other seal movement must.
     */
    private suspend fun sealedEventTokenLocked(userId: Long, repo: Long, type: String, id: String): String? {
        val seal = db.syncEventDao().alignment(userId, repo, type, id) ?: return null
        val eventId = seal.eventId ?: return null
        return if (db.syncEventDao().baselineCheckpoint(eventId) != null) null else eventId
    }

    /** Canonical rows [applyPlanLocked] writes for [plan], with the foreign source ID when remapped. */
    private fun appliedKeysOf(plan: MergePlan, userId: Long): Map<RecordKey, String?> {
        val applied = mutableMapOf<RecordKey, String?>()
        fun add(envelope: SyncEnvelope, canonicalId: String) {
            applied[RecordKey(userId, envelope.gitHubRepositoryId, envelope.recordType, canonicalId)] =
                envelope.recordId.takeIf { it != canonicalId }
        }
        plan.additions.forEach { add(it.envelope, it.canonicalId) }
        plan.updates.forEach { add(it.envelope, it.canonicalId) }
        plan.deletions.forEach { add(it.envelope, it.canonicalId) }
        plan.tombstoneStores.forEach { add(it.envelope, it.canonicalId) }
        return applied
    }

    private suspend fun applyPlanLocked(pkg: SyncPackage, plan: MergePlan, targetUserId: Long, at: Long): ImportSummary {
        if (plan.duplicatePackage || syncDao.importById(pkg.packageId) != null) {
            return ImportSummary(pkg.packageId, duplicatePackage = true)
        }
        for (ref in pkg.repositories) {
            val existing = dao.repo(targetUserId, ref.repoId)
            if (existing == null) {
                dao.saveRepos(listOf(Repo(targetUserId, ref.repoId, ref.owner, ref.name, null, "unknown",
                    null, ref.url, 0, 0, 0, available = false, watchIssues = false)))
            }
            // Imported names and URLs are untrusted hints. Existing GitHub-refreshed
            // metadata remains authoritative, including for publication destinations.
        }
        val planned = plan.additions + plan.updates
        // SQLite checks the live category unique index after each statement. Temporarily
        // free keys inside this transaction for renames, swaps and planned deletions.
        val incomingCategories = planned.filter { it.envelope.recordType == SYNC_CATEGORY }
            .map { decodeCategoryPayloadJson(it.payloadJson) }
        val incomingKeys = incomingCategories.map { Triple(it.userId, it.repoId, it.nameKey) }.toSet()
        val stagingIds = plan.updates.filter { it.envelope.recordType == SYNC_CATEGORY }.map { it.canonicalId }.toSet() +
            plan.deletions.filter { it.envelope.recordType == SYNC_CATEGORY }.map { it.canonicalId }
        for (id in stagingIds) {
            val category = syncDao.categoryById(id) ?: continue
            val renamed = incomingCategories.any { it.id == id && it.nameKey != category.nameKey }
            val replaced = Triple(category.userId, category.repoId, category.nameKey) in incomingKeys &&
                incomingCategories.any { it.id != id && it.userId == category.userId && it.repoId == category.repoId && it.nameKey == category.nameKey }
            if (renamed || replaced) dao.saveCategory(category.copy(nameKey = "sync-temporary:${uuid()}"))
        }
        // Bug deletions have no incoming FK dependents. Free a tracked issue's unique key
        // before inserting a distinct replacement, without losing its tombstone.
        val newBugIssues = planned.filter { it.envelope.recordType == SYNC_BUG }
            .map { decodeBugPayloadJson(it.payloadJson) }
        val earlyBugDeletions = plan.deletions.filter { deletion ->
            if (deletion.envelope.recordType != SYNC_BUG) false else {
                val old = decodeBugPayloadJson(deletion.payloadJson)
                old.issueId != null && newBugIssues.any { it.id != old.id && it.userId == old.userId &&
                    it.repoId == old.repoId && it.issueId == old.issueId }
            }
        }
        for (deletion in earlyBugDeletions) applyTombstoneLocked(deletion, at)
        val order = mapOf(SYNC_CATEGORY to 0, SYNC_FEATURE to 1, SYNC_BUG to 2)
        for (item in planned.sortedBy { order[it.envelope.recordType] ?: 9 }) {
            upsertPayloadLocked(item.envelope.recordType, item.payloadJson)
            syncDao.saveMeta(SyncRecordMeta(item.envelope.recordType, item.canonicalId,
                item.envelope.gitHubUserId, item.envelope.gitHubRepositoryId, item.envelope.revision,
                item.envelope.revision, item.contentHash, item.contentHash,
                item.envelope.modifiedAt, item.envelope.originDeviceId,
                previousHash = item.envelope.previousHash,
                previousRevision = item.envelope.previousRevision,
                ancestorHashesJson = encodeAncestorHashes(lineageFromEnvelope(item.envelope))))
            syncDao.deleteTombstone(item.envelope.recordType, item.canonicalId)
        }
        val tombstones = (plan.deletions.filterNot { it in earlyBugDeletions } + plan.tombstoneStores)
            .sortedBy { mapOf(SYNC_BUG to 0, SYNC_FEATURE to 1, SYNC_CATEGORY to 2)[it.envelope.recordType] ?: 9 }
        for (tomb in tombstones) applyTombstoneLocked(tomb, at)
        for (conflict in plan.conflicts) {
            syncDao.saveConflict(SyncConflict(
                id = uuid(), conflictKey = conflict.conflictKey, recordType = conflict.recordType,
                recordId = conflict.recordId, userId = targetUserId, repoId = conflict.repoId,
                localPayloadJson = conflict.localPayloadJson, localRevision = conflict.localRevision,
                localModifiedAt = conflict.localModifiedAt, localOriginDeviceId = conflict.localOriginDeviceId,
                localDeleted = conflict.localDeleted, remotePayloadJson = conflict.remotePayloadJson,
                remoteRevision = conflict.remoteRevision, remoteModifiedAt = conflict.remoteModifiedAt,
                remoteOriginDeviceId = conflict.remoteOriginDeviceId, remoteDeleted = conflict.remoteDeleted,
                status = SyncConflict.OPEN, resolution = null, createdAt = at, resolvedAt = null,
                remoteBaseRevision = conflict.remoteBaseRevision, remoteBaseHash = conflict.remoteBaseHash,
                remotePreviousHash = conflict.remotePreviousHash,
                remotePreviousRevision = conflict.remotePreviousRevision,
                remoteAncestorHashesJson = encodeAncestorHashes(conflict.remoteAncestorHashes)))
        }
        for (skip in plan.skipped.filter { it.reason == "identical" }) {
            val envelope = skip.envelope ?: continue
            val meta = syncDao.meta(skip.recordType, skip.recordId) ?: continue
            if (envelope.revision > meta.baseRevision && skip.contentHash != null) {
                syncDao.saveMeta(meta.copy(revision = maxOf(meta.revision, envelope.revision),
                    baseRevision = envelope.revision, baseHash = skip.contentHash))
            }
        }
        val summary = ImportSummary(pkg.packageId, plan.additions.size, plan.updates.size,
            plan.deletionCount, plan.conflicts.size, plan.skipped.size, plan.problems.size,
            joins = plan.joins.size)
        syncDao.saveImport(SyncImport(pkg.packageId, pkg.sourceDeviceId, targetUserId, pkg.schemaVersion, at,
            "additions=${summary.additions};updates=${summary.updates};deletions=${summary.deletions};" +
                "conflicts=${summary.conflictsCreated};skipped=${summary.skipped};problems=${summary.problems};" +
                "digest=${syncContentHash(SyncPackageCodec.encode(pkg))}"))
        val state = syncDao.state() ?: SyncStateRow()
        syncDao.saveState(state.copy(lastImportAt = at, lastImportPackageId = pkg.packageId,
            lastRejectedAt = 0, lastRejection = null))
        return summary
    }

    private suspend fun applyTombstoneLocked(planned: PlannedTombstone, at: Long) {
        val type = planned.envelope.recordType
        val id = planned.canonicalId
        val userId = planned.envelope.gitHubUserId
        val repoId = planned.envelope.gitHubRepositoryId
        if (type == SYNC_CATEGORY && syncDao.featuresInCategory(id).isNotEmpty()) {
            // A divergence between planning and apply must roll back, not silently mark success.
            throw UserError("The category still has dependent features; review the import again.")
        }
        deleteRecordLocked(type, id, userId, repoId, at, moveCategoryDependents = false)
        val existing = syncDao.tombstone(type, id)
        if (existing == null || planned.envelope.revision > existing.revision) {
            syncDao.saveTombstone(SyncTombstone(type, id, userId, repoId, planned.envelope.revision,
                planned.envelope.baseRevision, planned.envelope.baseHash, planned.envelope.modifiedAt,
                planned.envelope.originDeviceId, planned.payloadJson,
                previousHash = planned.envelope.previousHash,
                previousRevision = planned.envelope.previousRevision,
                ancestorHashesJson = encodeAncestorHashes(lineageFromEnvelope(planned.envelope))))
        }
        syncDao.deleteMeta(type, id)
    }

    private suspend fun deleteRecordLocked(type: String, id: String, userId: Long, repoId: Long, at: Long, moveCategoryDependents: Boolean) {
        when (type) {
            SYNC_BUG -> {
                dao.clearLinks(id)
                syncDao.deleteBugById(id)
            }
            SYNC_FEATURE -> {
                val linkingFeatures = syncDao.featuresLinkingTo(id).filter { it.id != id }
                val linkingBugs = syncDao.bugsLinkingTo(id)
                dao.clearLinks(id)
                dao.clearTargetLinks(userId, repoId, id)
                dao.unlinkFeature(userId, repoId, id)
                dao.unlinkBug(userId, repoId, id)
                dao.feature(id)?.let { dao.deleteFeatures(listOf(it)) }
                linkingFeatures.forEach { changed -> dao.feature(changed.id)?.let { recorder.touchFeature(it) } }
                linkingBugs.forEach { changed -> dao.bug(changed.id)?.let { recorder.touchBug(it) } }
            }
            else -> {
                if (moveCategoryDependents) moveDependentsToUncategorized(id, userId, repoId, at)
                val category = syncDao.categoryById(id)
                if (category != null) dao.deleteCategory(category) else syncDao.deleteCategoryById(id)
            }
        }
    }

    private suspend fun moveDependentsToUncategorized(sourceId: String, userId: Long, repoId: Long, at: Long) {
        val source = syncDao.categoryById(sourceId) ?: return
        var target = dao.category(userId, repoId, "${source.type}:${categoryKey("Uncategorized")}")
        if (target == null || target.id == sourceId) {
            target = dao.categories(userId).first().firstOrNull { it.repoId == repoId && it.type == source.type && it.id != sourceId }
        }
        if (target == null) {
            val created = Category(userId = userId, repoId = repoId, name = "Uncategorized",
                nameKey = "${source.type}:${categoryKey("Uncategorized")}", type = source.type)
            dao.saveCategory(created)
            recorder.touchCategory(created, at)
            target = created
        }
        val dependents = syncDao.featuresInCategory(sourceId)
        dao.moveCategory(userId, repoId, sourceId, target.id, at)
        dependents.forEach { changed -> dao.feature(changed.id)?.let { recorder.touchFeature(it) } }
    }

    /** Recheck conflict choices against the current graph inside the resolution transaction. */
    private suspend fun validateResolvedPayloadLocked(type: String, json: String, user: Long, repo: Long, id: String) {
        fun ownerMatches(actualUser: Long, actualRepo: Long) = actualUser == user && actualRepo == repo
        suspend fun checkFeature(target: String?) {
            if (target == null || (type == SYNC_FEATURE && target == id)) return
            val feature = dao.feature(target)
            if (feature == null || !ownerMatches(feature.userId, feature.repoId))
                throw UserError("A linked feature is no longer available in this repository.")
        }
        when (type) {
            SYNC_CATEGORY -> {
                val category = decodeCategoryPayloadJson(json)
                if (category.id != id || !ownerMatches(category.userId, category.repoId))
                    throw UserError("This category belongs to a different workspace.")
                val existing = dao.category(user, repo, category.nameKey)
                if (existing != null && existing.id != id) throw UserError("That category name is already in use.")
            }
            SYNC_FEATURE -> {
                val feature = decodeFeaturePayloadJson(json)
                if (feature.id != id || !ownerMatches(feature.userId, feature.repoId))
                    throw UserError("This feature belongs to a different workspace.")
                val category = dao.ownedCategory(feature.categoryId, user, repo)
                if (category == null || category.type != feature.type)
                    throw UserError("The feature's category is no longer available in this repository.")
                checkFeature(feature.linkedSimpleId)
            }
            SYNC_BUG -> {
                val bug = decodeBugPayloadJson(json)
                if (bug.id != id || !ownerMatches(bug.userId, bug.repoId))
                    throw UserError("This bug belongs to a different workspace.")
                checkFeature(bug.linkedItemId)
                val existing = bug.issueId?.let { dao.findBug(user, repo, it) }
                if (existing != null && existing.id != id) throw UserError("This GitHub issue is already tracked by another bug.")
            }
        }
    }

    private suspend fun upsertPayloadLocked(type: String, payloadJson: String) {
        when (type) {
            SYNC_CATEGORY -> dao.saveCategory(decodeCategoryPayloadJson(payloadJson).toCategory())
            SYNC_FEATURE -> {
                val feature = decodeFeaturePayloadJson(payloadJson).toFeature()
                dao.saveFeatures(listOf(feature))
                dao.clearLinks(feature.id)
                val targets = listOfNotNull(
                    feature.githubUrl.takeIf(String::isNotBlank)?.let { it to "GitHub issue or pull request" },
                    feature.linkedSimpleId?.let { it to "Simple feature" })
                if (targets.isNotEmpty()) dao.saveLinks(targets.map { (target, relationship) ->
                    Link(userId = feature.userId, repoId = feature.repoId, sourceId = feature.id,
                        target = target, relationship = relationship) })
            }
            else -> {
                val bug = decodeBugPayloadJson(payloadJson).toBug()
                dao.saveBug(bug)
                dao.clearLinks(bug.id)
                val targets = listOfNotNull(
                    bug.issueUrl?.let { it to "GitHub issue" },
                    bug.linkedItemId?.let { it to "Tracked item" })
                if (targets.isNotEmpty()) dao.saveLinks(targets.map { (target, relationship) ->
                    Link(userId = bug.userId, repoId = bug.repoId, sourceId = bug.id,
                        target = target, relationship = relationship) })
            }
        }
    }

    private suspend fun currentHashLocked(type: String, id: String): String? = when (type) {
        SYNC_CATEGORY -> syncDao.categoryById(id)?.let { syncContentHash(canonicalPayloadJson(type, it)) }
        SYNC_FEATURE -> dao.feature(id)?.let { syncContentHash(canonicalPayloadJson(type, it)) }
        else -> dao.bug(id)?.let { syncContentHash(canonicalPayloadJson(type, it)) }
    }
}

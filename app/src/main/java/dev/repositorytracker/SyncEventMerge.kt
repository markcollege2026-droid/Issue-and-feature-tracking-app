package dev.repositorytracker

/**
 * Event-path merge planning (plan sections 5.2, 5.3 and 5.8, P4): decisions come from
 * causal frontier comparison over the incoming event graph rather than content hashes.
 *
 * Pure planning: the caller supplies a read-only [LocalEventView] (local row state, one
 * frontier per package source, and a preloaded [GraphView] over the union of stored and
 * incoming events); nothing here touches the database. Only packages that pass
 * [eventPathUsable] reach this planner — entry points reject anything else before any
 * transaction, so the schema-2 planner is never routed for imports (Stage 4 targeted
 * corrections; section 5.1, I16).
 */

/** The stored state one event head represents, for D4-3 equal-state comparison. */
internal data class EventHeadState(
    /** The head's payload in canonical form, or null when it cannot be canonicalised. */
    val canonicalPayload: String?,
    val deleted: Boolean,
)

/** One source record's local event frontier as of planning time. */
internal data class LocalEventFrontier(
    val logicalId: String?,
    val shownEventId: String?,
    val heads: Set<String>,
    /**
     * The stored payload and deleted flag of every local head this view could decode
     * (plan D4-3): a head missing from the map has unknown state and never joins.
     */
    val headStates: Map<String, EventHeadState> = emptyMap(),
    /**
     * Local heads that are baseline anchors (checkpoint kind live/deleted) rather than
     * recorded changes. A baseline pins pre-existing content; it never produced a state,
     * so it is not a D4-3 fork participant: identical content keeps its identical-skip
     * (a plan taken before the baseline must stay confirmable after it).
     */
    val baselineHeads: Set<String> = emptySet(),
)

/** Read-only inputs for [SyncEventMerge.plan]. */
internal data class LocalEventView(
    val state: LocalSyncState,
    /** Frontier per local source key `(recordType to sourceId)`; absent = no local history. */
    val frontiers: Map<Pair<String, String>, LocalEventFrontier>,
    /** Preloaded union view of stored events, the package's events and its boundaries. */
    val graphView: GraphView,
)

internal object SyncEventMerge {

    fun plan(pkg: SyncPackage, view: LocalEventView): MergePlan {
        val graph = pkg.eventGraph
            ?: throw SyncRejectException("This package carries no event history to plan against.")
        if (pkg.gitHubUserId != view.state.gitHubUserId) {
            throw SyncRejectException(
                "This package belongs to a different GitHub account and cannot be imported into this workspace."
            )
        }
        val base = MergePlan(
            packageId = pkg.packageId, sourceDeviceId = pkg.sourceDeviceId,
            gitHubUserId = pkg.gitHubUserId, schemaVersion = pkg.schemaVersion,
            createdAt = pkg.createdAt, repositories = pkg.repositories
        )
        if (pkg.packageId in view.state.importedPackageIds) return base.copy(duplicatePackage = true)

        val local = view.state
        val eventsById = graph.events.associateBy { it.eventId }
        val headsBySource = LinkedHashMap<WireSource, MutableList<WireHead>>()
        for (head in graph.heads) {
            val event = eventsById[head.eventId] ?: throw SyncRejectException(
                "This package's records and event history disagree; it cannot be imported safely."
            )
            headsBySource.getOrPut(event.source) { mutableListOf() } += head
        }
        val envelopeBySource = LinkedHashMap<WireSource, SyncEnvelope>()
        for (envelope in pkg.records + pkg.tombstones) {
            val source = WireSource(envelope.gitHubUserId, envelope.gitHubRepositoryId,
                envelope.recordType, envelope.recordId)
            if (envelopeBySource.put(source, envelope) != null) throw SyncRejectException(
                "This sync package contains the same record twice."
            )
        }

        // The schema-2 planner's issue-ID identity rule, ported: a live bug whose GitHub
        // issue is already tracked locally under a different source ID is decided against
        // the local record (conflict or identical skip), never added under a foreign ID.
        val localBugsByIssue = mutableMapOf<String, LocalRecordState>()
        for (record in local.records.values) {
            if (record.recordType == SYNC_BUG) {
                runCatching { decodeBugPayloadJson(record.payloadJson) }.getOrNull()?.let { bug ->
                    bug.issueId?.let { localBugsByIssue["${bug.userId}:${bug.repoId}:$it"] = record }
                }
            }
        }
        val remap = mutableMapOf<Pair<String, String>, String>()
        fun canonicalId(envelope: SyncEnvelope): String {
            remap[envelope.recordType to envelope.recordId]?.let { return it }
            val payload = envelope.payload ?: return envelope.recordId
            // A tombstone must never identify a new live record merely by a reused key.
            if (envelope.deleted) {
                remap[envelope.recordType to envelope.recordId] = envelope.recordId
                return envelope.recordId
            }
            val canonical = when (envelope.recordType) {
                SYNC_BUG -> runCatching { decodeBugPayload(payload) }.getOrNull()?.let { bug ->
                    bug.issueId?.let { localBugsByIssue["${bug.userId}:${bug.repoId}:$it"] }
                        ?.takeUnless { existing -> pkg.tombstones.any { tomb ->
                            tomb.recordType == SYNC_BUG && tomb.recordId == existing.recordId
                        } }?.recordId
                }
                else -> null
            }
            val result = if (envelope.recordType to envelope.recordId in local.records ||
                envelope.recordType to envelope.recordId in local.tombstones
            ) envelope.recordId else canonical ?: envelope.recordId
            remap[envelope.recordType to envelope.recordId] = result
            return result
        }

        fun normalized(envelope: SyncEnvelope): PlannedRecord {
            val canonical = canonicalId(envelope)
            val payload = envelope.payload ?: throw SyncRejectException(
                "This package's records and event history disagree; it cannot be imported safely."
            )
            val json = when (envelope.recordType) {
                SYNC_CATEGORY -> categoryPayloadJson(decodeCategoryPayload(payload))
                SYNC_FEATURE -> featurePayloadJson(decodeFeaturePayload(payload))
                else -> bugPayloadJson(decodeBugPayload(payload).copy(id = canonical))
            }
            return PlannedRecord(envelope, canonical, json, syncContentHash(json))
        }

        /** The incoming head an envelope's state came from; [eventPathUsable] guarantees one. */
        fun incomingShownOf(envelope: SyncEnvelope): String =
            envelopeMatchingHead(eventsById, headsBySource, envelope)?.eventId
                ?: throw SyncRejectException(
                    "This package's records and event history disagree; it cannot be imported safely."
                )

        val additions = mutableListOf<PlannedRecord>()
        val updates = mutableListOf<PlannedRecord>()
        val deletions = mutableListOf<PlannedTombstone>()
        val tombstoneStores = mutableListOf<PlannedTombstone>()
        val conflicts = mutableListOf<PlannedConflict>()
        val joins = mutableListOf<PlannedJoin>()
        val skipped = mutableListOf<SkippedRecord>()
        val problems = mutableListOf<DependencyProblem>()
        val plannedConflictKeys = mutableSetOf<String>()

        /** §5.5: one conflict per record, keyed by the reviewed head pair. */
        fun addEventConflict(
            remotePayloadJson: String?, remote: SyncEnvelope, type: String, canonical: String,
            localPayloadJson: String?, localRevision: Long, localModifiedAt: Long,
            localOriginDeviceId: String, localDeleted: Boolean, localHead: String,
            incomingHead: String,
        ) {
            val key = "event:$localHead:$incomingHead"
            if (key in local.existingConflictKeys || !plannedConflictKeys.add(key)) {
                skipped += SkippedRecord(type, canonical, remote, remote.contentHash, "duplicate-conflict")
                return
            }
            conflicts += PlannedConflict(key, type, canonical, remote.gitHubRepositoryId,
                localPayloadJson, localRevision, localModifiedAt, localOriginDeviceId, localDeleted,
                remotePayloadJson, remote.revision, remote.modifiedAt, remote.originDeviceId,
                remote.deleted, remote.baseRevision, remote.baseHash,
                remote.previousHash, remote.previousRevision, remote.ancestorHashes)
        }

        fun conflictFromLocalState(
            envelope: SyncEnvelope, planned: PlannedRecord, localHead: String,
            incomingHead: String,
            localRecord: LocalRecordState?, localTombstone: LocalTombstoneState?,
        ) {
            if (localRecord != null) {
                addEventConflict(planned.payloadJson, envelope, planned.envelope.recordType, planned.canonicalId,
                    localRecord.payloadJson, localRecord.revision, localRecord.modifiedAt,
                    localRecord.originDeviceId, false, localHead, incomingHead)
            } else if (localTombstone != null) {
                addEventConflict(planned.payloadJson, envelope, planned.envelope.recordType, planned.canonicalId,
                    localTombstone.payloadJson, localTombstone.revision, localTombstone.modifiedAt,
                    localTombstone.originDeviceId, true, localHead, incomingHead)
            } else {
                addEventConflict(planned.payloadJson, envelope, planned.envelope.recordType, planned.canonicalId,
                    null, 0, 0, "", true, localHead, incomingHead)
            }
        }

        for (envelope in pkg.records + pkg.tombstones) {
            val source = WireSource(envelope.gitHubUserId, envelope.gitHubRepositoryId,
                envelope.recordType, envelope.recordId)
            val planned = normalized(envelope)
            val type = envelope.recordType
            val canonical = planned.canonicalId
            val localRecord = local.records[type to canonical]
            val localTombstone = local.tombstones[type to canonical]
            val incomingShown = incomingShownOf(envelope)
            val contentEqual = when {
                localRecord != null -> planned.contentHash == localRecord.contentHash
                localTombstone != null -> planned.contentHash == localTombstone.contentHash
                else -> false
            }

            // Schema-2 parity: an incoming deletion whose content equals the live row
            // applies as a plain deletion whatever the graph says — the record it deletes
            // IS this record, even when the delete head arrives as an unrelated boundary.
            if (envelope.deleted && localRecord != null && contentEqual) {
                deletions += PlannedTombstone(envelope, canonical, planned.payloadJson, planned.contentHash)
                continue
            }

            val frontier = view.frontiers[type to canonical]
            if (frontier == null || frontier.heads.isEmpty() || frontier.shownEventId == null) {
                if (localRecord == null && localTombstone == null) {
                    // E7: the record is new on this device; its history arrives whole.
                    if (envelope.deleted) {
                        tombstoneStores += PlannedTombstone(envelope, canonical, planned.payloadJson, planned.contentHash)
                    } else {
                        additions += planned
                    }
                    continue
                }
                if (contentEqual) {
                    // Equal state never conflicts and never resurrects a tombstoned record
                    // (schema-2 parity); with no frontier there is nothing to compare.
                    skipped += SkippedRecord(type, canonical, envelope, planned.contentHash,
                        if (localTombstone != null) "already-deleted" else "identical")
                    continue
                }
                // Local state exists but has no proven frontier (never baselined) and the
                // content differs: the relation is unknown, so conflict (I11).
                conflictFromLocalState(envelope, planned, "unsealed", incomingShown, localRecord, localTombstone)
                continue
            }

            val incomingHeadIds = headsBySource[source].orEmpty().map { it.eventId }.toSet()
            val relation = SyncEventGraph.compare(
                view.graphView, frontier.heads, incomingHeadIds, incomingShown,
                equalStateLocalHeads = emptySet(),
                budget = Budget(SYNC_V3_MAX_REVIEW_TRAVERSAL.toLong()),
            )
            fun familyReason(): String = when {
                envelope.deleted || localTombstone != null -> "already-deleted"
                else -> "identical"
            }
            when (relation) {
                FrontierRelation.SAME, FrontierRelation.STALE -> {
                    // Nothing newer arrives (I10). Equal content keeps the schema-2
                    // "identical" reason so its base-revision bump still happens.
                    skipped += SkippedRecord(type, canonical, envelope, planned.contentHash,
                        if (contentEqual) familyReason() else "known-ancestor")
                }
                FrontierRelation.FAST_FORWARD -> {
                    // Apply even when the content is equal: a delayed package whose state
                    // matches the row must still advance the frontier, or a later package
                    // carrying the intermediate state would fast-forward over newer
                    // history (acceptance: delayedIntermediateVersionMustNotUndoRepeatedContent).
                    when {
                        envelope.deleted && localRecord != null ->
                            deletions += PlannedTombstone(envelope, canonical, planned.payloadJson, planned.contentHash)
                        envelope.deleted ->
                            tombstoneStores += PlannedTombstone(envelope, canonical, planned.payloadJson, planned.contentHash)
                        localRecord != null || localTombstone != null ->
                            updates += planned
                        else -> additions += planned
                    }
                }
                FrontierRelation.CONCURRENT, FrontierRelation.UNKNOWN -> {
                    // D4-3 (plan 5.3/E10): unrelated heads that already carry exactly the
                    // same canonical payload and deleted flag join with a local `resolve`
                    // event instead of a decision; anything unequal stays a conflict.
                    val joinHeads = frontier.heads + incomingHeadIds
                    val sharedLogical = frontier.logicalId
                    val incomingPayload = envelope.payload
                    fun headStateOf(id: String): EventHeadState? =
                        frontier.headStates[id] ?: eventsById[id]?.let { event ->
                            EventHeadState(runCatching {
                                SyncPackageV3Codec.canonicalPayload(event.payload)
                            }.getOrNull(), event.deleted)
                        }
                    val headsAllEqual = sharedLogical != null && incomingPayload != null &&
                        joinHeads.size >= 2 &&
                        headsBySource[source].orEmpty().all { it.logicalId == sharedLogical } &&
                        joinHeads.all { id ->
                            val state = headStateOf(id) ?: return@all false
                            joinHeads.all { other ->
                                val otherState = headStateOf(other) ?: return@all false
                                otherState.deleted == state.deleted &&
                                    otherState.canonicalPayload == state.canonicalPayload
                            }
                        }
                    val headsKnownDifferent = joinHeads.any { id ->
                        val state = headStateOf(id) ?: return@any false
                        joinHeads.any { other ->
                            val otherState = headStateOf(other) ?: return@any false
                            otherState.deleted != state.deleted ||
                                otherState.canonicalPayload != state.canonicalPayload
                        }
                    }
                    when {
                        contentEqual && headsAllEqual && sharedLogical != null &&
                            incomingPayload != null &&
                            frontier.heads.none { it in frontier.baselineHeads } ->
                            joins += PlannedJoin(
                                recordType = type, recordId = canonical,
                                repoId = envelope.gitHubRepositoryId, gitHubUserId = envelope.gitHubUserId,
                                logicalId = sharedLogical, localHeads = frontier.heads.sorted(),
                                incomingHeads = incomingHeadIds.sorted(),
                                payload = incomingPayload, deleted = envelope.deleted,
                            )
                        contentEqual && !headsKnownDifferent ->
                            // Identical content and nothing proven different to reconcile:
                            // baseline anchors and undecodable heads keep the schema-2
                            // "identical" skip, so a preview taken before a baseline still
                            // confirms after it (plan 5.5).
                            skipped += SkippedRecord(type, canonical, envelope, planned.contentHash,
                                familyReason())
                        else ->
                            conflictFromLocalState(envelope, planned, frontier.shownEventId,
                                incomingShown, localRecord, localTombstone)
                    }
                }
            }
        }

        // Shared final-graph validation (plan 5.8), identical to the schema-2 planner's.
        runDependencyPass(local, additions, updates, deletions, problems) { deletion, localCategory ->
            val categoryFrontier = view.frontiers[SYNC_CATEGORY to deletion.canonicalId]
            addEventConflict(deletion.payloadJson, deletion.envelope, SYNC_CATEGORY, deletion.canonicalId,
                localCategory.payloadJson, localCategory.revision, localCategory.modifiedAt,
                localCategory.originDeviceId, false, categoryFrontier?.shownEventId ?: "unsealed",
                incomingShownOf(deletion.envelope))
        }
        val warnings = buildMergeWarnings(conflicts.size, deletions.size, tombstoneStores.size, problems.size)
        return base.copy(
            additions = additions.toList(), updates = updates.toList(), deletions = deletions.toList(),
            tombstoneStores = tombstoneStores.toList(), conflicts = conflicts.toList(),
            joins = joins.toList(), skipped = skipped.toList(), problems = problems.toList(),
            warnings = warnings
        )
    }

}

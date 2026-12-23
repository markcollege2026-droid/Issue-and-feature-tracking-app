package dev.repositorytracker

import androidx.room.withTransaction
import java.security.MessageDigest
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json

/** A canonical record key: account, repository, record type and local record ID. */
internal data class RecordKey(val user: Long, val repo: Long, val type: String, val id: String)

/**
 * Deterministic logical identity for a scoped source record (plan section 4.F1, D4-2): every
 * installation that baselines the same (account, repository, type, source ID) triple derives the
 * same logical ID, so two devices that already synchronized by schema 2 can be joined by later
 * events. This is an identity claim about the scoped source key only — never about content or
 * ancestry. The SHA-256 hex form satisfies the schema-3 identifier rules (64 characters).
 */
internal fun logicalIdFor(key: RecordKey): String =
    MessageDigest.getInstance("SHA-256")
        .digest("${key.user}:${key.repo}:${key.type}:${key.id}".toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

/**
 * Why a coordinator transaction is running. [Local] is an ordinary workspace operation.
 * [Legacy] wraps a schema-2 apply: keys in [applied] become zero-parent boundaries, while
 * journaled keys outside [applied] (side effects such as dependent edits) are ordinary local
 * children of their own seals. [applied] maps each written key to the package's foreign source
 * record ID when a schema-2 identity remap moved the content onto a different local record,
 * and to null otherwise.
 */
internal sealed interface RecorderOrigin {
    data object Local : RecorderOrigin
    data class Legacy(val index: String, val applied: Map<RecordKey, String?>) : RecorderOrigin
    /**
     * A schema-3 event import (plan section 5.2). Keys in [applied] were replaced by the
     * package's own history: recording verifies the seal against the incoming state and
     * clears the journal without writing a boundary (section 5.7 — the applied key's
     * boundary is the package's event, already recorded by ingest). Journaled keys outside
     * [applied] are ordinary local children of their own seals, exactly as under [Legacy].
     */
    data class EventImport(
        val index: String,
        val applied: Map<RecordKey, ImportedEventState>,
    ) : RecorderOrigin
}

/** The incoming event an applied key was replaced with, for event-import verification. */
internal data class ImportedEventState(
    val eventId: String,
    val payload: kotlinx.serialization.json.JsonObject,
    val deleted: Boolean,
)

/** Marker so nested coordinator entry points join the outermost recording transaction. */
private class ActiveRecordingElement : CoroutineContext.Element {
    companion object Key : CoroutineContext.Key<ActiveRecordingElement>
    override val key: CoroutineContext.Key<ActiveRecordingElement> get() = Key
}

private const val FAULTED_PREFIX = "faulted:"
private const val UNRECORDABLE_PREFIX = "unrecordable:"
private const val VANISHED_REASON = "unrecordable: the record and its tombstone are both missing"

/**
 * Transaction-scoped, reentrant coordinator for Stage 3 recording (plan sections 4 and 5).
 *
 * Every entry into [local]/[legacy] runs one Room transaction in this order:
 *  1. install the write-journal triggers (idempotent),
 *  2. settle journal entries left by unrecorded writes (gap boundaries or a faulted seal),
 *  3. baseline every live record and tombstone of the passed-in accounts that has no seal,
 *  4. run the caller's operation,
 *  5. record each journaled key of those accounts and clear its journal entry.
 *
 * Invariants: a parent comes only from the sealed event and only when the actual head set
 * matches the seal's expected set (I2); schema-1/2 content never receives a parent (I3);
 * events and edges are never deleted (I4); hashes never choose a parent (I5); history never
 * blocks an ordinary edit except on a detected integrity violation (I6); an event ID is
 * generated once inside the committing transaction (I8). Only wire-validation failures are
 * absorbed into the unrecordable state; database errors roll the transaction back.
 */
internal class SyncEventRecorder(private val db: TrackerDatabase) {
    private data class State(val json: String, val deleted: Boolean)
    private val events get() = db.syncEventDao()

    /** Capture the operation's account scope; the device ID is read before opening the transaction. */
    suspend fun <T> local(users: Set<Long>, block: suspend () -> T): T =
        coordinator(users, RecorderOrigin.Local, block)

    suspend fun <T> legacy(
        users: Set<Long>,
        index: String,
        applied: Map<RecordKey, String?>,
        block: suspend () -> T,
    ): T = coordinator(users, RecorderOrigin.Legacy(index, applied), block)

    /** Schema-3 event import: applied keys are verified against their incoming events, not re-recorded. */
    suspend fun <T> eventImport(
        users: Set<Long>,
        index: String,
        applied: Map<RecordKey, ImportedEventState>,
        block: suspend () -> T,
    ): T = coordinator(users, RecorderOrigin.EventImport(index, applied), block)

    private suspend fun <T> coordinator(
        users: Set<Long>,
        origin: RecorderOrigin,
        block: suspend () -> T,
    ): T {
        if (currentCoroutineContext()[ActiveRecordingElement.Key] != null) return block()
        val device = SyncRecorder(db).deviceId()
        return withContext(ActiveRecordingElement()) {
            if (db.inTransaction()) runSteps(users, origin, device, block)
            else db.withTransaction { runSteps(users, origin, device, block) }
        }
    }

    private suspend fun <T> runSteps(
        users: Set<Long>,
        origin: RecorderOrigin,
        device: String,
        block: suspend () -> T,
    ): T {
        installTriggers()
        val scoped = users.filter { it > 0 }.distinct()
        settle(scoped, device)
        baseline(scoped, device)
        val result = block()
        record(scoped, origin, device)
        return result
    }

    // ---------------------------------------------------------------- triggers

    /**
     * Journal every committed write to a canonical synchronized table. The triggers only add
     * keys; they never build events (SQL has no origin, parent policy or canonical encoding).
     * `INSERT ... SELECT ... WHERE NOT EXISTS` is used because `INSERT OR IGNORE` inside a
     * trigger is overridden by the outer statement and fails on the second write.
     */
    private fun installTriggers() {
        val sql = db.openHelper.writableDatabase
        for ((table, type) in listOf("categories" to "'category'", "features" to "'feature'", "heavy_bugs" to "'bug'")) {
            for ((verb, row) in listOf("INSERT" to "NEW", "UPDATE" to "NEW", "DELETE" to "OLD")) {
                sql.execSQL(
                    """
                    CREATE TRIGGER IF NOT EXISTS sync_journal_${table}_${verb.lowercase()}
                    AFTER $verb ON $table
                    WHEN ${row}.userId > 0 AND ${row}.repoId > 0
                    BEGIN
                        INSERT INTO sync_write_journal (userId, repoId, recordType, recordId)
                        SELECT ${row}.userId, ${row}.repoId, $type, ${row}.id
                        WHERE NOT EXISTS (SELECT 1 FROM sync_write_journal
                            WHERE userId = ${row}.userId AND repoId = ${row}.repoId
                              AND recordType = $type AND recordId = ${row}.id);
                    END
                    """.trimIndent()
                )
            }
        }
        for ((verb, row) in listOf("INSERT" to "NEW", "UPDATE" to "NEW", "DELETE" to "OLD")) {
            sql.execSQL(
                """
                CREATE TRIGGER IF NOT EXISTS sync_journal_sync_tombstones_${verb.lowercase()}
                AFTER $verb ON sync_tombstones
                WHEN ${row}.userId > 0 AND ${row}.repoId > 0
                BEGIN
                    INSERT INTO sync_write_journal (userId, repoId, recordType, recordId)
                    SELECT ${row}.userId, ${row}.repoId, ${row}.recordType, ${row}.recordId
                    WHERE NOT EXISTS (SELECT 1 FROM sync_write_journal
                        WHERE userId = ${row}.userId AND repoId = ${row}.repoId
                          AND recordType = ${row}.recordType AND recordId = ${row}.recordId);
                END
                """.trimIndent()
            )
        }
    }

    // ---------------------------------------------------------------- step 2: settle

    private suspend fun settle(users: List<Long>, device: String) {
        for (user in users) {
            for (entry in events.journalEntries(user)) {
                val key = RecordKey(entry.userId, entry.repoId, entry.recordType, entry.recordId)
                if (key.repo <= 0) {
                    events.clearJournalEntry(key.user, key.repo, key.type, key.id)
                    continue
                }
                val seal = events.alignment(key.user, key.repo, key.type, key.id)
                when {
                    // Baseline right below owns never-sealed records; nothing to settle here.
                    seal == null -> events.clearJournalEntry(key.user, key.repo, key.type, key.id)
                    seal.reason?.startsWith(FAULTED_PREFIX) == true ->
                        events.clearJournalEntry(key.user, key.repo, key.type, key.id)
                    seal.reason != null -> {
                        // Previously unrecordable: retry the current row, then clear either way.
                        settleUnrecordable(key, seal, device)
                        events.clearJournalEntry(key.user, key.repo, key.type, key.id)
                    }
                    else -> {
                        val heads = actualHeads(key, seal)
                        if (seal.eventId == null) {
                            events.upsertAlignment(seal.copy(reason =
                                "$FAULTED_PREFIX the seal names no shown event"))
                        } else if (heads != expectedHeads(seal)) {
                            // The head set moved outside recording: fault the seal so only
                            // later writes to this record are refused, never this one.
                            events.upsertAlignment(seal.copy(reason =
                                "$FAULTED_PREFIX the recorded head set no longer matches this record's seal"))
                        } else {
                            gapBoundary(key, seal, "gap:${seal.eventId}", device)
                        }
                        events.clearJournalEntry(key.user, key.repo, key.type, key.id)
                    }
                }
            }
            // Rebind step (plan P1, D4-6): a seal written by an earlier build under a random
            // logical identity gets a gap boundary under the deterministic identity. The old
            // lineage's events, edges and heads stay stored; the seal alone excludes them from
            // the record's frontier. Runs after the journal loop so a pending write is settled
            // under the old seal first, then the whole record moves in one boundary.
            rebindToDeterministic(user, device)
        }
    }

    /**
     * Move a seal that points at a foreign (pre-D4-2 random) logical identity onto
     * [logicalIdFor]. Nothing is deleted (I4): the deterministic logical gets one zero-parent
     * gap boundary holding the current row, the projection row is repointed, and the old
     * lineage's heads remain stored under the old logical identity where the seal no longer
     * looks. A payload that cannot be encoded yet leaves the old seal untouched so the next
     * coordinator run retries; a faulted seal is never rewritten.
     */
    private suspend fun rebindToDeterministic(user: Long, device: String) {
        for (seal in events.alignmentsForUser(user)) {
            if (seal.logicalId == null || seal.eventId == null) continue
            if (seal.reason?.startsWith(FAULTED_PREFIX) == true) continue
            val key = RecordKey(seal.userId, seal.repoId, seal.recordType, seal.recordId)
            if (key.repo <= 0) continue
            val target = logicalIdFor(key)
            if (seal.logicalId == target) continue
            rebindSeal(key, seal, target, device)
        }
    }

    private suspend fun rebindSeal(key: RecordKey, seal: SyncRecordAlignmentRow, logical: String, device: String) {
        val state = currentState(key) ?: return
        try {
            val checkpoint = makeEvent(key, logical, "checkpoint", emptyList(), state, device, unknown = true)
            // Persist before any identity row so a validation failure writes nothing at all.
            persist(checkpoint, true)
            if (events.logicalIdentity(key.user, key.repo, key.type, logical) == null) {
                events.insertLogicalIdentity(
                    SyncLogicalIdentityRow(key.user, key.repo, key.type, logical, now()))
            }
            if (events.sources(key.user, key.repo, key.type, key.id).none { it.logicalId == logical }) {
                events.insertSourceIdentity(
                    SyncSourceIdentityRow(key.user, key.repo, key.type, key.id, logical))
            }
            when (val projection = events.projectionForLocal(key.user, key.repo, key.type, key.id)) {
                null -> events.insertProjection(
                    SyncProjectionRow(key.user, key.repo, key.type, logical, key.id))
                else -> if (projection.logicalId != logical) {
                    events.repointProjection(key.user, key.repo, key.type, key.id, logical)
                }
            }
            events.insertEventHead(SyncEventHeadRow(key.user, key.repo, key.type, logical, checkpoint.eventId))
            val index = "gap:${seal.eventId}"
            if (events.checkpoint(key.user, key.repo, key.type, key.id, index, device) == null) {
                events.insertLegacyCheckpoint(SyncLegacyCheckpointRow(key.user, key.repo, key.type, key.id,
                    index, device, checkpoint.eventId))
            }
            events.upsertAlignment(SyncRecordAlignmentRow(key.user, key.repo, key.type, key.id,
                logical, checkpoint.eventId, encodeExpectedHeads(setOf(checkpoint.eventId)), null))
        } catch (e: SyncRejectException) {
            // The row does not encode yet: keep the previous seal (with its reason) and retry
            // on a later coordinator run. No identity row was written before persist failed.
            val current = events.alignment(key.user, key.repo, key.type, key.id) ?: seal
            if (current.reason == null) {
                events.upsertAlignment(current.copy(
                    reason = "$UNRECORDABLE_PREFIX ${e.message ?: "payload failed validation"}"))
            }
        }
    }

    private suspend fun settleUnrecordable(key: RecordKey, seal: SyncRecordAlignmentRow, device: String) {
        val state = currentState(key)
        if (state == null) {
            events.upsertAlignment(seal.copy(reason = VANISHED_REASON))
            return
        }
        val heads = actualHeads(key, seal)
        if (heads != expectedHeads(seal)) {
            events.upsertAlignment(seal.copy(reason =
                "$FAULTED_PREFIX the recorded head set no longer matches this record's seal"))
            return
        }
        recordUnrecordableRetry(key, seal, state, heads, origin = null, foreignId = null, device = device)
    }

    // ---------------------------------------------------------------- step 3: baseline

    private suspend fun baseline(users: List<Long>, device: String) {
        for (user in users) {
            val seen = mutableSetOf<RecordKey>()
            val live = buildList {
                events.unsealedCategories(user).forEach {
                    add(RecordKey(user, it.repoId, SYNC_CATEGORY, it.id) to State(canonicalPayloadJson(SYNC_CATEGORY, it), false))
                }
                events.unsealedFeatures(user).forEach {
                    add(RecordKey(user, it.repoId, SYNC_FEATURE, it.id) to State(canonicalPayloadJson(SYNC_FEATURE, it), false))
                }
                events.unsealedBugs(user).forEach {
                    add(RecordKey(user, it.repoId, SYNC_BUG, it.id) to State(canonicalPayloadJson(SYNC_BUG, it), false))
                }
            }
            for ((key, state) in live) {
                if (key.repo <= 0 || !seen.add(key)) continue
                if (events.alignment(key.user, key.repo, key.type, key.id) != null) continue
                baselineKey(key, state, device)
            }
            for (tomb in events.unsealedTombstones(user)) {
                val key = RecordKey(user, tomb.repoId, tomb.recordType, tomb.recordId)
                if (key.repo <= 0 || !seen.add(key)) continue
                if (events.alignment(key.user, key.repo, key.type, key.id) != null) continue
                baselineKey(key, State(tomb.payloadJson, true), device)
            }
        }
    }

    private suspend fun baselineKey(key: RecordKey, state: State, device: String) {
        val projection = events.projectionForLocal(key.user, key.repo, key.type, key.id)
        val hasHistory = events.hasEventsForSource(key.user, key.repo, key.type, key.id)
        if (projection == null && !hasHistory) {
            // T1: first boundary for this installation; unknown ancestry, no parents.
            // The logical identity is the deterministic D4-2 claim for this scoped source.
            val logical = logicalIdFor(key)
            events.insertLogicalIdentity(SyncLogicalIdentityRow(key.user, key.repo, key.type, logical, now()))
            events.insertSourceIdentity(SyncSourceIdentityRow(key.user, key.repo, key.type, key.id, logical))
            events.insertProjection(SyncProjectionRow(key.user, key.repo, key.type, logical, key.id))
            writeBoundary(key, logical, state, index = if (state.deleted) "deleted" else "live",
                previousHeads = emptySet(), device = device)
            return
        }
        // T7: events exist without a seal (prototype builds). Preserve them and bound the
        // current row with a gap boundary; never reuse or delete an existing event.
        if (projection == null) {
            events.upsertAlignment(SyncRecordAlignmentRow(key.user, key.repo, key.type, key.id,
                logicalId = null, eventId = null, expectedHeads = "[]",
                reason = "$FAULTED_PREFIX recorded events have no local projection"))
            return
        }
        val heads = events.heads(key.user, key.repo, key.type, projection.logicalId).map { it.eventId }.toSet()
        when {
            heads.isEmpty() -> events.upsertAlignment(SyncRecordAlignmentRow(key.user, key.repo, key.type, key.id,
                projection.logicalId, null, "[]", "$FAULTED_PREFIX recorded events have no head"))
            heads.size == 1 -> writeBoundary(key, projection.logicalId, state,
                index = "gap:${heads.single()}", previousHeads = heads, device = device)
            else -> events.upsertAlignment(SyncRecordAlignmentRow(key.user, key.repo, key.type, key.id,
                projection.logicalId, null, encodeExpectedHeads(heads),
                "$FAULTED_PREFIX unsealed record already has multiple heads"))
        }
    }

    // ---------------------------------------------------------------- step 5: record

    private suspend fun record(users: List<Long>, origin: RecorderOrigin, device: String) {
        for (user in users) {
            for (entry in events.journalEntries(user)) {
                val key = RecordKey(entry.userId, entry.repoId, entry.recordType, entry.recordId)
                if (key.repo <= 0) {
                    events.clearJournalEntry(key.user, key.repo, key.type, key.id)
                    continue
                }
                recordKey(key, origin, device)
            }
        }
    }

    private suspend fun recordKey(key: RecordKey, origin: RecorderOrigin, device: String) {
        val state = currentState(key)
        val seal = events.alignment(key.user, key.repo, key.type, key.id)
        val legacy = origin as? RecorderOrigin.Legacy
        val isLegacyApplied = legacy != null && legacy.applied.containsKey(key)
        val foreignId = legacy?.applied?.get(key)
        val eventImport = origin as? RecorderOrigin.EventImport
        if (eventImport != null && eventImport.applied.containsKey(key)) {
            // Plan section 5.7: an applied event-path key records no boundary — its boundary
            // is the package's own event. Verify the seal this import just moved against the
            // incoming state, then clear the journal. Any mismatch fails closed and rolls the
            // whole import back; journaled keys outside [applied] fall through to the
            // ordinary local-child path below.
            verifyEventImportApplied(key, eventImport.applied.getValue(key), seal, state)
            events.clearJournalEntry(key.user, key.repo, key.type, key.id)
            return
        }

        if (seal == null) {
            if (events.hasEventsForSource(key.user, key.repo, key.type, key.id)) {
                // T7: history without a seal, written again inside this operation. Preserve
                // the existing events; a structurally broken build is faulted, not repaired
                // by guesswork, and later writes to the record are refused.
                val projection = events.projectionForLocal(key.user, key.repo, key.type, key.id)
                val heads = projection?.let {
                    events.heads(key.user, key.repo, key.type, it.logicalId).map { h -> h.eventId }.toSet()
                } ?: emptySet()
                when {
                    state == null -> events.upsertAlignment(SyncRecordAlignmentRow(key.user, key.repo, key.type, key.id,
                        projection?.logicalId, null, encodeExpectedHeads(heads), VANISHED_REASON))
                    projection == null -> faultSeal(key, null, emptySet(),
                        "recorded events have no local projection")
                    heads.isEmpty() -> faultSeal(key, projection.logicalId, emptySet(),
                        "recorded events have no head")
                    heads.size == 1 -> writeBoundary(key, projection.logicalId, state,
                        index = "gap:${heads.single()}", previousHeads = heads, device = device)
                    else -> faultSeal(key, projection.logicalId, heads,
                        "record already has multiple heads")
                }
                events.clearJournalEntry(key.user, key.repo, key.type, key.id)
                return
            }
            if (state == null) {
                // Nothing to record: the key vanished without ever existing in history.
                events.clearJournalEntry(key.user, key.repo, key.type, key.id)
                return
            }
            // T1-style first boundary: imported content is a legacy boundary (never `create`);
            // a local new key is a create, or a deleted boundary when it ends already deleted.
            // The logical identity is the deterministic D4-2 claim for this scoped source.
            val logical = logicalIdFor(key)
            events.insertLogicalIdentity(SyncLogicalIdentityRow(key.user, key.repo, key.type, logical, now()))
            events.insertSourceIdentity(SyncSourceIdentityRow(key.user, key.repo, key.type, key.id, logical))
            events.insertProjection(SyncProjectionRow(key.user, key.repo, key.type, logical, key.id))
            val index = when {
                isLegacyApplied -> legacyIndex(legacy!!, key, foreignId)
                state.deleted -> "deleted"
                else -> null
            }
            if (index == null) {
                createEvent(key, logical, state, device)
            } else {
                writeBoundary(key, logical, state, index = index, 
                    previousHeads = emptySet(), device = device)
            }
            events.clearJournalEntry(key.user, key.repo, key.type, key.id)
            return
        }

        if (seal.reason?.startsWith(FAULTED_PREFIX) == true) {
            throw UserError("The recorded history of this record no longer matches its workspace state. " +
                "Repair is required before it can change again; no other records were modified.")
        }
        if (seal.reason != null) {
            // T9/T10/T12: previously unrecordable or vanished; retry the current row.
            if (state == null) {
                events.upsertAlignment(seal.copy(reason = VANISHED_REASON))
                events.clearJournalEntry(key.user, key.repo, key.type, key.id)
                return
            }
            val heads = actualHeads(key, seal)
            if (heads != expectedHeads(seal)) {
                failIntegrity(key, "the recorded head set no longer matches this record's seal")
            }
            recordUnrecordableRetry(key, seal, state, heads,
                origin = if (isLegacyApplied) legacy else null, foreignId = foreignId, device = device)
            events.clearJournalEntry(key.user, key.repo, key.type, key.id)
            return
        }

        val logicalId = seal.logicalId
        val shownEventId = seal.eventId
        if (logicalId == null || shownEventId == null) {
            failIntegrity(key, "the seal does not name a shown event")
        }
        val logical = logicalId
        if (state == null) {
            // T12: history is kept and the absence is stored as the visible reason.
            events.upsertAlignment(seal.copy(reason = VANISHED_REASON))
            events.clearJournalEntry(key.user, key.repo, key.type, key.id)
            return
        }
        val heads = actualHeads(key, seal)
        if (heads != expectedHeads(seal)) {
            // T11: refuse this operation; both head sets remain exactly as they are.
            throw UserError("The recorded history of this record no longer matches its workspace state. " +
                "Repair is required before it can change again; no other records were modified.")
        }
        val sealedEvent = loadEvent(shownEventId)
            ?: failIntegrity(key, "the sealed event is missing")
        if (sealedEvent.source.userId != key.user || sealedEvent.source.repoId != key.repo ||
            sealedEvent.source.recordType != key.type || sealedEvent.source.sourceId != key.id ||
            sealedEvent.logicalId != logical
        ) {
            failIntegrity(key, "the sealed event does not match this record's identity")
        }
        val unchanged = try {
            state.deleted == sealedEvent.deleted &&
                SyncPackageV3Codec.canonicalPayload(payloadJsonOf(key.type, state.json)) ==
                SyncPackageV3Codec.canonicalPayload(sealedEvent.payload)
        } catch (e: SyncRejectException) {
            // The current row cannot even be compared; treat it as changed so the child
            // attempt below absorbs the validation failure into the unrecordable state (T9).
            false
        }
        if (unchanged) {
            // T4: the row was written but its content and live/deleted state did not change.
            events.clearJournalEntry(key.user, key.repo, key.type, key.id)
            return
        }
        if (isLegacyApplied) {
            // T5: schema-2 content becomes a boundary; the old head is kept, no parent edge.
            writeBoundary(key, logical, state, index = legacyIndex(legacy!!, key, foreignId),
                previousHeads = heads, device = device)
            events.clearJournalEntry(key.user, key.repo, key.type, key.id)
            return
        }
        val operation = when {
            !sealedEvent.deleted && !state.deleted -> "edit"
            !sealedEvent.deleted && state.deleted -> "delete"
            sealedEvent.deleted && !state.deleted -> "restore"
            else -> null
        }
        if (operation == null) {
            // A deletion whose snapshot changed while it stayed deleted: the codec forbids a
            // child of an already-deleted parent, so this is a gap boundary instead.
            writeBoundary(key, logical, state, index = "gap:$shownEventId",
                previousHeads = heads, device = device)
            events.clearJournalEntry(key.user, key.repo, key.type, key.id)
            return
        }
        val child = try {
            val event = makeEvent(key, logical, operation, listOf(shownEventId), state, device, unknown = false)
            persist(event, false, sealedEvent)
            event
        } catch (e: SyncRejectException) {
            // T9: only validation failures are absorbed; the seal keeps its shown event.
            events.upsertAlignment(seal.copy(reason = "$UNRECORDABLE_PREFIX ${e.message ?: "payload failed validation"}"))
            events.clearJournalEntry(key.user, key.repo, key.type, key.id)
            return
        }
        if (events.deleteHead(key.user, key.repo, key.type, logical, shownEventId) != 1) {
            failIntegrity(key, "the sealed event is not a current head")
        }
        events.insertEventHead(SyncEventHeadRow(key.user, key.repo, key.type, logical, child.eventId))
        events.upsertAlignment(seal.copy(eventId = child.eventId,
            expectedHeads = encodeExpectedHeads(heads - shownEventId + child.eventId), reason = null))
        events.clearJournalEntry(key.user, key.repo, key.type, key.id)
    }

    /**
     * Fail-closed verification for an applied event-import key (plan section 5.2 step 5):
     * the seal must be the incoming event this import just moved it to — un-faulted, no
     * visible reason — and the live row (or, for a stored deletion, the tombstone) must
     * carry exactly the incoming payload and live/deleted flag. Anything else throws
     * [UserError], which rolls the whole transaction back.
     */
    private suspend fun verifyEventImportApplied(
        key: RecordKey,
        incoming: ImportedEventState,
        seal: SyncRecordAlignmentRow?,
        state: State?,
    ): Unit {
        fun reject(): Nothing = throw UserError(
            "The imported history for this record does not match its recorded state. " +
                "No data was changed; you can retry the same file."
        )
        if (seal == null || seal.logicalId == null || seal.reason != null ||
            seal.eventId != incoming.eventId
        ) reject()
        if (state == null) {
            // An applied deletion leaves no live row; its tombstone must hold the content.
            if (!incoming.deleted) reject()
            val tombstone = db.syncDao().tombstone(key.type, key.id) ?: reject()
            val tombstoneMatches = try {
                SyncPackageV3Codec.canonicalPayload(payloadJsonOf(key.type, tombstone.payloadJson)) ==
                    SyncPackageV3Codec.canonicalPayload(incoming.payload)
            } catch (e: SyncRejectException) {
                false
            }
            if (!tombstoneMatches) reject()
            return
        }
        if (state.deleted != incoming.deleted) reject()
        val matches = try {
            SyncPackageV3Codec.canonicalPayload(payloadJsonOf(key.type, state.json)) ==
                SyncPackageV3Codec.canonicalPayload(incoming.payload)
        } catch (e: SyncRejectException) {
            false
        }
        if (!matches) reject()
    }

    /** T9/T10: the record failed wire validation before; record it again now that it encodes. */
    private suspend fun recordUnrecordableRetry(
        key: RecordKey,
        seal: SyncRecordAlignmentRow,
        state: State,
        heads: Set<String>,
        origin: RecorderOrigin.Legacy?,
        foreignId: String?,
        device: String,
    ) {
        val logical = seal.logicalId
        if (logical == null) {
            failIntegrity(key, "an unrecordable seal has no logical identity")
        }
        val index = when {
            origin != null && origin.applied.containsKey(key) -> legacyIndex(origin, key, foreignId)
            heads.isEmpty() -> if (state.deleted) "deleted" else "live"
            seal.eventId != null -> "gap:${seal.eventId}"
            else -> "gap:${heads.first()}"
        }
        writeBoundary(key, logical, state, index = index, 
            previousHeads = heads, device = device, existingSeal = seal)
    }

    // ---------------------------------------------------------------- boundary writers

    /**
     * Write a zero-parent checkpoint for [state], index it, add it as a head while keeping
     * [previousHeads], and move the seal onto it. A validation failure becomes the visible
     * unrecordable reason instead of rolling the caller's operation back (T9).
     */
    private suspend fun writeBoundary(
        key: RecordKey,
        logical: String,
        state: State,
        index: String,
        previousHeads: Set<String>,
        device: String,
        existingSeal: SyncRecordAlignmentRow? = null,
    ) {
        try {
            val checkpoint = makeEvent(key, logical, "checkpoint", emptyList(), state, device, unknown = true)
            persist(checkpoint, true)
            events.insertEventHead(SyncEventHeadRow(key.user, key.repo, key.type, logical, checkpoint.eventId))
            events.insertLegacyCheckpoint(SyncLegacyCheckpointRow(key.user, key.repo, key.type, key.id,
                index, device, checkpoint.eventId))
            val newHeads = previousHeads + checkpoint.eventId
            events.upsertAlignment(SyncRecordAlignmentRow(key.user, key.repo, key.type, key.id,
                logical, checkpoint.eventId, encodeExpectedHeads(newHeads), null))
        } catch (e: SyncRejectException) {
            // T9: only validation failures are absorbed into the visible unrecordable state.
            val reason = "$UNRECORDABLE_PREFIX ${e.message ?: "payload failed validation"}"
            val seal = existingSeal ?: events.alignment(key.user, key.repo, key.type, key.id)
            if (seal != null) {
                events.upsertAlignment(seal.copy(reason = reason))
            } else {
                events.upsertAlignment(SyncRecordAlignmentRow(key.user, key.repo, key.type, key.id,
                    logical, null, encodeExpectedHeads(previousHeads), reason))
            }
        }
    }

    /** T6: an unrecorded write on a sealed record becomes a gap boundary; old heads are kept. */
    private suspend fun gapBoundary(key: RecordKey, seal: SyncRecordAlignmentRow, index: String, device: String) {
        val state = currentState(key)
        if (state == null) {
            events.upsertAlignment(seal.copy(reason = VANISHED_REASON))
            return
        }
        val logical = seal.logicalId ?: run {
            events.upsertAlignment(seal.copy(reason = "$FAULTED_PREFIX the seal names no logical identity"))
            return
        }
        val heads = actualHeads(key, seal)
        if (heads != expectedHeads(seal)) {
            events.upsertAlignment(seal.copy(reason =
                "$FAULTED_PREFIX the recorded head set no longer matches this record's seal"))
            return
        }
        writeBoundary(key, logical, state, index = index, 
            previousHeads = heads, device = device, existingSeal = seal)
    }

    /** A local create (T2): no parents, no boundary index. */
    private suspend fun createEvent(key: RecordKey, logical: String, state: State, device: String) {
        try {
            val child = makeEvent(key, logical, "create", emptyList(), state, device, unknown = false)
            persist(child, false, null)
            events.insertEventHead(SyncEventHeadRow(key.user, key.repo, key.type, logical, child.eventId))
            events.upsertAlignment(SyncRecordAlignmentRow(key.user, key.repo, key.type, key.id,
                logical, child.eventId, encodeExpectedHeads(setOf(child.eventId)), null))
        } catch (e: SyncRejectException) {
            events.upsertAlignment(SyncRecordAlignmentRow(key.user, key.repo, key.type, key.id,
                logical, null, "[]", "$UNRECORDABLE_PREFIX ${e.message ?: "payload failed validation"}"))
        }
    }

    /** Store a seal that refuses later writes without deleting or inventing any history (I6). */
    private suspend fun faultSeal(key: RecordKey, logical: String?, heads: Set<String>, detail: String) {
        events.upsertAlignment(SyncRecordAlignmentRow(key.user, key.repo, key.type, key.id,
            logical, null, encodeExpectedHeads(heads), "$FAULTED_PREFIX $detail"))
    }

    private fun legacyIndex(origin: RecorderOrigin.Legacy, key: RecordKey, foreignId: String?): String =
        origin.index + (foreignId?.takeIf { it != key.id }?.let { "|from:$it" } ?: "")

    // ---------------------------------------------------------------- shared helpers

    private fun failIntegrity(key: RecordKey, detail: String): Nothing = throw UserError(
        "The recorded history of this record no longer matches its workspace state ($detail). " +
            "Repair is required before it can change again; no other records were modified.")

    private suspend fun currentState(key: RecordKey): State? {
        // Category, Feature and Bug share no supertype, so each branch keeps its own type.
        when (key.type) {
            SYNC_CATEGORY -> {
                val row = db.syncDao().categoryById(key.id)
                    ?.takeIf { it.userId == key.user && it.repoId == key.repo }
                if (row != null) return State(canonicalPayloadJson(SYNC_CATEGORY, row), false)
            }
            SYNC_FEATURE -> {
                val row = db.dao().feature(key.id)
                    ?.takeIf { it.userId == key.user && it.repoId == key.repo }
                if (row != null) return State(canonicalPayloadJson(SYNC_FEATURE, row), false)
            }
            SYNC_BUG -> {
                val row = db.dao().bug(key.id)
                    ?.takeIf { it.userId == key.user && it.repoId == key.repo }
                if (row != null) return State(canonicalPayloadJson(SYNC_BUG, row), false)
            }
        }
        val tomb = db.syncDao().tombstone(key.type, key.id)
            ?.takeIf { it.userId == key.user && it.repoId == key.repo }
        return tomb?.let { State(it.payloadJson, true) }
    }

    private suspend fun actualHeads(key: RecordKey, seal: SyncRecordAlignmentRow): Set<String> {
        val logical = seal.logicalId ?: return emptySet()
        return events.heads(key.user, key.repo, key.type, logical).map { it.eventId }.toSet()
    }

    private fun expectedHeads(seal: SyncRecordAlignmentRow): Set<String> = try {
        Json.decodeFromString<List<String>>(seal.expectedHeads).toSet()
    } catch (e: Exception) {
        throw UserError("This record's seal is corrupt and cannot be trusted (I6 repair required).")
    }

    private suspend fun loadEvent(eventId: String): WireEvent? {
        val row = events.event(eventId) ?: return null
        return StoredWireEventCodec.load(row, events.parents(eventId))
    }

    private fun makeEvent(
        key: RecordKey,
        logical: String,
        operation: String,
        parents: List<String>,
        state: State,
        device: String,
        unknown: Boolean,
    ): WireEvent {
        val payload = try {
            payloadJsonOf(key.type, state.json)
        } catch (e: Exception) {
            throw SyncRejectException("this record's stored content cannot be encoded")
        }
        return WireEvent(uuid(), WireSource(key.user, key.repo, key.type, key.id), logical, operation,
            parents, state.deleted, payload, SyncPackageV3Codec.payloadHash(payload), device, now(), unknown)
    }

    /** Same ID with the same canonical storage bytes is idempotent; a collision fails closed. */
    internal suspend fun persist(event: WireEvent, legacy: Boolean, parent: WireEvent? = null) {
        check(db.inTransaction()) { "Event persistence requires a Room transaction." }
        require(legacy == (event.operation == "checkpoint")) { "Invalid legacy event marker." }
        val refs = parent?.let { listOf(WireExternalEvent(it.eventId, it.source, it.logicalId)) } ?: emptyList()
        SyncPackageV3Codec.validate(SyncPackageV3(SYNC_FORMAT, SYNC_EVENT_SCHEMA_VERSION, "local-validation", event.originDeviceId,
            event.source.userId, event.createdAt,
            listOf(WireRepoRef(event.source.repoId, "", "", "")), listOf(event), refs, emptyList(), emptyList()))
        if (parent != null) {
            require(event.parents == listOf(parent.eventId) && parent.source == event.source && parent.logicalId == event.logicalId)
            require((event.operation == "restore") == parent.deleted)
            val storedParent = events.event(parent.eventId) ?: error("Missing parent event.")
            require(StoredWireEventCodec.load(storedParent, events.parents(parent.eventId)) == parent)
        } else require(event.parents.isEmpty())
        val stored = StoredWireEventCodec.store(event, legacy)
        val existing = events.event(event.eventId)
        if (existing != null) {
            require(existing == stored.row && events.parents(event.eventId).toSet() == stored.parents.toSet()) { "Event ID collision." }
            return
        }
        events.insertEvent(stored.row)
        stored.parents.forEach { events.insertEventParent(it) }
    }
}

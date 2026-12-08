package dev.repositorytracker

import androidx.room.withTransaction
import kotlinx.coroutines.flow.first

/** Local-only recorder. It does not merge legacy packages or infer remote ancestry. */
internal class SyncEventRecorder(private val db: TrackerDatabase) {
    private data class Key(val user: Long, val repo: Long, val type: String, val local: String)
    private data class State(val json: String, val deleted: Boolean)
    private val events get() = db.syncEventDao()

    private suspend fun snapshot(users: Set<Long>): Map<Key, State> {
        val result = mutableMapOf<Key, State>()
        for (user in users.filter { it > 0 }) {
            fun add(repo: Long, type: String, id: String, json: String, deleted: Boolean) {
                if (repo <= 0) return
                val key = Key(user, repo, type, id)
                check(result.put(key, State(json, deleted)) == null) { "Both live and deleted workspace states exist." }
            }
            db.dao().categories(user).first().forEach { add(it.repoId, SYNC_CATEGORY, it.id, canonicalPayloadJson(SYNC_CATEGORY, it), false) }
            db.dao().features(user).first().forEach { add(it.repoId, SYNC_FEATURE, it.id, canonicalPayloadJson(SYNC_FEATURE, it), false) }
            db.dao().bugs(user).first().forEach { add(it.repoId, SYNC_BUG, it.id, canonicalPayloadJson(SYNC_BUG, it), false) }
            db.syncDao().tombstones(user).forEach { add(it.repoId, it.recordType, it.recordId, it.payloadJson, true) }
        }
        return result
    }

    /** Capture the preimage before writes, then record each final state in the same transaction. */
    suspend fun <T> local(users: Set<Long>, block: suspend () -> T): T = db.withTransaction {
        val before = snapshot(users)
        val result = block()
        val after = snapshot(users)
        val changed = (before.keys + after.keys).filter { before[it] != after[it] }
            .sortedWith(compareBy({ it.user }, { it.repo }, { it.type }, { it.local }))
        if (changed.isNotEmpty()) {
            val device = SyncRecorder(db).deviceId()
            for (key in changed) transition(key, before[key], after[key], device)
        }
        result
    }

    /** A legacy apply is allowed only where no previously recorded projection is changed. */
    suspend fun <T> legacy(users: Set<Long>, block: suspend () -> T): T = db.withTransaction {
        val before = snapshot(users)
        val result = block()
        val after = snapshot(users)
        for (key in before.keys + after.keys) {
            if (before[key] != after[key] && events.projectionForLocal(key.user, key.repo, key.type, key.local) != null)
                throw UserError("A legacy import or conflict choice changes a record with event history. Preserve the file and review this record before applying it.")
        }
        result
    }

    private suspend fun transition(key: Key, old: State?, next: State?, device: String) {
        check(next != null) { "A workspace deletion needs its tombstone snapshot." }
        val projection = events.projectionForLocal(key.user, key.repo, key.type, key.local)
        val source: WireSource
        val logical: String
        var parent: WireEvent? = null
        if (projection == null) {
            val claims = events.sources(key.user, key.repo, key.type, key.local)
            check(claims.isEmpty()) { "Unprojected source identity needs review." }
            source = WireSource(key.user, key.repo, key.type, key.local)
            logical = uuid()
            events.insertLogicalIdentity(SyncLogicalIdentityRow(key.user, key.repo, key.type, logical, now()))
            events.insertSourceIdentity(SyncSourceIdentityRow(key.user, key.repo, key.type, source.sourceId, logical))
            events.insertProjection(SyncProjectionRow(key.user, key.repo, key.type, logical, key.local))
            if (old != null) {
                parent = makeEvent(source, logical, "checkpoint", emptyList(), old, device, true)
                persist(parent, true)
                events.insertEventHead(SyncEventHeadRow(key.user, key.repo, key.type, logical, parent.eventId))
                events.insertLegacyCheckpoint(SyncLegacyCheckpointRow(key.user, key.repo, key.type, source.sourceId,
                    if (old.deleted) "deleted" else "live", device, parent.eventId))
            }
        } else {
            logical = projection.logicalId
            val claims = events.sourcesForLogical(key.user, key.repo, key.type, logical)
            check(claims.size == 1 && claims.single().sourceRecordId == key.local) { "A remapped or reconciled source requires identity review." }
            source = WireSource(key.user, key.repo, key.type, claims.single().sourceRecordId)
            val heads = events.heads(key.user, key.repo, key.type, logical)
            check(heads.size == 1 && old != null) { "Multiple or missing heads require review." }
            val row = events.event(heads.single().eventId) ?: error("Event head is missing.")
            parent = StoredWireEventCodec.load(row, events.parents(row.eventId))
            check(parent.source == source && parent.logicalId == logical && parent.originDeviceId == device &&
                parent.deleted == old.deleted && SyncPackageV3Codec.canonicalPayload(parent.payload) ==
                    SyncPackageV3Codec.canonicalPayload(payloadJsonOf(key.type, old.json))) { "Local projection does not match recorded history; review required." }
        }
        val operation = when {
            old == null && !next.deleted -> "create"
            old != null && !old.deleted && next.deleted -> "delete"
            old != null && old.deleted && !next.deleted -> "restore"
            old != null && !old.deleted && !next.deleted -> "edit"
            else -> error("Unsupported local state transition.")
        }
        if (operation == "delete") check(
            SyncPackageV3Codec.canonicalPayload(payloadJsonOf(key.type, old!!.json)) ==
                SyncPackageV3Codec.canonicalPayload(payloadJsonOf(key.type, next.json))
        ) { "Deletion snapshot does not match the prior workspace state." }
        val child = makeEvent(source, logical, operation, parent?.let { listOf(it.eventId) } ?: emptyList(), next, device, false)
        persist(child, false, parent)
        if (parent != null) check(events.deleteHead(key.user, key.repo, key.type, logical, parent.eventId) == 1)
        events.insertEventHead(SyncEventHeadRow(key.user, key.repo, key.type, logical, child.eventId))
    }

    private fun makeEvent(source: WireSource, logical: String, operation: String, parents: List<String>, state: State, device: String, unknown: Boolean): WireEvent {
        val payload = payloadJsonOf(source.recordType, state.json)
        return WireEvent(uuid(), source, logical, operation, parents, state.deleted, payload,
            SyncPackageV3Codec.payloadHash(payload), device, now(), unknown)
    }

    /** Same ID with the same canonical storage bytes is idempotent; a collision fails closed. */
    internal suspend fun persist(event: WireEvent, legacy: Boolean, parent: WireEvent? = null) {
        val refs = parent?.let { listOf(WireExternalEvent(it.eventId, it.source, it.logicalId)) } ?: emptyList()
        SyncPackageV3Codec.validate(SyncPackageV3(SYNC_FORMAT, SYNC_EVENT_SCHEMA_VERSION, "local-validation", event.originDeviceId,
            event.source.userId, event.createdAt, listOf(event.source.repoId), listOf(event), refs, emptyList(), emptyList()))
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
